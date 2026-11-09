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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.bench.dataset.EvalSet;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.inference.ModelRef;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.EncodingType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/**
 * C3 and C5 of the consolidation ledger (#281, #266): do published derivatives of raw turns
 * (LoCoMo's observations and session summaries, LongMemEval's released user facts,
 * MemoryAgentBench's numbered statements) retrieve gold evidence better than the raw turns, at the
 * same reader-token budget?
 *
 * <p>Input is the JSON-lines file {@code memory-bench/harness/derivative_keys.py} writes: one
 * haystack per line, with its raw units ("turns"), families of derivatives that cite the raw units
 * they were written from, and its queries with gold raw-unit ids and answer strings. Nothing here
 * calls a model other than the embedder.
 *
 * <p>An <b>arm</b> turns a haystack into store records. Each record has a key (what is embedded and
 * indexed), the units served to a reader when it is hit, and the gold raw units it is credited
 * with:
 *
 * <ul>
 *   <li>{@code raw}: one record per turn, serving itself;
 *   <li>{@code only:F}: one record per derivative of family F, serving its own text, credited with
 *       the turns it cites (the derivatives replace the raw);
 *   <li>{@code fused:F}: the union of the two, each serving itself (#266 arm c);
 *   <li>{@code expand:F}: the turns, plus one record per derivative whose key is the derivative and
 *       whose served units are the turns it cites, in order (#266 arm d; LongMemEval "separate"
 *       with the source as the value);
 *   <li>{@code merge:F}: one record per turn whose key is the derivatives citing it, then the turn
 *       ({@code " ".join(facts) + " " + turn}, LongMemEval {@code index_expansion_utils.py:48-59}
 *       "merge"), serving the turn.
 * </ul>
 *
 * <p>Every arm is scored on the same deep ranking ({@code k} = the arm's record count) cut at a
 * reader-token budget: served units are taken in rank order, a unit already served is not served
 * again, and filling stops at the first unit that would overflow the budget. Tokens are counted
 * with o200k_base (gpt-4o-mini's encoding), plus one per unit for the line separator. At each
 * budget the sweep records gold turns covered and whether a normalised answer string is contained
 * in the served text. At record cut-offs {@code k} = 5 and 10 it records the gold covered, the
 * tokens those records serve, and the reciprocal rank of the first record credited with gold.
 *
 * <p>Configuration ({@code -D}):
 *
 * <ul>
 *   <li>{@code memory.bench.c3c5.input} — the haystack file
 *   <li>{@code memory.bench.c3c5.arms} — comma list, e.g. {@code raw,only:observation}
 *   <li>{@code memory.bench.c3c5.channels} — {@code hybrid,lexical-only} (names from {@link
 *       Ablations})
 *   <li>{@code memory.bench.c3c5.budgets} — {@code 1000,4000,13600}
 *   <li>{@code memory.bench.c3c5.out} — directory for one TSV per arm and channel
 *   <li>{@code memory.bench.c3c5.reproduceK} — when positive, the {@code raw} arm also writes
 *       {@code reproduce-<channel>.tsv} in {@link DatasetSweep}'s per-query format at that k, so a
 *       baseline can be compared row for row with an earlier record
 *   <li>{@code memory.bench.model}, {@code memory.bench.embedWorkers}, {@code
 *       memory.bench.embeddingCache} — as {@link DatasetSweep}
 * </ul>
 */
public final class DerivativeKeySweep {

  private static final MemoryScope SCOPE = MemoryScope.of("bench", "c3c5");
  private static final Pattern NOT_ALNUM_SPACE = Pattern.compile("[!-/:-@\\[-`{-~]");
  private static final Pattern ARTICLES = Pattern.compile("\\b(a|an|the|and)\\b");
  private static final Pattern SPACES = Pattern.compile("\\s+");
  private static final int[] RECORD_CUTOFFS = {5, 10};

  private static final String DEFAULT_MODEL = "gemma-300m";

  private DerivativeKeySweep() {}

  /**
   * The local embedder {@code memory.bench.model} names (#255); unset, {@code gemma-300m}.
   *
   * @param configured the property's value, or {@code null} when unset
   */
  static ModelRef model(String configured) {
    return BenchModels.localOnly(
        BenchModels.resolve(
            "memory.bench.model", configured, DEFAULT_MODEL, DatasetSweep.shortNames()));
  }

  /** A raw unit: a dialogue turn, or a chunk where the dataset has no turns. */
  record Unit(String id, String text, Instant time) {}

  /** A published derivative, with the raw units it was written from. */
  record Derivative(String id, String text, List<String> sources, Instant time) {}

  /** A question asked of a haystack. */
  record Query(
      String id,
      String text,
      String category,
      List<String> gold,
      List<String> answers,
      Instant askedAt) {}

  /** One conversation (or one question's history) with its derivatives and queries. */
  record Haystack(
      String id,
      List<Unit> turns,
      Map<String, List<Derivative>> derivatives,
      List<Query> queries) {}

  /** What a hit puts in front of the reader, and the gold raw units it is credited with. */
  record Served(String id, String text, Set<String> covers) {}

  /** One store record under an arm. */
  record Entry(String id, String key, List<Served> served, Instant time) {}

  /** What a budget let through. */
  record Fill(List<Served> served, int tokens, boolean exhausted) {

    Set<String> covered() {
      var covered = new LinkedHashSet<String>();
      served.forEach(unit -> covered.addAll(unit.covers()));
      return covered;
    }

    String text() {
      return String.join("\n", served.stream().map(Served::text).toList());
    }
  }

  /** The records an arm builds from a haystack, in a fixed order. */
  static List<Entry> entries(String arm, Haystack haystack) {
    var separator = arm.indexOf(':');
    var kind = separator < 0 ? arm : arm.substring(0, separator);
    var family = separator < 0 ? null : arm.substring(separator + 1);
    var turns = new LinkedHashMap<String, Unit>();
    haystack.turns().forEach(turn -> turns.put(turn.id(), turn));
    List<Derivative> derivatives = List.of();
    if (family != null) {
      derivatives = haystack.derivatives().get(family);
      if (derivatives == null) {
        throw new IllegalArgumentException(
            "haystack " + haystack.id() + " has no derivative family '" + family + "'");
      }
    }
    var out = new ArrayList<Entry>();
    switch (kind) {
      case "raw" -> {
        requireNoFamily(arm, family);
        haystack.turns().forEach(turn -> out.add(rawEntry(turn)));
      }
      case "only" -> derivatives.forEach(d -> out.add(derivativeEntry(d)));
      case "fused" -> {
        haystack.turns().forEach(turn -> out.add(rawEntry(turn)));
        derivatives.forEach(d -> out.add(derivativeEntry(d)));
      }
      case "expand" -> {
        haystack.turns().forEach(turn -> out.add(rawEntry(turn)));
        for (var d : derivatives) {
          var served = new ArrayList<Served>();
          for (var source : d.sources()) {
            var turn = turns.get(source);
            if (turn == null) {
              throw new IllegalArgumentException(d.id() + " cites unknown unit " + source);
            }
            served.add(new Served(turn.id(), turn.text(), Set.of(turn.id())));
          }
          out.add(new Entry(d.id(), d.text(), List.copyOf(served), d.time()));
        }
      }
      case "merge" -> {
        var citing = new HashMap<String, List<String>>();
        for (var d : derivatives) {
          for (var source : d.sources()) {
            citing.computeIfAbsent(source, s -> new ArrayList<>()).add(d.text());
          }
        }
        for (var turn : haystack.turns()) {
          var facts = citing.getOrDefault(turn.id(), List.of());
          var key = facts.isEmpty() ? turn.text() : String.join(" ", facts) + " " + turn.text();
          out.add(
              new Entry(
                  turn.id(),
                  key,
                  List.of(new Served(turn.id(), turn.text(), Set.of(turn.id()))),
                  turn.time()));
        }
      }
      default -> throw new IllegalArgumentException("unknown arm '" + arm + "'");
    }
    var ids = new java.util.HashSet<String>();
    for (var entry : out) {
      if (!ids.add(entry.id())) {
        throw new IllegalArgumentException(
            "arm " + arm + " on " + haystack.id() + " repeats record id " + entry.id());
      }
    }
    return List.copyOf(out);
  }

  private static void requireNoFamily(String arm, String family) {
    if (family != null) {
      throw new IllegalArgumentException("arm '" + arm + "' takes no derivative family");
    }
  }

  private static Entry rawEntry(Unit turn) {
    return new Entry(
        turn.id(),
        turn.text(),
        List.of(new Served(turn.id(), turn.text(), Set.of(turn.id()))),
        turn.time());
  }

  private static Entry derivativeEntry(Derivative d) {
    return new Entry(
        d.id(), d.text(), List.of(new Served(d.id(), d.text(), Set.copyOf(d.sources()))), d.time());
  }

  /**
   * Served units in rank order until the next one would overflow {@code budget}. A unit already
   * served (an expansion reaching a turn that was hit directly) costs nothing and is skipped.
   * {@code exhausted} says the ranking ran out before the budget did.
   */
  static Fill fill(List<Entry> ranked, int budget, ToIntFunction<String> tokens) {
    var served = new ArrayList<Served>();
    var seen = new java.util.HashSet<String>();
    var used = 0;
    for (var entry : ranked) {
      for (var unit : entry.served()) {
        if (!seen.add(unit.id())) {
          continue;
        }
        var cost = tokens.applyAsInt(unit.text()) + 1;
        if (used + cost > budget) {
          return new Fill(List.copyOf(served), used, false);
        }
        used += cost;
        served.add(unit);
      }
    }
    return new Fill(List.copyOf(served), used, true);
  }

  /** The first {@code k} records' served units, deduplicated, with no budget. */
  static Fill top(List<Entry> ranked, int k, ToIntFunction<String> tokens) {
    var served = new ArrayList<Served>();
    var seen = new java.util.HashSet<String>();
    var used = 0;
    for (var entry : ranked.subList(0, Math.min(k, ranked.size()))) {
      for (var unit : entry.served()) {
        if (seen.add(unit.id())) {
          used += tokens.applyAsInt(unit.text()) + 1;
          served.add(unit);
        }
      }
    }
    return new Fill(List.copyOf(served), used, ranked.size() < k);
  }

  /** Reciprocal rank of the first record credited with any gold unit within the first k. */
  static double reciprocalRank(List<Entry> ranked, Set<String> gold, int k) {
    for (var i = 0; i < Math.min(k, ranked.size()); i++) {
      for (var unit : ranked.get(i).served()) {
        if (unit.covers().stream().anyMatch(gold::contains)) {
          return 1.0 / (i + 1);
        }
      }
    }
    return 0.0;
  }

  /** LoCoMo's {@code normalize_answer} ({@code evaluation.py}, as {@code locomo_scoring.py}). */
  static String normalize(String text) {
    var s = text.replace(",", "").toLowerCase(Locale.ROOT);
    s = NOT_ALNUM_SPACE.matcher(s).replaceAll("");
    s = ARTICLES.matcher(s).replaceAll(" ");
    return SPACES.matcher(s).replaceAll(" ").strip();
  }

  /**
   * Whether any answer, normalised, occurs in the normalised text on word boundaries. Answers that
   * normalise to nothing are never contained.
   */
  static boolean contains(String normalizedText, List<String> answers) {
    var padded = " " + normalizedText + " ";
    for (var answer : answers) {
      var a = normalize(answer);
      if (!a.isEmpty() && padded.contains(" " + a + " ")) {
        return true;
      }
    }
    return false;
  }

  public static void main(String[] args) throws IOException {
    var input = Path.of(require("memory.bench.c3c5.input"));
    var arms = List.of(require("memory.bench.c3c5.arms").split(","));
    var channelNames =
        List.of(System.getProperty("memory.bench.c3c5.channels", "hybrid").split(","));
    var budgets =
        Arrays.stream(System.getProperty("memory.bench.c3c5.budgets", "1000,4000,13600").split(","))
            .mapToInt(Integer::parseInt)
            .toArray();
    var out = Path.of(require("memory.bench.c3c5.out"));
    var reproduceK = Integer.getInteger("memory.bench.c3c5.reproduceK", 0);
    var modelKey = System.getProperty("memory.bench.model", DEFAULT_MODEL);
    var modelCoordinate = model(System.getProperty("memory.bench.model")).id();
    var workers = Integer.getInteger("memory.bench.embedWorkers", 2);

    var channels = new LinkedHashMap<String, RetrievalSettings>();
    for (var name : channelNames) {
      var settings =
          Ablations.select(new String[] {"retrievers"}).get("retrievers").stream()
              .filter(c -> c.name().equals(name))
              .findFirst()
              .orElseThrow(() -> new IllegalArgumentException("unknown channel " + name))
              .settings();
      channels.put(name, settings);
    }

    var haystacks = read(input);
    System.out.printf("Input %s sha256 %s%n", input.getFileName(), sha256(input));
    System.out.printf(
        "%d haystacks, %d queries, %d turns; arms %s; channels %s; budgets %s%n",
        haystacks.size(),
        haystacks.stream().mapToInt(h -> h.queries().size()).sum(),
        haystacks.stream().mapToInt(h -> h.turns().size()).sum(),
        arms,
        channels.keySet(),
        Arrays.toString(budgets));
    for (var arm : arms) {
      var records = haystacks.stream().mapToInt(h -> entries(arm, h).size()).sum();
      System.out.printf("  arm %-22s %8d records%n", arm, records);
    }
    channels.forEach((name, s) -> System.out.printf("  channel %s: %s%n", name, s.describe()));

    var encoding = Encodings.newDefaultEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
    var tokenCache = new HashMap<String, Integer>();
    ToIntFunction<String> tokens =
        text -> tokenCache.computeIfAbsent(text, encoding::countTokensOrdinary);

    try (var embedder = ParallelEmbedder.open(modelCoordinate, workers)) {
      System.out.printf(
          "Embedder: %s (%s), %d-d%n", modelKey, modelCoordinate, embedder.dimension());
      var texts = new ArrayList<String>();
      for (var haystack : haystacks) {
        haystack.queries().forEach(q -> texts.add(q.text()));
        for (var arm : arms) {
          entries(arm, haystack).forEach(e -> texts.add(e.key()));
        }
      }
      var cache = EmbeddingCache.open(modelCoordinate, embedder.dimension());
      var distinct = new java.util.HashSet<>(texts).size();
      var held = cache.cachedCount(texts);
      System.out.printf(
          "Embedding cache %s: %d of %d distinct texts cached, %d to embed%n",
          cache.file(), held, distinct, distinct - held);
      var started = Instant.now();
      var vectors = cache.embedAll(texts, embedder);
      var byText = new HashMap<String, float[]>();
      for (var i = 0; i < texts.size(); i++) {
        byText.put(texts.get(i), vectors.get(i));
      }
      System.out.printf(
          "Embedded in %ds; %d texts shortened to fit the model's window%n",
          java.time.Duration.between(started, Instant.now()).toSeconds(),
          embedder.truncatedCount());

      Files.createDirectories(out);
      if (reproduceK > 0) {
        // Every unit of the first two haystacks with the count used here, so the gate can compare
        // this tokenizer with tiktoken's o200k_base on the same texts.
        var check = new ArrayList<String>();
        check.add("haystack\tunit\ttokens");
        for (var haystack : haystacks.subList(0, Math.min(2, haystacks.size()))) {
          for (var turn : haystack.turns()) {
            check.add(haystack.id() + "\t" + turn.id() + "\t" + tokens.applyAsInt(turn.text()));
          }
          for (var family : haystack.derivatives().values()) {
            for (var d : family) {
              check.add(haystack.id() + "\t" + d.id() + "\t" + tokens.applyAsInt(d.text()));
            }
          }
        }
        Files.write(out.resolve("token-check.tsv"), check);
      }
      for (var arm : arms) {
        for (var channel : channels.entrySet()) {
          var rows = new ArrayList<String>();
          rows.add(header(budgets));
          var reproduce = new ArrayList<String>();
          reproduce.add(
              "group\tconfiguration\tquery\trelevant\tfound\trecall\treciprocalRank\trerankCalls\treturned");
          var sums = new double[budgets.length * 2];
          var scored = 0;
          for (var haystack : haystacks) {
            var entries = entries(arm, haystack);
            var byId = new HashMap<String, Entry>();
            entries.forEach(e -> byId.put(e.id(), e));
            try (var store =
                new MemoryStore(
                    new InMemoryDocumentStore(),
                    new BruteForceVectorIndex(embedder.dimension()),
                    new Bm25TextIndex(),
                    channel.getValue(),
                    null,
                    3)) {
              for (var e : entries) {
                store.remember(
                    MemoryRecord.create(
                        e.id(),
                        SCOPE,
                        MemoryType.SEMANTIC,
                        e.key(),
                        Map.of(),
                        e.time() == null ? EvalSet.TIMELESS.minusSeconds(86400) : e.time()),
                    byText.get(e.key()));
              }
              for (var query : haystack.queries()) {
                var asked = query.askedAt() == null ? EvalSet.TIMELESS : query.askedAt();
                var vector = byText.get(query.text());
                var ranked =
                    store
                        .recall(
                            SCOPE,
                            query.text(),
                            vector,
                            entries.size(),
                            MemoryFilter.any(),
                            asked,
                            false)
                        .stream()
                        .map(r -> byId.get(r.id()))
                        .toList();
                var gold = Set.copyOf(query.gold());
                var row = new StringBuilder();
                row.append(haystack.id())
                    .append('\t')
                    .append(query.id())
                    .append('\t')
                    .append(query.category())
                    .append('\t')
                    .append(gold.size());
                for (var b = 0; b < budgets.length; b++) {
                  var fill = fill(ranked, budgets[b], tokens);
                  var covered = fill.covered().stream().filter(gold::contains).count();
                  var contained = contains(normalize(fill.text()), query.answers());
                  row.append('\t')
                      .append(fill.tokens())
                      .append('\t')
                      .append(fill.served().size())
                      .append('\t')
                      .append(covered)
                      .append('\t')
                      .append(contained ? 1 : 0)
                      .append('\t')
                      .append(fill.exhausted() ? 1 : 0);
                  sums[2 * b] += gold.isEmpty() ? 0 : (double) covered / gold.size();
                  sums[2 * b + 1] += contained ? 1 : 0;
                }
                for (var k : RECORD_CUTOFFS) {
                  var top = top(ranked, k, tokens);
                  var covered = top.covered().stream().filter(gold::contains).count();
                  row.append('\t')
                      .append(covered)
                      .append('\t')
                      .append(top.tokens())
                      .append('\t')
                      .append(contains(normalize(top.text()), query.answers()) ? 1 : 0);
                }
                row.append('\t')
                    .append(reciprocalRank(ranked, gold, 10))
                    .append('\t')
                    .append(ranked.size());
                rows.add(row.toString());
                scored++;
                if (reproduceK > 0 && "raw".equals(arm)) {
                  var returned =
                      store
                          .recall(
                              SCOPE,
                              query.text(),
                              vector,
                              reproduceK,
                              MemoryFilter.any(),
                              asked,
                              false)
                          .stream()
                          .map(MemoryRecord::id)
                          .toList();
                  var found = returned.stream().filter(gold::contains).count();
                  var rr = 0.0;
                  for (var i = 0; i < returned.size(); i++) {
                    if (gold.contains(returned.get(i))) {
                      rr = 1.0 / (i + 1);
                      break;
                    }
                  }
                  reproduce.add(
                      String.join(
                          "\t",
                          "retrievers",
                          channel.getKey(),
                          query.id(),
                          Integer.toString(gold.size()),
                          Long.toString(found),
                          Double.toString(gold.isEmpty() ? 0 : (double) found / gold.size()),
                          Double.toString(rr),
                          "0",
                          String.join(",", returned)));
                }
              }
            }
          }
          var file = out.resolve(arm.replace(':', '-') + "__" + channel.getKey() + ".tsv");
          Files.write(file, rows);
          if (reproduce.size() > 1) {
            Files.write(out.resolve("reproduce-" + channel.getKey() + ".tsv"), reproduce);
          }
          var line = new StringBuilder();
          for (var b = 0; b < budgets.length; b++) {
            line.append(
                String.format(
                    Locale.ROOT,
                    "  @%d coverage %.4f contained %.4f",
                    budgets[b],
                    sums[2 * b] / scored,
                    sums[2 * b + 1] / scored));
          }
          System.out.printf(
              "%-22s %-13s %d queries%s -> %s%n",
              arm, channel.getKey(), scored, line, out.relativize(file));
        }
      }
    }
    System.out.println("Done.");
  }

  private static String header(int[] budgets) {
    var columns = new ArrayList<>(List.of("haystack", "query", "category", "gold"));
    for (var b : budgets) {
      for (var c : List.of("tokens", "units", "covered", "contained", "exhausted")) {
        columns.add(c + "@" + b);
      }
    }
    for (var k : RECORD_CUTOFFS) {
      columns.addAll(List.of("covered@k" + k, "tokens@k" + k, "contained@k" + k));
    }
    columns.addAll(List.of("rr@k10", "ranked"));
    return String.join("\t", columns);
  }

  private static String require(String property) {
    var value = System.getProperty(property);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("set -D" + property);
    }
    return value;
  }

  static List<Haystack> read(Path file) throws IOException {
    var mapper = new ObjectMapper();
    var haystacks = new ArrayList<Haystack>();
    for (var line : Files.readAllLines(file)) {
      if (line.isBlank()) {
        continue;
      }
      var node = mapper.readTree(line);
      var turns = new ArrayList<Unit>();
      node.path("turns")
          .forEach(
              t -> turns.add(new Unit(t.path("id").asText(), t.path("text").asText(), time(t))));
      var derivatives = new LinkedHashMap<String, List<Derivative>>();
      node.path("derivatives")
          .properties()
          .forEach(
              family -> {
                var list = new ArrayList<Derivative>();
                family
                    .getValue()
                    .forEach(
                        d ->
                            list.add(
                                new Derivative(
                                    d.path("id").asText(),
                                    d.path("text").asText(),
                                    strings(d.path("sources")),
                                    time(d))));
                derivatives.put(family.getKey(), List.copyOf(list));
              });
      var queries = new ArrayList<Query>();
      node.path("queries")
          .forEach(
              q ->
                  queries.add(
                      new Query(
                          q.path("id").asText(),
                          q.path("text").asText(),
                          q.path("category").asText(),
                          strings(q.path("gold")),
                          strings(q.path("answers")),
                          q.path("askedAt").isTextual()
                              ? Instant.parse(q.path("askedAt").asText())
                              : null)));
      haystacks.add(
          new Haystack(
              node.path("id").asText(),
              List.copyOf(turns),
              Map.copyOf(derivatives),
              List.copyOf(queries)));
    }
    return List.copyOf(haystacks);
  }

  private static Instant time(JsonNode node) {
    return node.path("time").isTextual() ? Instant.parse(node.path("time").asText()) : null;
  }

  private static List<String> strings(JsonNode array) {
    var out = new ArrayList<String>();
    array.forEach(v -> out.add(v.asText()));
    return List.copyOf(out);
  }

  private static String sha256(Path file) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      digest.update(Files.readAllBytes(file));
      return HexFormat.of().formatHex(digest.digest());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
