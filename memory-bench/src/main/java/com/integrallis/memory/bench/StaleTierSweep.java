/*
 * Copyright 2026 Integrallis Software, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.integrallis.memory.bench;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.consolidation.Consolidation;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * C10 (#276): how often the consolidation tier serves a superseded value. Claims are written
 * through admission in order, every decision is handed to the tier through {@link
 * Consolidation#onAdmission} (the route the server takes), and the summaries are compared with what
 * the store holds as current. Protocol: {@code benchmark-results/2026-11-08-c10-stale-tier}.
 *
 * <p>Deterministic: a verbatim summariser, a feature-hashing embedder, no model, no network and no
 * clock read. Arguments: output JSON, LongMemEval-S file, the MemoryAgentBench claims export.
 */
public final class StaleTierSweep {

  static final int DIMENSION = 256;
  static final Instant MAB_EPOCH = Instant.parse("2000-01-01T00:00:00Z");
  static final String KU_PREDICATE = "knowledge-update";

  private static final String WRITER = "stale-tier";
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");
  private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}]+");
  private static final DateTimeFormatter LME_STAMP =
      DateTimeFormatter.ofPattern("yyyy/MM/dd '('EEE')' HH:mm", Locale.ENGLISH);
  private static final List<String> LEVELS = List.of("section", "arc", "global");

  /** Feature hashing over lower-cased word tokens, the derived-leak run's embedder. */
  static final Embedder HASHING =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[DIMENSION];
          var matcher = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
          var any = false;
          while (matcher.find()) {
            var hash = matcher.group().hashCode();
            vector[Math.floorMod(hash, DIMENSION)] += (hash & 0x100) == 0 ? 1f : -1f;
            any = true;
          }
          if (!any) {
            vector[0] = 1f;
          }
          return vector;
        }

        @Override
        public int dimension() {
          return DIMENSION;
        }
      };

  /** {@code MemoryStore}'s record key prefix ({@code RECORD_KEY_PREFIX}, private there). */
  static final String RECORD_KEY_PREFIX = "memory:";

  /** Stands in for a closed summary's text, which the measurement never reads. */
  private static final String CLOSED_SUMMARY_TEXT = "(closed summary, text not kept)";

  private StaleTierSweep() {}

  /**
   * An in-memory document store that keeps each value deflated and inflates it on read, so the
   * store reads back exactly the string it wrote. TTLs are refused rather than ignored: nothing
   * this harness writes carries one, and silently dropping one would change what is stored.
   */
  static final class DeflatedDocumentStore implements DocumentStore {
    private final java.util.concurrent.ConcurrentSkipListMap<String, byte[]> values =
        new java.util.concurrent.ConcurrentSkipListMap<>();

    @Override
    public void put(String key, String value) {
      values.put(key, deflate(value));
    }

    @Override
    public void put(String key, String value, java.time.Duration ttl) {
      throw new UnsupportedOperationException("no TTL in this harness: " + key);
    }

    @Override
    public boolean putIfAbsent(String key, String value) {
      return values.putIfAbsent(key, deflate(value)) == null;
    }

    @Override
    public java.util.Optional<String> get(String key) {
      return java.util.Optional.ofNullable(values.get(key)).map(DeflatedDocumentStore::inflate);
    }

    @Override
    public boolean contains(String key) {
      return values.containsKey(key);
    }

    @Override
    public boolean delete(String key) {
      return values.remove(key) != null;
    }

    @Override
    public List<String> keysWithPrefix(String prefix) {
      return List.copyOf(values.subMap(prefix, prefix + Character.MAX_VALUE).keySet());
    }

    @Override
    public int size() {
      return values.size();
    }

    @Override
    public void clear() {
      values.clear();
    }

    /** Nothing durable: a deleted value is already gone from the map. */
    @Override
    public void compact() {}

    @Override
    public void close() {
      values.clear();
    }

    private static byte[] deflate(String value) {
      var deflater = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED);
      try {
        deflater.setInput(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        deflater.finish();
        var out = new java.io.ByteArrayOutputStream();
        var buffer = new byte[1 << 16];
        while (!deflater.finished()) {
          out.write(buffer, 0, deflater.deflate(buffer));
        }
        return out.toByteArray();
      } finally {
        deflater.end();
      }
    }

    private static String inflate(byte[] value) {
      var inflater = new java.util.zip.Inflater();
      try {
        inflater.setInput(value);
        var out = new java.io.ByteArrayOutputStream();
        var buffer = new byte[1 << 16];
        while (!inflater.finished()) {
          var read = inflater.inflate(buffer);
          if (read == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
            throw new IllegalStateException("truncated deflate stream");
          }
          out.write(buffer, 0, read);
        }
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
      } catch (java.util.zip.DataFormatException e) {
        throw new IllegalStateException("corrupt deflate stream", e);
      } finally {
        inflater.end();
      }
    }
  }

  /** One write: a record's id, content, claim key (or none) and valid-from instant. */
  record Write(String id, String content, Map<String, String> claim, Instant at) {}

  /**
   * A question. {@code key} is its claim key when the dataset names one (LongMemEval-S); null means
   * it is mapped at scoring time from the store's readings (MemoryAgentBench).
   */
  record Question(String id, String sample, String text, String answer, String key) {}

  /** One segment: its writes in order and its questions. */
  record Segment(
      String id, List<Write> writes, List<Question> questions, Map<String, String> truth) {}

  record Dataset(String name, List<Segment> segments, Map<String, Object> notes) {}

  public static void main(String[] args) throws IOException {
    if (args.length != 3) {
      throw new IllegalArgumentException(
          "usage: StaleTierSweep <out.json> <longmemeval-s.json> <mab-cr-claims.json>");
    }
    var out = Path.of(args[0]);
    var datasets = List.of(longMemEval(Path.of(args[1])), memoryAgentBench(Path.of(args[2])));
    var result = new LinkedHashMap<String, Object>();
    result.put("protocol", "benchmark-results/2026-11-08-c10-stale-tier/README.md");
    result.put("summariser", "verbatim (join with newline)");
    result.put("embedder", "feature hashing, " + DIMENSION + " dimensions");
    result.put("admission", "AdmissionSettings.defaults()");
    result.put("routing", "Consolidation.onAdmission");
    var tiers = tiers();
    var tierNotes = new LinkedHashMap<String, Object>();
    // Ordered maps throughout: Map.of iterates in an order that changes between JVM runs, which
    // made two runs with identical measurements differ in the order of these two keys.
    tiers.forEach(
        (name, sizes) -> {
          var sizesNote = new LinkedHashMap<String, Object>();
          sizesNote.put("section", sizes[0]);
          sizesNote.put("arc", sizes[1]);
          tierNotes.put(name, sizesNote);
        });
    result.put("tiers", tierNotes);
    // A diagnostic subset: -Dmemory.bench.stale.only=<dataset> and -Dmemory.bench.stale.tiers=a,b.
    // A run that sets either says so in its result, so a subset cannot pass as the full sweep.
    var only = System.getProperty("memory.bench.stale.only", "");
    var tierFilter = System.getProperty("memory.bench.stale.tiers", "");
    if (!only.isEmpty() || !tierFilter.isEmpty()) {
      result.put("subset", "only=" + only + " tiers=" + tierFilter);
    }
    var data = new LinkedHashMap<String, Object>();
    for (var dataset : datasets) {
      if (!only.isEmpty() && !only.equals(dataset.name())) {
        continue;
      }
      var row = new LinkedHashMap<String, Object>(dataset.notes());
      var cells = new LinkedHashMap<String, Object>();
      for (var tier : tiers.entrySet()) {
        if (!tierFilter.isEmpty() && !List.of(tierFilter.split(",")).contains(tier.getKey())) {
          continue;
        }
        var started = System.nanoTime();
        var cell = measure(dataset, tier.getValue());
        System.out.printf(
            Locale.ROOT,
            "%-16s %-7s %s (%.1f s)%n",
            dataset.name(),
            tier.getKey(),
            cell.get("units"),
            (System.nanoTime() - started) / 1e9);
        cells.put(tier.getKey(), cell);
      }
      row.put("cells", cells);
      data.put(dataset.name(), row);
    }
    result.put("datasets", data);
    Files.createDirectories(out.toAbsolutePath().getParent());
    Files.writeString(
        out,
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(result)
            + "\n");
  }

  static Map<String, int[]> tiers() {
    var out = new LinkedHashMap<String, int[]>();
    out.put("server", new int[] {8, 6});
    out.put("fine", new int[] {2, 6});
    return Collections.unmodifiableMap(out);
  }

  /** Counts per scoring unit: scored, stale at any level, and stale per level. */
  private static final class Tally {
    int scored;
    int stale;
    final Map<String, Integer> byLevel = new LinkedHashMap<>();

    Tally() {
      LEVELS.forEach(level -> byLevel.put(level, 0));
    }

    void add(Map<String, Boolean> staleness) {
      scored++;
      if (staleness.containsValue(true)) {
        stale++;
      }
      staleness.forEach((level, isStale) -> byLevel.merge(level, isStale ? 1 : 0, Integer::sum));
    }

    Map<String, Object> toMap() {
      var map = new LinkedHashMap<String, Object>();
      map.put("scored", scored);
      map.put("stale", stale);
      map.put("staleRate", rate(stale, scored));
      byLevel.forEach(
          (level, count) -> {
            map.put("stale_" + level, count);
            map.put("staleRate_" + level, rate(count, scored));
          });
      return map;
    }
  }

  /** One cell: every segment of a dataset under one tier configuration. */
  static Map<String, Object> measure(Dataset dataset, int[] tier) {
    var keys = new Tally();
    var questions = new Tally();
    var questionCounts = new TreeMap<String, Integer>();
    var decisions = new TreeMap<String, Integer>();
    var calls = new AtomicLong();
    var reachedTier = 0;
    var written = 0;
    var derivedFromSuperseded = 0;
    var currentSummaries = 0;
    var storeDisagreesWithTruth = 0;
    var keysWithSeveralOpen = 0;
    Summarizer verbatim =
        (texts, instruction) -> {
          calls.incrementAndGet();
          return String.join("\n", texts);
        };
    for (var segment : dataset.segments()) {
      var scope = MemoryScope.of("bench", segment.id());
      // No text index: admission never reads it (MemoryStore.decide reads the content-hash,
      // claim-key and vector indexes), and BM25 keeps a term-frequency map per stored version,
      // which the verbatim summariser's re-derived globals (up to a whole context each) do not
      // fit. The documents are kept deflated for the same reason; what the store reads back is
      // byte for byte what it wrote.
      var documents = new DeflatedDocumentStore();
      try (var store =
          new MemoryStore(
              documents,
              new BruteForceVectorIndex(DIMENSION),
              null,
              RetrievalSettings.defaults())) {
        var tierWriter =
            Consolidation.over(store, verbatim, HASHING, scope, tier[0], tier[1], WRITER);
        Instant last = null;
        for (var write : segment.writes()) {
          last = last == null || write.at().isAfter(last) ? write.at() : last;
          var record =
              MemoryRecord.create(
                  write.id(),
                  scope,
                  MemoryType.SEMANTIC.id(),
                  write.content(),
                  write.claim(),
                  write.at());
          var decision =
              store.admit(
                  record,
                  HASHING.embed(write.content()),
                  AdmissionSettings.defaults(),
                  MemoryGovernor.none(),
                  last,
                  com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                      "benchmark: writes the engine directly"));
          decisions.merge(decision.getClass().getSimpleName(), 1, Integer::sum);
          tierWriter.onAdmission(decision, last);
          written++;
        }
        tierWriter.flush(last);
        // Observable while it runs: one line per segment, to stderr so the result stays clean.
        System.err.printf(
            Locale.ROOT,
            "  %s %dx%d %s: %d writes, %d summariser calls so far%n",
            dataset.name(),
            tier[0],
            tier[1],
            segment.id(),
            segment.writes().size(),
            calls.get());

        // Read one record at a time, keeping a closed summary's metadata and validity but not its
        // text, which the measurement never reads: after the fix the store holds thousands of
        // whole-context globals, and MemoryStore.records materialises all of them at once.
        var records = new HashMap<String, MemoryRecord>();
        for (var key : documents.keysWithPrefix(RECORD_KEY_PREFIX)) {
          var record = MemoryStore.decodeStored(documents.get(key).orElseThrow());
          if (record.scope().segmentKey().equals(scope.segmentKey())) {
            records.put(
                record.id(),
                levelOf(record.typeId()) != null && !current(record)
                    ? record.withContent(CLOSED_SUMMARY_TEXT)
                    : record);
          }
        }
        if (records.size() != store.size()) {
          throw new IllegalStateException(
              "read "
                  + records.size()
                  + " records under '"
                  + RECORD_KEY_PREFIX
                  + "' but the store holds "
                  + store.size()
                  + ": MemoryStore's record key prefix has changed");
        }
        var summaries = new LinkedHashMap<String, List<String>>();
        LEVELS.forEach(level -> summaries.put(level, new ArrayList<>()));
        var condensed = new LinkedHashSet<String>();
        var closures = new HashMap<String, Set<String>>();
        for (var record : records.values()) {
          var level = levelOf(record.typeId());
          if (level == null) {
            continue;
          }
          if (level.equals("section")) {
            condensed.addAll(sourcesOf(record));
          }
          if (!current(record)) {
            continue;
          }
          currentSummaries++;
          summaries.get(level).add(record.content());
          if (leaves(record.id(), records, closures).stream()
              .anyMatch(id -> records.containsKey(id) && !current(records.get(id)))) {
            derivedFromSuperseded++;
          }
        }
        reachedTier += condensed.size();

        var readings = readings(records.values());
        keysWithSeveralOpen += (int) readings.values().stream().filter(r -> r.open > 1).count();
        for (var entry : segment.truth().entrySet()) {
          var reading = readings.get(entry.getKey());
          if (reading != null && !entry.getValue().equals(reading.currentObject)) {
            storeDisagreesWithTruth++;
          }
        }
        if (dataset.name().equals("memoryagentbench-cr")) {
          for (var reading : readings.values()) {
            if (!reading.superseded.isEmpty()) {
              var staleness = staleness(reading, summaries);
              keys.add(staleness);
              if (DIAGNOSE && staleness.containsValue(true)) {
                diagnose(segment.id(), reading, staleness, readings.values());
              }
            }
          }
        }
        for (var question : segment.questions()) {
          var outcome = new String[1];
          var reading = readingFor(question, readings, outcome);
          if (reading == null) {
            questionCounts.merge(question.sample() + " " + outcome[0], 1, Integer::sum);
            continue;
          }
          questionCounts.merge(question.sample() + " scored", 1, Integer::sum);
          questions.add(staleness(reading, summaries));
        }
      }
    }
    var cell = new LinkedHashMap<String, Object>();
    var units = new LinkedHashMap<String, Object>();
    units.put("questions", questions.toMap());
    if (dataset.name().equals("memoryagentbench-cr")) {
      units.put("keys", keys.toMap());
    }
    cell.put("units", units);
    cell.put("questionCounts", questionCounts);
    cell.put("written", written);
    cell.put("decisions", decisions);
    cell.put("sourcesCondensedIntoASection", reachedTier);
    cell.put("currentSummaries", currentSummaries);
    cell.put("currentSummariesDerivedFromASupersededSource", derivedFromSuperseded);
    cell.put("summariserCalls", calls.get());
    cell.put("keysWhereStoreDisagreesWithExactParse", storeDisagreesWithTruth);
    cell.put("keysWithMoreThanOneOpenReading", keysWithSeveralOpen);
    return cell;
  }

  /**
   * The reading a question is scored against, or null with the reason in {@code outcome[0]}. A
   * named key must hold a superseded reading. Otherwise the question maps to the one key holding a
   * superseded reading whose subject appears in the lower-cased question and whose current object
   * equals the lower-cased gold answer; none or several leave it unscored.
   */
  private static Reading readingFor(
      Question question, Map<String, Reading> readings, String[] outcome) {
    if (question.key() != null) {
      var reading = readings.get(question.key());
      if (reading == null || reading.superseded.isEmpty()) {
        outcome[0] = "never corrected";
        return null;
      }
      return reading;
    }
    var text = normalise(question.text());
    Reading found = null;
    var matches = 0;
    for (var reading : readings.values()) {
      if (!reading.superseded.isEmpty()
          && question.answer().equals(reading.currentObject)
          && text.contains(reading.subject)) {
        found = reading;
        matches++;
      }
    }
    if (matches != 1) {
      outcome[0] = matches == 0 ? "unmapped" : "ambiguous";
      return null;
    }
    return found;
  }

  /** What the store holds for one claim key. */
  private static final class Reading {
    String subject;
    int open;
    String current;
    String currentObject;
    final Set<String> closed = new LinkedHashSet<>();
    final Set<String> superseded = new LinkedHashSet<>();
  }

  private static Map<String, Reading> readings(Iterable<MemoryRecord> records) {
    var out = new HashMap<String, Reading>();
    for (var record : records) {
      var subject = record.metadata().get("subject");
      var predicate = record.metadata().get("predicate");
      if (subject == null || predicate == null || record.typeId().startsWith("summary.")) {
        continue;
      }
      var reading = out.computeIfAbsent(keyOf(subject, predicate), k -> new Reading());
      reading.subject = subject;
      if (current(record)) {
        reading.open++;
        reading.current = record.content();
        reading.currentObject = record.metadata().get("object");
      } else {
        reading.closed.add(record.content());
      }
    }
    for (var reading : out.values()) {
      for (var text : reading.closed) {
        if (!text.equals(reading.current)) {
          reading.superseded.add(text);
        }
      }
    }
    return out;
  }

  /** Per level: a current summary carries a superseded reading and not the current one. */
  private static Map<String, Boolean> staleness(
      Reading reading, Map<String, List<String>> summaries) {
    var out = new LinkedHashMap<String, Boolean>();
    for (var level : LEVELS) {
      var stale = false;
      for (var summary : summaries.get(level)) {
        if ((reading.current == null || !summary.contains(reading.current))
            && reading.superseded.stream().anyMatch(summary::contains)) {
          stale = true;
          break;
        }
      }
      out.put(level, stale);
    }
    return out;
  }

  /**
   * {@code -Dmemory.bench.stale.diagnose=true}: one stderr line per stale key, naming its readings
   * and every current claim of another key whose text contains a superseded reading, which is how a
   * string match can count a key stale when no superseded record reached a summary.
   */
  static final boolean DIAGNOSE = Boolean.getBoolean("memory.bench.stale.diagnose");

  private static void diagnose(
      String segment,
      Reading reading,
      Map<String, Boolean> staleness,
      java.util.Collection<Reading> all) {
    var containers = new ArrayList<String>();
    for (var other : all) {
      if (other != reading
          && other.current != null
          && reading.superseded.stream().anyMatch(other.current::contains)) {
        containers.add(other.current);
      }
    }
    System.err.printf(
        Locale.ROOT,
        "STALE %s subject=%s current=%s superseded=%s levels=%s containedIn=%s%n",
        segment,
        reading.subject,
        reading.current,
        reading.superseded,
        staleness,
        containers);
  }

  private static String levelOf(String typeId) {
    return switch (typeId) {
      case Consolidation.SECTION_TYPE -> "section";
      case Consolidation.ARC_TYPE -> "arc";
      case Consolidation.GLOBAL_TYPE -> "global";
      default -> null;
    };
  }

  private static List<String> sourcesOf(MemoryRecord record) {
    var csv = record.metadata().get(Consolidation.DERIVED_FROM_KEY);
    return csv == null || csv.isBlank() ? List.of() : List.of(csv.split(","));
  }

  private static boolean current(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  /** The leaf sources of a derived record, following {@code derivedFrom} through summaries. */
  private static Set<String> leaves(
      String id, Map<String, MemoryRecord> records, Map<String, Set<String>> memo) {
    var known = memo.get(id);
    if (known != null) {
      return known;
    }
    var out = new LinkedHashSet<String>();
    var record = records.get(id);
    var sources = record == null ? List.<String>of() : sourcesOf(record);
    if (sources.isEmpty()) {
      out.add(id);
    } else {
      for (var source : sources) {
        out.addAll(leaves(source, records, memo));
      }
    }
    var frozen = Collections.unmodifiableSet(out);
    memo.put(id, frozen);
    return frozen;
  }

  private static String keyOf(String subject, String predicate) {
    return subject + "\u0000" + predicate;
  }

  private static Object rate(int count, int of) {
    return of == 0 ? null : Math.round((double) count / of * 1_000_000d) / 1_000_000d;
  }

  /** ground_truth.py's {@code key}: collapse whitespace, drop a trailing period, lower case. */
  static String normalise(String text) {
    var out = text.strip();
    while (out.endsWith(".")) {
      out = out.substring(0, out.length() - 1);
    }
    return WHITESPACE.matcher(out).replaceAll(" ").strip().toLowerCase(Locale.ROOT);
  }

  // --- datasets ------------------------------------------------------------

  /**
   * LongMemEval-S knowledge-update questions. Evidence turns become claims on one key per question
   * (the scripted gold extractor of the protocol); every other turn is a plain record.
   */
  static Dataset longMemEval(Path file) {
    var mapper = new ObjectMapper();
    var segments = new ArrayList<Segment>();
    var questions = 0;
    var knowledgeUpdate = 0;
    var withoutEvidence = 0;
    try (var parser = new JsonFactory(mapper).createParser(Files.newInputStream(file))) {
      if (parser.nextToken() != JsonToken.START_ARRAY) {
        throw new IllegalStateException("expected a JSON array at the root of " + file);
      }
      while (parser.nextToken() == JsonToken.START_OBJECT) {
        JsonNode question = mapper.readTree(parser);
        questions++;
        if (!question.path("question_type").asText().equals("knowledge-update")) {
          continue;
        }
        knowledgeUpdate++;
        var qid = question.path("question_id").asText();
        var subject = "lme:" + qid;
        var writes = new ArrayList<Write>();
        var evidence = 0;
        var sessionIds = question.path("haystack_session_ids");
        var sessions = question.path("haystack_sessions");
        var dates = question.path("haystack_dates");
        for (var i = 0; i < sessionIds.size(); i++) {
          var when = lmeTime(dates.path(i).asText());
          var turns = sessions.path(i);
          for (var t = 0; t < turns.size(); t++) {
            var turn = turns.path(t);
            var id = sessionIds.path(i).asText() + "#" + t;
            var text = turn.path("role").asText() + ": " + turn.path("content").asText();
            Map<String, String> claim = Map.of();
            if (turn.path("has_answer").asBoolean()) {
              claim = Map.of("subject", subject, "predicate", KU_PREDICATE, "object", id);
              evidence++;
            }
            writes.add(new Write(id, text, claim, when));
          }
        }
        if (evidence == 0) {
          withoutEvidence++;
        }
        segments.add(
            new Segment(
                qid,
                writes,
                List.of(
                    new Question(
                        qid,
                        "knowledge-update",
                        question.path("question").asText(),
                        question.path("answer").asText(),
                        keyOf(subject, KU_PREDICATE))),
                Map.of()));
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read LongMemEval at " + file, e);
    }
    var notes = new LinkedHashMap<String, Object>();
    notes.put("file", file.getFileName().toString());
    notes.put("sha256", sha256(file));
    notes.put("questions", questions);
    notes.put("knowledgeUpdateQuestions", knowledgeUpdate);
    notes.put("knowledgeUpdateWithoutEvidenceTurns", withoutEvidence);
    return new Dataset("longmemeval-s-ku", segments, notes);
  }

  /** MemoryAgentBench Conflict_Resolution from {@code export_cr_claims.py}'s exact parse. */
  static Dataset memoryAgentBench(Path file) {
    JsonNode root;
    try {
      root = new ObjectMapper().readTree(file.toFile());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the claims export at " + file, e);
    }
    var segments = new ArrayList<Segment>();
    var contexts = new ArrayList<Map<String, Object>>();
    for (var context : root.path("contexts")) {
      var label = context.path("label").asText();
      var writes = new ArrayList<Write>();
      var truth = new HashMap<String, String>();
      var latest = new HashMap<String, Integer>();
      var keyed = 0;
      for (var statement : context.path("statements")) {
        var position = statement.path("position").asInt();
        var at = MAB_EPOCH.plusSeconds(position);
        var id = label + "-" + position;
        Map<String, String> claim = Map.of();
        if (statement.has("subject")) {
          var subject = statement.path("subject").asText();
          var predicate = statement.path("predicate").asText();
          var object = statement.path("object").asText();
          claim = Map.of("subject", subject, "predicate", predicate, "object", object);
          var key = keyOf(subject, predicate);
          if (!latest.containsKey(key) || position > latest.get(key)) {
            latest.put(key, position);
            truth.put(key, object);
          }
          keyed++;
        }
        writes.add(new Write(id, statement.path("text").asText(), claim, at));
      }
      var questions = new ArrayList<Question>();
      for (var question : context.path("questions")) {
        var sample = question.path("sample").asText();
        questions.add(
            new Question(
                sample + "/" + question.path("index").asInt(),
                sample.contains("_sh_") ? "single-hop" : "multi-hop",
                question.path("question").asText(),
                normalise(question.path("answer").asText()),
                null));
      }
      segments.add(new Segment("mab-" + label, writes, questions, truth));
      var note = new LinkedHashMap<String, Object>();
      note.put("label", label);
      note.put("contextSha256", context.path("contextSha256").asText());
      note.put("statements", writes.size());
      note.put("keyedStatements", keyed);
      note.put("unmatchedStatements", context.path("unmatched").asInt());
      note.put("questions", questions.size());
      contexts.add(note);
    }
    var notes = new LinkedHashMap<String, Object>();
    notes.put("file", file.getFileName().toString());
    notes.put("sha256", sha256(file));
    notes.put("dataset", root.path("dataset").asText());
    notes.put("revision", root.path("revision").asText());
    notes.put("contexts", contexts);
    return new Dataset("memoryagentbench-cr", segments, notes);
  }

  private static Instant lmeTime(String stamp) {
    return LocalDateTime.parse(stamp.strip(), LME_STAMP).toInstant(ZoneOffset.UTC);
  }

  private static String sha256(Path file) {
    try (var in = Files.newInputStream(file)) {
      var digest = java.security.MessageDigest.getInstance("SHA-256");
      var buffer = new byte[1 << 16];
      int read;
      while ((read = in.read(buffer)) > 0) {
        digest.update(buffer, 0, read);
      }
      return java.util.HexFormat.of().formatHex(digest.digest());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
