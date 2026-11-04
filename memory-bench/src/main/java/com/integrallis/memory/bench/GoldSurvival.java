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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.bench.dataset.EvalSet;
import com.integrallis.memory.bench.dataset.LongMemEvalEvalSet;
import com.integrallis.memory.core.LifecycleMaintenance;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.types.TypeRegistry;
import com.integrallis.memory.server.profile.ProfileLoader;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * #85's gold-survival harness: how much of a dataset's gold evidence the type lifecycle leaves
 * eligible for recall at the moment the questions are asked, per profile, per memory type and per
 * dataset. Protocol: {@code benchmark-results/2026-11-04-w3.8-gold-survival/README.md}.
 *
 * <p>Every turn is written straight into a {@link MemoryStore} as a memory of the type under test
 * (admission bypassed), dated by its session, and {@link LifecycleMaintenance#maintain} runs once
 * at each horizon on a fresh store. A gold memory survives if its validity is still open and it is
 * still the current record. Deterministic: no model, no embedder, no network, and no clock read.
 *
 * <p>Arguments: the output JSON path, the LongMemEval-S file and the LoCoMo-10 file.
 */
public final class GoldSurvival {

  /** The horizons, in days after the dataset's own question time; 0 is the decision horizon. */
  static final List<Integer> HORIZON_DAYS = List.of(0, 1, 7, 30, 90, 365);

  /** {@code adhoc} (no profile named) and every bundled profile. */
  static final List<String> PROFILES = profiles();

  private static final String MAINTENANCE_WRITER = "gold-survival";
  private static final float[] VECTOR = {1f};

  /** e.g. {@code 1:56 pm on 8 May, 2023}. */
  private static final DateTimeFormatter LOCOMO_STAMP =
      new DateTimeFormatterBuilder()
          .parseCaseInsensitive()
          .appendPattern("h:mm a 'on' d MMMM, yyyy")
          .toFormatter(Locale.ENGLISH);

  private static final Pattern EVIDENCE_SEPARATOR = Pattern.compile("[;,\\s]+");

  private GoldSurvival() {}

  /**
   * One segment's worth of data: its turns in order with their instants, its gold turn ids, the
   * gold of each question asked of it, and when the questions are asked.
   */
  record Segment(
      String id,
      Map<String, Instant> turns,
      Set<String> gold,
      List<Set<String>> questions,
      Instant askedAt) {

    Segment {
      Objects.requireNonNull(id, "id");
      turns = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(turns));
      gold = Set.copyOf(gold);
      questions = questions.stream().map(Set::copyOf).toList();
      Objects.requireNonNull(askedAt, "askedAt");
      for (var g : gold) {
        if (!turns.containsKey(g)) {
          throw new IllegalArgumentException("gold " + g + " is not a turn of " + id);
        }
      }
    }
  }

  /** A dataset as the harness reads it: its segments and what was set aside while reading. */
  record Dataset(String name, String file, List<Segment> segments, Map<String, Object> notes) {}

  /** One cell: gold memories, how many survived, and the questions whose gold all survived. */
  record Cell(long gold, long surviving, long questions, long questionsAllSurviving) {

    double survival() {
      return gold == 0 ? Double.NaN : (double) surviving / gold;
    }

    double questionSurvival() {
      return questions == 0 ? Double.NaN : (double) questionsAllSurviving / questions;
    }

    Map<String, Object> toMap() {
      var out = new LinkedHashMap<String, Object>();
      out.put("gold", gold);
      out.put("surviving", surviving);
      out.put("survival", round(survival()));
      out.put("questions", questions);
      out.put("questionsAllSurviving", questionsAllSurviving);
      out.put("questionSurvival", round(questionSurvival()));
      return out;
    }
  }

  /**
   * The type registry a profile runs. No profile can set lifecycle constants yet ({@code
   * ProfileLoader}'s sections are admission, isolation, validation, events and review), and the
   * server's registry is {@link TypeRegistry#discover()} when no verticals file is named ({@code
   * MemoryServerConfig.typeRegistry}), so today every profile gets the same registry. Kept as one
   * function so a profile that gains lifecycle settings changes its rows here and nowhere else.
   *
   * <p>With {@code -Dmemory.bench.goldSurvival.referenceDecay=true} the registry carries the
   * reference episodic and workflow decay ({@link TypeRegistry#withReferenceDecay()}), which were
   * the built-in defaults when E119 was measured. That reproduces E119 on a build where the
   * defaults have since shipped off.
   */
  static TypeRegistry registryFor(String profile) {
    Objects.requireNonNull(profile, "profile");
    return referenceDecay()
        ? TypeRegistry.discover().withReferenceDecay()
        : TypeRegistry.discover();
  }

  private static boolean referenceDecay() {
    return Boolean.getBoolean("memory.bench.goldSurvival.referenceDecay");
  }

  private static String registryLabel() {
    return referenceDecay()
        ? "TypeRegistry.discover().withReferenceDecay()"
        : "TypeRegistry.discover()";
  }

  public static void main(String[] args) throws IOException {
    if (args.length != 3) {
      throw new IllegalArgumentException(
          "usage: GoldSurvival <out.json> <longmemeval-s.json> <locomo10.json>");
    }
    var out = Path.of(args[0]);
    var datasets = List.of(longMemEval(Path.of(args[1])), locomo(Path.of(args[2])));
    var json = run(datasets);
    Files.createDirectories(out.toAbsolutePath().getParent());
    var mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    Files.writeString(out, mapper.writeValueAsString(json) + "\n");
    System.out.println(summary(json));
  }

  /** Every cell for every profile, dataset, type and horizon, as the result file records them. */
  static Map<String, Object> run(List<Dataset> datasets) {
    var result = new LinkedHashMap<String, Object>();
    result.put("protocol", "benchmark-results/2026-11-04-w3.8-gold-survival/README.md");
    result.put("horizonsDays", HORIZON_DAYS);
    result.put("decisionHorizonDays", 0);
    result.put("defaultImportance", MemoryRecord.DEFAULT_IMPORTANCE);
    var data = new LinkedHashMap<String, Object>();
    for (var dataset : datasets) {
      var notes = new LinkedHashMap<String, Object>();
      notes.put("file", dataset.file());
      notes.put("segments", dataset.segments().size());
      notes.put("turns", dataset.segments().stream().mapToLong(s -> s.turns().size()).sum());
      notes.put("gold", dataset.segments().stream().mapToLong(s -> s.gold().size()).sum());
      notes.put(
          "questions", dataset.segments().stream().mapToLong(s -> s.questions().size()).sum());
      notes.put(
          "largestSegment",
          dataset.segments().stream().mapToInt(s -> s.turns().size()).max().orElse(0));
      // Gold dated after its question is not yet valid at the decision horizon, so maintenance
      // passes over it; counted so a survival propped up by future-dated gold cannot pass unseen.
      notes.put(
          "goldDatedAfterQuestion",
          dataset.segments().stream()
              .mapToLong(
                  s -> s.gold().stream().filter(g -> s.turns().get(g).isAfter(s.askedAt())).count())
              .sum());
      notes.putAll(dataset.notes());
      data.put(dataset.name(), notes);
    }
    result.put("datasets", data);

    // Registries are compared by what they describe, so profiles that share one are computed once
    // and the result says so rather than presenting copies as separate measurements.
    var computed = new LinkedHashMap<String, Map<String, Object>>();
    var profiles = new LinkedHashMap<String, Object>();
    for (var profile : PROFILES) {
      var registry = registryFor(profile);
      var description = describe(registry);
      var row = new LinkedHashMap<String, Object>();
      row.put("registry", registryLabel());
      row.put("types", description);
      var first = computed.keySet().stream().filter(k -> computed.get(k).equals(description));
      var sameAs = first.findFirst();
      if (sameAs.isPresent()) {
        row.put("sameRegistryAs", sameAs.get());
        row.put("cells", ((Map<?, ?>) profiles.get(sameAs.get())).get("cells"));
      } else {
        row.put("cells", cells(registry, datasets));
        computed.put(profile, description);
      }
      profiles.put(profile, row);
    }
    result.put("profiles", profiles);
    return result;
  }

  private static Map<String, Object> cells(TypeRegistry registry, List<Dataset> datasets) {
    var byDataset = new LinkedHashMap<String, Object>();
    for (var dataset : datasets) {
      var byType = new LinkedHashMap<String, Object>();
      for (var spec : sorted(registry)) {
        var byHorizon = new LinkedHashMap<String, Object>();
        for (var days : HORIZON_DAYS) {
          byHorizon.put(
              Integer.toString(days),
              survival(registry, spec.typeId(), dataset.segments(), days).toMap());
        }
        byType.put(spec.typeId(), byHorizon);
      }
      byDataset.put(dataset.name(), byType);
    }
    return byDataset;
  }

  /**
   * Gold survival for one type at one horizon: each segment written as that type into a fresh
   * store, one maintenance pass at its question time plus {@code days}, gold counted. Segments run
   * in parallel; the counts are sums, so the result does not depend on the order they finish in.
   */
  static Cell survival(TypeRegistry registry, String typeId, List<Segment> segments, int days) {
    var maintenance = new LifecycleMaintenance(registry, MAINTENANCE_WRITER);
    var cells =
        segments.parallelStream()
            .map(segment -> survival(maintenance, typeId, segment, days))
            .toList();
    long gold = 0;
    long surviving = 0;
    long questions = 0;
    long allSurviving = 0;
    for (var cell : cells) {
      gold += cell.gold();
      surviving += cell.surviving();
      questions += cell.questions();
      allSurviving += cell.questionsAllSurviving();
    }
    return new Cell(gold, surviving, questions, allSurviving);
  }

  private static Cell survival(
      LifecycleMaintenance maintenance, String typeId, Segment segment, int days) {
    var scope = MemoryScope.of("bench", segment.id());
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(1),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
      for (var turn : segment.turns().entrySet()) {
        store.remember(
            MemoryRecord.create(
                turn.getKey(), scope, typeId, turn.getKey(), Map.of(), turn.getValue()),
            VECTOR);
      }
      maintenance.maintain(store, scope, segment.askedAt().plus(Duration.ofDays(days)));
      var alive = new java.util.HashSet<String>();
      for (var record : store.records(scope)) {
        if (record.validity().isOpenValidity() && record.validity().isCurrentRecord()) {
          alive.add(record.id());
        }
      }
      var surviving = segment.gold().stream().filter(alive::contains).count();
      var allSurviving = segment.questions().stream().filter(alive::containsAll).count();
      return new Cell(segment.gold().size(), surviving, segment.questions().size(), allSurviving);
    }
  }

  // --- datasets ------------------------------------------------------------

  /**
   * LongMemEval-S through the harness's own loader: one segment per question, every turn of its
   * haystack a memory, gold the turns flagged {@code has_answer}, asked at {@code question_date}.
   */
  static Dataset longMemEval(Path file) {
    var total = countQuestions(file);
    var set = LongMemEvalEvalSet.load(file, Integer.MAX_VALUE, null);
    var segments = new ArrayList<Segment>();
    var goldSessions = new LinkedHashSet<String>();
    for (var query : set.queries()) {
      if (query.askedAt().equals(EvalSet.TIMELESS)) {
        throw new IllegalStateException("question " + query.id() + " has no parseable date");
      }
      var turns = new LinkedHashMap<String, Instant>();
      for (var id : query.documents().keySet()) {
        var when = query.documentTimes().get(id);
        if (when == null) {
          throw new IllegalStateException("turn " + id + " of " + query.id() + " has no date");
        }
        turns.put(id, when);
      }
      for (var gold : query.relevant()) {
        goldSessions.add(query.id() + "/" + gold.substring(0, gold.lastIndexOf('#')));
      }
      segments.add(
          new Segment(
              query.id(), turns, query.relevant(), List.of(query.relevant()), query.askedAt()));
    }
    var notes = new LinkedHashMap<String, Object>();
    notes.put("questionsInFile", total);
    notes.put("skippedNoFlaggedTurn", total - segments.size());
    notes.put("goldSessions", goldSessions.size());
    notes.put("askedAt", "question_date");
    return new Dataset("longmemeval-s", file.getFileName().toString(), segments, notes);
  }

  private static int countQuestions(Path file) {
    var mapper = new ObjectMapper();
    try (var parser = new JsonFactory(mapper).createParser(Files.newInputStream(file))) {
      if (parser.nextToken() != JsonToken.START_ARRAY) {
        throw new IllegalStateException("expected a JSON array at the root of " + file);
      }
      var count = 0;
      while (parser.nextToken() == JsonToken.START_OBJECT) {
        parser.skipChildren();
        count++;
      }
      return count;
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
    }
  }

  /**
   * LoCoMo-10: one segment per conversation, every dialogue turn a memory dated by its session,
   * gold the union of the QA items' evidence ids, asked at the last session's date-time. Evidence
   * ids that name no turn are counted, and a QA item left with no resolvable evidence is counted
   * and not scored.
   */
  static Dataset locomo(Path file) {
    JsonNode root;
    try {
      root = new ObjectMapper().readTree(file.toFile());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read LoCoMo at " + file, e);
    }
    var segments = new ArrayList<Segment>();
    var unresolved = new TreeMap<String, Integer>();
    var evidenceTokens = 0;
    var itemsWithoutEvidence = 0;
    var items = 0;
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
      var turns = new LinkedHashMap<String, Instant>();
      Instant last = null;
      for (var session : sessions.values()) {
        var stamp = conversation.path(session + "_date_time").asText();
        var when = LocalDateTime.parse(stamp.strip(), LOCOMO_STAMP).toInstant(ZoneOffset.UTC);
        last = last == null || when.isAfter(last) ? when : last;
        for (var turn : conversation.path(session)) {
          turns.put(turn.path("dia_id").asText(), when);
        }
      }
      var gold = new LinkedHashSet<String>();
      var questions = new ArrayList<Set<String>>();
      for (var qa : sample.path("qa")) {
        items++;
        var evidence = new LinkedHashSet<String>();
        for (var entry : qa.path("evidence")) {
          for (var token : EVIDENCE_SEPARATOR.split(entry.asText().strip())) {
            if (token.isEmpty()) {
              continue;
            }
            evidenceTokens++;
            if (turns.containsKey(token)) {
              evidence.add(token);
            } else {
              unresolved.merge(id + "/" + token, 1, Integer::sum);
            }
          }
        }
        if (evidence.isEmpty()) {
          itemsWithoutEvidence++;
          continue;
        }
        gold.addAll(evidence);
        questions.add(evidence);
      }
      segments.add(new Segment(id, turns, gold, questions, Objects.requireNonNull(last, id)));
    }
    var notes = new LinkedHashMap<String, Object>();
    notes.put("qaItems", items);
    notes.put("qaItemsWithoutResolvableEvidence", itemsWithoutEvidence);
    notes.put("evidenceIds", evidenceTokens);
    notes.put("unresolvedEvidenceIds", unresolved.values().stream().mapToInt(i -> i).sum());
    notes.put("unresolvedEvidence", unresolved.keySet());
    notes.put("askedAt", "last session_N_date_time of the conversation");
    return new Dataset("locomo10", file.getFileName().toString(), segments, notes);
  }

  // --- helpers -------------------------------------------------------------

  private static List<String> profiles() {
    var out = new ArrayList<String>();
    out.add("adhoc");
    out.addAll(ProfileLoader.BUNDLED);
    return List.copyOf(out);
  }

  private static List<MemoryTypeSpec> sorted(TypeRegistry registry) {
    return registry.all().stream()
        .sorted(java.util.Comparator.comparing(MemoryTypeSpec::typeId))
        .toList();
  }

  private static Map<String, Object> describe(TypeRegistry registry) {
    var out = new LinkedHashMap<String, Object>();
    for (var spec : sorted(registry)) {
      out.put(spec.typeId(), "ttl=" + spec.ttl() + " forgetting=" + spec.forgetting());
    }
    return out;
  }

  private static Object round(double value) {
    if (Double.isNaN(value)) {
      return null;
    }
    return Math.round(value * 1_000_000d) / 1_000_000d;
  }

  /**
   * The decision cells (horizon 0) of the first profile computed, one line per dataset and type.
   */
  @SuppressWarnings("unchecked")
  static String summary(Map<String, Object> result) {
    var lines = new StringBuilder();
    var profiles = (Map<String, Map<String, Object>>) result.get("profiles");
    for (var profile : profiles.entrySet()) {
      var cells =
          (Map<String, Map<String, Map<String, Map<String, Object>>>>)
              profile.getValue().get("cells");
      for (var dataset : cells.entrySet()) {
        for (var type : dataset.getValue().entrySet()) {
          var cell = type.getValue().get("0");
          lines.append(
              String.format(
                  Locale.ROOT,
                  "%-10s %-14s %-12s survival@0 %s (%s/%s)%n",
                  profile.getKey(),
                  dataset.getKey(),
                  type.getKey(),
                  cell.get("survival"),
                  cell.get("surviving"),
                  cell.get("gold")));
        }
      }
    }
    return lines.toString();
  }
}
