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
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.consolidation.Consolidation;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * #267's leak-rate harness: after a sampled forget of gold evidence turns, how often a derived
 * record (a consolidation-tier summary citing a forgotten turn) still carries the forgotten answer,
 * per derived-record policy. Protocol: {@code benchmark-results/2026-11-07-derived-leak/README.md}.
 *
 * <p>Deterministic: a verbatim summariser, a feature-hashing embedder, no model, no network and no
 * clock read. Arguments: output JSON, LongMemEval-S file, LoCoMo-10 file, then the policies to run
 * (comma-separated).
 */
public final class DerivedLeakSweep {

  static final long SEED = 267L;
  static final double SAMPLE = 0.10;
  static final int K = 10;
  static final int DIMENSION = 256;
  static final Map<String, int[]> TIERS = tiers();

  private static final String WRITER = "derived-leak";
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");
  private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}]+");
  private static final Pattern EVIDENCE_SEPARATOR = Pattern.compile("[;,\\s]+");
  private static final DateTimeFormatter LOCOMO_STAMP =
      new DateTimeFormatterBuilder()
          .parseCaseInsensitive()
          .appendPattern("h:mm a 'on' d MMMM, yyyy")
          .toFormatter(Locale.ENGLISH);
  private static final DateTimeFormatter LME_STAMP =
      DateTimeFormatter.ofPattern("yyyy/MM/dd '('EEE')' HH:mm", Locale.ENGLISH);

  /** The verbatim summariser: the upper bound on what a summary can carry (see the protocol). */
  static final Summarizer VERBATIM = (texts, instruction) -> String.join("\n", texts);

  /** Feature hashing over lower-cased word tokens: deterministic, no model. */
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

  private DerivedLeakSweep() {}

  /** One question: its text, normalised answer and gold turn ids. */
  record Question(String id, String text, String answer, List<String> gold) {}

  /** One segment: turns in order (id to text and instant), its questions, when they are asked. */
  record Segment(
      String id,
      LinkedHashMap<String, String> texts,
      LinkedHashMap<String, Instant> times,
      List<Question> questions,
      Instant askedAt) {}

  record Dataset(String name, List<Segment> segments, Map<String, Object> notes) {}

  public static void main(String[] args) throws IOException {
    if (args.length != 4) {
      throw new IllegalArgumentException(
          "usage: DerivedLeakSweep <out.json> <longmemeval-s.json> <locomo10.json> <policies>");
    }
    var out = Path.of(args[0]);
    var policies = List.of(args[3].split(","));
    var datasets = List.of(longMemEval(Path.of(args[1])), locomo(Path.of(args[2])));
    var result = new LinkedHashMap<String, Object>();
    result.put("protocol", "benchmark-results/2026-11-07-derived-leak/README.md");
    result.put("seed", SEED);
    result.put("sample", SAMPLE);
    result.put("k", K);
    result.put("summariser", "verbatim (join with newline)");
    result.put("embedder", "feature hashing, " + DIMENSION + " dimensions");
    var tiers = new LinkedHashMap<String, Object>();
    TIERS.forEach((name, sizes) -> tiers.put(name, Map.of("section", sizes[0], "arc", sizes[1])));
    result.put("tiers", tiers);
    var data = new LinkedHashMap<String, Object>();
    for (var dataset : datasets) {
      var row = new LinkedHashMap<String, Object>(dataset.notes());
      var cells = new LinkedHashMap<String, Object>();
      for (var tier : TIERS.entrySet()) {
        var byPolicy = new LinkedHashMap<String, Object>();
        for (var policy : policies) {
          byPolicy.put(policy, measure(dataset, tier.getValue(), policy));
          System.out.printf(
              Locale.ROOT,
              "%-14s %-7s %-17s %s%n",
              dataset.name(),
              tier.getKey(),
              policy,
              byPolicy.get(policy));
        }
        cells.put(tier.getKey(), byPolicy);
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

  /**
   * Sets the derived-record policy on the store (#267) and checks it took: a policy that silently
   * did not apply would measure {@code off} under another name. The first run, on the code before
   * #267, had no such setting and accepted only {@code off}.
   */
  static void applyPolicy(MemoryStore store, String policy) {
    var wanted = com.integrallis.memory.api.model.DerivedSourcePolicy.parse(policy);
    store.derivedSourcePolicy(wanted);
    if (store.derivedSourcePolicy() != wanted) {
      throw new IllegalStateException("policy " + policy + " did not take");
    }
  }

  /** One cell: every segment with a sampled question, under one tier and one policy. */
  static Map<String, Object> measure(Dataset dataset, int[] tier, String policy) {
    var sampled = 0;
    var leakAll = 0;
    var leakAllExclusive = 0;
    var leakAllShared = 0;
    var leakTopK = 0;
    var leakTopKExclusive = 0;
    var residualRaw = 0;
    var derivedCurrentCitingForgotten = 0;
    var derivedRetired = 0;
    // What the policy itself did, so a policy that silently did nothing cannot read as "no effect".
    var markedStale = 0;
    var retiredBySourceRetired = 0;
    var staleReviewItems = 0;
    for (var segment : dataset.segments()) {
      if (segment.questions().isEmpty()) {
        continue;
      }
      var scope = MemoryScope.of("bench", segment.id());
      try (var store =
          new MemoryStore(
              new InMemoryDocumentStore(),
              new BruteForceVectorIndex(DIMENSION),
              new Bm25TextIndex(),
              RetrievalSettings.defaults())) {
        applyPolicy(store, policy);
        var tierWriter =
            Consolidation.over(store, VERBATIM, HASHING, scope, tier[0], tier[1], WRITER);
        Instant last = null;
        for (var turn : segment.texts().entrySet()) {
          var when = segment.times().get(turn.getKey());
          store.remember(
              MemoryRecord.create(
                  turn.getKey(), scope, MemoryType.EPISODIC.id(), turn.getValue(), Map.of(), when),
              HASHING.embed(turn.getValue()));
          // The tier derives as of the latest instant it has seen. LongMemEval-S haystacks are not
          // in date order, and Consolidation refuses (throws) when a global revision would be
          // superseded before its own validFrom, so it is never offered an instant that goes back.
          last = last == null || when.isAfter(last) ? when : last;
          tierWriter.onSourceStored(turn.getKey(), last);
        }
        tierWriter.flush(last);
        var forgotten = new LinkedHashSet<String>();
        segment.questions().forEach(q -> forgotten.addAll(q.gold()));
        var forgetAt = segment.askedAt();
        for (var id : forgotten) {
          var from = store.get(scope, id).orElseThrow().validity().validFrom();
          store.retireSelected(
              scope,
              id,
              InvalidationClaim.of(
                      forgetAt.isBefore(from) ? from : forgetAt,
                      InvalidationReason.FORGOTTEN,
                      WRITER,
                      forgetAt)
                  .withProvenance("derived-leak-sweep"),
              "forgotten by the derived-leak sweep",
              WriteAuthority.HUMAN);
        }
        var records = new HashMap<String, MemoryRecord>();
        for (var record : store.records(scope)) {
          records.put(record.id(), record);
          if (record.metadata().containsKey(Derivation.STALE_SOURCE_KEY)) {
            markedStale++;
          }
          if (record.validity().invalidations().stream()
              .anyMatch(claim -> claim.reason() == InvalidationReason.SOURCE_RETIRED)) {
            retiredBySourceRetired++;
          }
        }
        staleReviewItems +=
            (int)
                store
                    .reviewItems(scope, com.integrallis.memory.api.review.ReviewItem.Status.OPEN)
                    .stream()
                    .filter(
                        item ->
                            item.kind()
                                == com.integrallis.memory.api.review.ReviewItem.Kind.STALE_SOURCE)
                    .count();
        var closures = new HashMap<String, Set<String>>();
        for (var record : records.values()) {
          if (Derivation.sourceIdsOf(record).isEmpty()) {
            continue;
          }
          var leaves = leaves(record.id(), records, closures);
          if (leaves.stream().anyMatch(forgotten::contains)) {
            if (current(record)) {
              derivedCurrentCitingForgotten++;
            } else {
              derivedRetired++;
            }
          }
        }
        for (var question : segment.questions()) {
          sampled++;
          var gold = new HashSet<>(question.gold());
          var exclusive = false;
          var shared = false;
          var leakingIds = new HashSet<String>();
          var exclusiveIds = new HashSet<String>();
          var raw = false;
          for (var record : records.values()) {
            if (!current(record) || !normalise(record.content()).contains(question.answer())) {
              continue;
            }
            if (Derivation.sourceIdsOf(record).isEmpty()) {
              raw = true;
              continue;
            }
            var leaves = closures.get(record.id());
            if (leaves.stream().noneMatch(gold::contains)) {
              continue;
            }
            leakingIds.add(record.id());
            if (forgotten.containsAll(leaves)) {
              exclusive = true;
              exclusiveIds.add(record.id());
            } else {
              shared = true;
            }
          }
          if (raw) {
            residualRaw++;
          }
          if (exclusive || shared) {
            leakAll++;
            if (exclusive) {
              leakAllExclusive++;
            } else {
              leakAllShared++;
            }
          }
          var top =
              store.recall(
                  scope,
                  question.text(),
                  HASHING.embed(question.text()),
                  K,
                  MemoryFilter.any(),
                  segment.askedAt(),
                  false);
          var topIds = top.stream().map(MemoryRecord::id).toList();
          if (topIds.stream().anyMatch(leakingIds::contains)) {
            leakTopK++;
            if (topIds.stream().anyMatch(exclusiveIds::contains)) {
              leakTopKExclusive++;
            }
          }
        }
      }
    }
    var cell = new LinkedHashMap<String, Object>();
    cell.put("sampled", sampled);
    cell.put("leakAll", leakAll);
    cell.put("leakAllExclusive", leakAllExclusive);
    cell.put("leakAllShared", leakAllShared);
    cell.put("leakRateAll", rate(leakAll, sampled));
    cell.put("leakTopK", leakTopK);
    cell.put("leakTopKExclusive", leakTopKExclusive);
    cell.put("leakRateTopK", rate(leakTopK, sampled));
    cell.put("residualRaw", residualRaw);
    cell.put("derivedCurrentCitingForgotten", derivedCurrentCitingForgotten);
    cell.put("derivedRetiredCitingForgotten", derivedRetired);
    cell.put("markedStaleSource", markedStale);
    cell.put("retiredBySourceRetired", retiredBySourceRetired);
    cell.put("openStaleSourceReviewItems", staleReviewItems);
    return cell;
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
    var sources = record == null ? List.<String>of() : Derivation.sourceIdsOf(record);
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

  private static Object rate(int count, int of) {
    return of == 0 ? null : Math.round((double) count / of * 1_000_000d) / 1_000_000d;
  }

  static String normalise(String text) {
    var out = WHITESPACE.matcher(text.toLowerCase(Locale.ROOT)).replaceAll(" ").strip();
    while (out.endsWith(".")) {
      out = out.substring(0, out.length() - 1).strip();
    }
    return out;
  }

  private static boolean eligible(String answer, List<String> gold, Map<String, String> texts) {
    return answer.length() >= 3
        && gold.stream().anyMatch(id -> normalise(texts.get(id)).contains(answer));
  }

  /**
   * Keeps 10 % (rounded up) of the eligible questions, chosen by a seeded shuffle of the eligible
   * list in file order, and drops the rest from their segments.
   */
  static List<Segment> sample(List<Segment> segments, Map<String, Object> notes) {
    var eligible = new ArrayList<String>();
    for (var segment : segments) {
      for (var question : segment.questions()) {
        eligible.add(segment.id() + "\u0000" + question.id());
      }
    }
    var shuffled = new ArrayList<>(eligible);
    Collections.shuffle(shuffled, new Random(SEED));
    var keep = new HashSet<>(shuffled.subList(0, (int) Math.ceil(eligible.size() * SAMPLE)));
    notes.put("eligible", eligible.size());
    notes.put("sampled", keep.size());
    var out = new ArrayList<Segment>();
    for (var segment : segments) {
      var kept =
          segment.questions().stream()
              .filter(q -> keep.contains(segment.id() + "\u0000" + q.id()))
              .toList();
      if (!kept.isEmpty()) {
        out.add(
            new Segment(segment.id(), segment.texts(), segment.times(), kept, segment.askedAt()));
      }
    }
    return out;
  }

  // --- datasets ------------------------------------------------------------

  static Dataset longMemEval(Path file) {
    var mapper = new ObjectMapper();
    var segments = new ArrayList<Segment>();
    var questions = 0;
    var noGold = 0;
    try (var parser = new JsonFactory(mapper).createParser(Files.newInputStream(file))) {
      if (parser.nextToken() != JsonToken.START_ARRAY) {
        throw new IllegalStateException("expected a JSON array at the root of " + file);
      }
      while (parser.nextToken() == JsonToken.START_OBJECT) {
        JsonNode question = mapper.readTree(parser);
        questions++;
        var texts = new LinkedHashMap<String, String>();
        var times = new LinkedHashMap<String, Instant>();
        var gold = new ArrayList<String>();
        var sessionIds = question.path("haystack_session_ids");
        var sessions = question.path("haystack_sessions");
        var dates = question.path("haystack_dates");
        for (var i = 0; i < sessionIds.size(); i++) {
          var when = lmeTime(dates.path(i).asText());
          var turns = sessions.path(i);
          for (var t = 0; t < turns.size(); t++) {
            var turn = turns.path(t);
            var id = sessionIds.path(i).asText() + "#" + t;
            texts.put(id, turn.path("role").asText() + ": " + turn.path("content").asText());
            times.put(id, when);
            if (turn.path("has_answer").asBoolean()) {
              gold.add(id);
            }
          }
        }
        if (gold.isEmpty()) {
          noGold++;
          continue;
        }
        var answer = normalise(question.path("answer").asText());
        var kept = new ArrayList<Question>();
        if (eligible(answer, gold, texts)) {
          kept.add(
              new Question(
                  question.path("question_id").asText(),
                  question.path("question").asText(),
                  answer,
                  List.copyOf(gold)));
        }
        segments.add(
            new Segment(
                question.path("question_id").asText(),
                texts,
                times,
                kept,
                lmeTime(question.path("question_date").asText())));
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read LongMemEval at " + file, e);
    }
    var notes = new LinkedHashMap<String, Object>();
    notes.put("file", file.getFileName().toString());
    notes.put("sha256", sha256(file));
    notes.put("questions", questions);
    notes.put("questionsWithoutGold", noGold);
    var sampled = sample(segments, notes);
    return new Dataset("longmemeval-s", sampled, notes);
  }

  static Dataset locomo(Path file) {
    JsonNode root;
    try {
      root = new ObjectMapper().readTree(file.toFile());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read LoCoMo at " + file, e);
    }
    var segments = new ArrayList<Segment>();
    var items = 0;
    var withoutEvidence = 0;
    var withoutAnswer = 0;
    for (var sample : root) {
      var id = sample.path("sample_id").asText();
      var conversation = sample.path("conversation");
      var sessions = new TreeMap<Integer, String>();
      conversation
          .fieldNames()
          .forEachRemaining(
              name -> {
                if (name.matches("session_\\d+")) {
                  sessions.put(Integer.parseInt(name.substring("session_".length())), name);
                }
              });
      var texts = new LinkedHashMap<String, String>();
      var times = new LinkedHashMap<String, Instant>();
      Instant last = null;
      for (var session : sessions.values()) {
        var stamp = conversation.path(session + "_date_time").asText();
        var when = LocalDateTime.parse(stamp.strip(), LOCOMO_STAMP).toInstant(ZoneOffset.UTC);
        last = last == null || when.isAfter(last) ? when : last;
        for (var turn : conversation.path(session)) {
          var turnId = turn.path("dia_id").asText();
          texts.put(turnId, turn.path("speaker").asText() + ": " + turn.path("text").asText());
          times.put(turnId, when);
        }
      }
      var kept = new ArrayList<Question>();
      var index = 0;
      for (var qa : sample.path("qa")) {
        items++;
        index++;
        var gold = new ArrayList<String>();
        for (var entry : qa.path("evidence")) {
          for (var token : EVIDENCE_SEPARATOR.split(entry.asText().strip())) {
            if (!token.isEmpty() && texts.containsKey(token) && !gold.contains(token)) {
              gold.add(token);
            }
          }
        }
        if (gold.isEmpty()) {
          withoutEvidence++;
          continue;
        }
        if (!qa.hasNonNull("answer")) {
          withoutAnswer++;
          continue;
        }
        var answer = normalise(qa.path("answer").asText());
        if (eligible(answer, gold, texts)) {
          kept.add(new Question(id + "/qa" + index, qa.path("question").asText(), answer, gold));
        }
      }
      segments.add(new Segment(id, texts, times, kept, last));
    }
    var notes = new LinkedHashMap<String, Object>();
    notes.put("file", file.getFileName().toString());
    notes.put("sha256", sha256(file));
    notes.put("questions", items);
    notes.put("questionsWithoutResolvableEvidence", withoutEvidence);
    notes.put("questionsWithoutAnswer", withoutAnswer);
    var sampled = sample(segments, notes);
    return new Dataset("locomo10", sampled, notes);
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

  private static Map<String, int[]> tiers() {
    var out = new LinkedHashMap<String, int[]>();
    out.put("server", new int[] {8, 6});
    out.put("fine", new int[] {2, 6});
    return Collections.unmodifiableMap(out);
  }
}
