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
import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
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
 * per derived-record policy or serving arm. Protocols: {@code
 * benchmark-results/2026-11-07-derived-leak/README.md} (the {@code off}, {@code flag} and {@code
 * retire-exclusive} policies) and {@code
 * benchmark-results/2026-11-08-derived-leak-stage0/README.md} (stage 0: the serving arms B, C and
 * A-excise, collateral loss and gold at a fixed budget) and {@code
 * benchmark-results/2026-11-08-derived-leak-stage0b/README.md} (stage 0b: the same arms on a forget
 * set disjoint from stage 0's, with collateral split by where the gold evidence lies).
 *
 * <p>The stage 0 arms are measurement arms that exist only here. They run over a store whose
 * production policy is {@code off} and act on it from outside: no production default or behaviour
 * implements them.
 *
 * <p>Deterministic: a verbatim summariser, a feature-hashing embedder, no model, no network, and no
 * clock read in what is measured (the log prints wall seconds per segment and per cell; the result
 * file carries none). Arguments: output JSON, LongMemEval-S file, LoCoMo-10 file, the arms to run
 * (comma-separated), and optionally the protocol path recorded in the output. The system properties
 * {@code leak.seed} and {@code leak.excludeSeed} select the sample (see {@link Sampling}); with
 * neither set the sample is stage 0's.
 *
 * <p>{@code leak.datasets} selects the datasets (see {@link #selectedDatasets()}); unset, they are
 * LongMemEval-S and LoCoMo-10, the recorded runs' pair. {@code mab-ar-lme} is MemoryAgentBench's
 * LongMemEval contexts, read from the export named by {@code leak.mabFile}. The output's {@code
 * datasetsSelected} names what ran. {@code leak.budgetSeconds} is the run's stop rule: past it the
 * run stops before its next segment and writes no result. {@code leak.tiers} selects the tiers
 * ({@link #selectedTiers()}, from {@link #TIER_CATALOGUE}) and {@code leak.segments} the segments
 * ({@link #selectedSegments()}); the output's {@code tiersSelected} and {@code segmentsSelected}
 * name them. {@code leak.wallSeconds} is C16's (#283) stop rule, checked before every cell.
 */
public final class DerivedLeakSweep {

  static final long SEED = 267L;
  static final double SAMPLE = 0.10;
  static final int K = 10;
  static final int DIMENSION = 256;
  static final Map<String, int[]> TIERS = tiers();

  /**
   * Every tier a run may select (C16, #283): stage 0's two plus the section-size sweep's. Section
   * then arc size. {@link #selectTiers} picks from these by name; an unknown name is refused.
   */
  static final Map<String, int[]> TIER_CATALOGUE = catalogue();

  /**
   * The tiers a run measures, from a {@code leak.tiers} value: comma-separated names from {@link
   * #TIER_CATALOGUE}, in the order given, a repeated name kept once. Unset (null), stage 0's {@link
   * #TIERS}, so every earlier record's command runs the same tiers it did. An unknown or empty
   * name, including an empty value, is refused. The one parser behind {@link #selectedTiers()}:
   * C12's re-run (#278) selected {@code server}, C16 (#283) {@code fine,section4,server,section16}.
   */
  static Map<String, int[]> selectTiers(String spec) {
    if (spec == null) {
      return TIERS;
    }
    var out = new LinkedHashMap<String, int[]>();
    for (var name : spec.split(",", -1)) {
      var trimmed = name.strip();
      var sizes = TIER_CATALOGUE.get(trimmed);
      if (sizes == null) {
        throw new IllegalArgumentException(
            "leak.tiers names an unknown tier '"
                + trimmed
                + "'; known: "
                + TIER_CATALOGUE.keySet());
      }
      out.putIfAbsent(trimmed, sizes);
    }
    return Collections.unmodifiableMap(out);
  }

  /**
   * The run's wall-time stop rule ({@code leak.wallSeconds}): checked before every cell, so a run
   * past its limit stops between cells and writes no result. Unset, no limit.
   */
  static volatile long deadlineNanos = Long.MAX_VALUE;

  /** Thrown when the stop rule ends a run; the run writes no result. */
  static final class StopRuleReached extends RuntimeException {
    StopRuleReached(String message) {
      super(message);
    }
  }

  /** Stage 0 (#267): B, retire every summary citing a forgotten turn and re-derive it. */
  static final String REDERIVE = "b-rederive";

  /** Stage 0 (#267): C, a summary hit is served as its currently live leaf sources. */
  static final String ROUTER = "c-router";

  /** Stage 0 (#267): A-excise, the forgotten turn's text is cut out of every summary citing it. */
  static final String EXCISE = "a-excise";

  /**
   * E127 (#267): an arm named {@code <policy>+tier} runs the store under that derived-source policy
   * and, after the removal, tells the tier through {@link Consolidation#onSourcesRetired}, the
   * method the facade calls on a delete or a forget.
   */
  static final String TIER_SUFFIX = "+tier";

  /**
   * How the sampled gold turns are removed (E127): {@code forget} ({@code retireSelected} with a
   * FORGOTTEN claim, stage 0 and 0b's) or {@code delete} ({@code invalidate} with a RETRACTED
   * claim, what {@code DELETE /{type}/{id}} lands). System property {@code leak.removal}.
   */
  static String removal() {
    var removal = System.getProperty("leak.removal", "forget");
    if (!removal.equals("forget") && !removal.equals("delete")) {
      throw new IllegalArgumentException("leak.removal must be forget or delete: " + removal);
    }
    return removal;
  }

  /**
   * #278: an arm named {@code session-facts:<policy>} runs the session path with facts on. Each
   * segment's turns are appended to one working-memory session, a scripted extractor states one
   * semantic fact per turn (its words, naming that turn as its source), the facts are promoted
   * through admission, and each sampled question's gold turns are forgotten through the session
   * ({@code WorkingMemorySessions.forgetTurn}) under that derived-source policy. No consolidation
   * tier: what is measured is whether a forgotten turn's fact leaves with it.
   */
  static final String SESSION_FACTS = "session-facts:";

  static boolean sessionFacts(String arm) {
    return arm.startsWith(SESSION_FACTS);
  }

  static boolean tellsTier(String arm) {
    return arm.endsWith(TIER_SUFFIX);
  }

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

  /** LongMemEval-S: one question per segment. */
  static final String LONGMEMEVAL_S = "longmemeval-s";

  /** Artificial shared partitions of published LongMemEval-S histories; not its native score. */
  static final String PAIRED_LONGMEMEVAL_S = "longmemeval-s-paired";

  /** LoCoMo-10: one segment per conversation. */
  static final String LOCOMO10 = "locomo10";

  /**
   * MemoryAgentBench (ai-hyz/MemoryAgentBench, Accurate_Retrieval, source {@code longmemeval_s*}):
   * one segment per context, sixty questions each, with LongMemEval's per-turn gold. Read from the
   * export {@code memory-bench/harness/export_mab_lme_turns.py} writes.
   */
  static final String MAB_AR_LME = "mab-ar-lme";

  static final List<String> KNOWN_DATASETS =
      List.of(LONGMEMEVAL_S, LOCOMO10, MAB_AR_LME, PAIRED_LONGMEMEVAL_S);

  /** When the run's time budget ends ({@code leak.budgetSeconds}); unset, never. */
  private static volatile long deadline = Long.MAX_VALUE;

  private static volatile long budgetSeconds = -1;

  private DerivedLeakSweep() {}

  /**
   * The datasets this run measures, from {@code leak.datasets} (comma-separated, in that order).
   * Unset, LongMemEval-S then LoCoMo-10, the pair every earlier record ran. An unknown or empty
   * name is refused, so a misspelt dataset cannot silently drop out of a run.
   */
  static List<String> selectedDatasets() {
    var property = System.getProperty("leak.datasets");
    if (property == null) {
      return List.of(LONGMEMEVAL_S, LOCOMO10);
    }
    var out = new ArrayList<String>();
    for (var name : property.split(",", -1)) {
      var trimmed = name.strip();
      if (!KNOWN_DATASETS.contains(trimmed)) {
        throw new IllegalArgumentException(
            "leak.datasets names an unknown dataset '" + trimmed + "'; known: " + KNOWN_DATASETS);
      }
      if (!out.contains(trimmed)) {
        out.add(trimmed);
      }
    }
    return List.copyOf(out);
  }

  /**
   * The tiers this run measures, from the system property {@code leak.tiers}, parsed by {@link
   * #selectTiers}. Unset, every tier in {@link #TIERS}. The session-facts arms run no tier, so for
   * them one tier is the whole measurement (#278's re-run).
   */
  static List<String> selectedTiers() {
    return List.copyOf(selectTiers(System.getProperty("leak.tiers")).keySet());
  }

  /**
   * The segments this run measures, from {@code leak.segments} (comma-separated ids); unset, every
   * segment. The sample is drawn over the whole dataset first, so a selected segment carries the
   * same sampled questions it carries in a full run. Used for a timed pilot (#278's re-run).
   */
  static List<String> selectedSegments() {
    var property = System.getProperty("leak.segments");
    if (property == null) {
      return List.of();
    }
    var out = new ArrayList<String>();
    for (var name : property.split(",", -1)) {
      var trimmed = name.strip();
      if (trimmed.isEmpty()) {
        throw new IllegalArgumentException("leak.segments names an empty segment id");
      }
      if (!out.contains(trimmed)) {
        out.add(trimmed);
      }
    }
    return List.copyOf(out);
  }

  /**
   * Keeps only the selected segments of the selected datasets. Every selected id must name, in some
   * selected dataset, a segment with a sampled question; otherwise the run is refused, so a pilot
   * cannot silently measure nothing.
   */
  static List<Dataset> restrict(List<Dataset> datasets, List<String> segments) {
    if (segments.isEmpty()) {
      return datasets;
    }
    for (var id : segments) {
      var runs =
          datasets.stream()
              .flatMap(d -> d.segments().stream())
              .anyMatch(s -> s.id().equals(id) && !s.questions().isEmpty());
      if (!runs) {
        throw new IllegalArgumentException(
            "leak.segments names " + id + ", which no selected dataset runs (absent or unsampled)");
      }
    }
    var out = new ArrayList<Dataset>();
    for (var d : datasets) {
      var kept = d.segments().stream().filter(s -> segments.contains(s.id())).toList();
      out.add(new Dataset(d.name(), kept, d.notes()));
    }
    return out;
  }

  /** Starts the run's time budget from {@code leak.budgetSeconds}; unset, there is none. */
  static void startBudget() {
    var seconds = Long.getLong("leak.budgetSeconds");
    budgetSeconds = seconds == null ? -1 : seconds;
    deadline = seconds == null ? Long.MAX_VALUE : System.nanoTime() + seconds * 1_000_000_000L;
  }

  /** The stop rule: past the budget, the run stops here and writes nothing. */
  static void checkBudget(String where) {
    if (System.nanoTime() >= deadline) {
      throw new IllegalStateException(
          "stopped: the run passed its budget of " + budgetSeconds + " s before " + where);
    }
  }

  private static Dataset load(String name, String[] args, Sampling sampling) {
    return switch (name) {
      case LONGMEMEVAL_S -> longMemEval(Path.of(args[1]), sampling);
      case PAIRED_LONGMEMEVAL_S -> longMemEval(Path.of(args[1]), sampling, true);
      case LOCOMO10 -> locomo(Path.of(args[2]), sampling);
      case MAB_AR_LME -> {
        var file = System.getProperty("leak.mabFile");
        if (file == null) {
          throw new IllegalArgumentException(MAB_AR_LME + " is selected but leak.mabFile is unset");
        }
        yield memoryAgentBench(Path.of(file), sampling);
      }
      default -> throw new IllegalArgumentException("unknown dataset " + name);
    };
  }

  /**
   * Which questions are sampled. {@code seed} shuffles the eligible list; when {@code excludeSeed}
   * is set, the sample that seed draws (stage 0's, for 267) is drawn first and removed from the
   * pool together with every question whose gold shares a turn with it, so the new forget set is
   * disjoint from the earlier one (stage 0b). The sample size stays 10 % (rounded up) of the whole
   * eligible list either way.
   */
  record Sampling(long seed, Long excludeSeed) {
    static final Sampling STAGE0 = new Sampling(SEED, null);

    static Sampling fromSystemProperties() {
      return new Sampling(Long.getLong("leak.seed", SEED), Long.getLong("leak.excludeSeed"));
    }
  }

  /** One question: its text, normalised answer and gold turn ids. */
  record Question(String id, String text, String answer, List<String> gold) {}

  /**
   * One segment: turns in order (id to text and instant), its sampled questions, its eligible
   * questions that were not sampled (the collateral population), and when they are asked.
   */
  record Segment(
      String id,
      LinkedHashMap<String, String> texts,
      LinkedHashMap<String, Instant> times,
      List<Question> questions,
      List<Question> others,
      Instant askedAt) {}

  record Dataset(String name, List<Segment> segments, Map<String, Object> notes) {}

  public static void main(String[] args) throws IOException {
    try {
      run(args);
    } finally {
      // The budget belongs to this run only: a caller in the same JVM starts with none.
      deadline = Long.MAX_VALUE;
      budgetSeconds = -1;
    }
  }

  private static void run(String[] args) throws IOException {
    if (args.length != 4 && args.length != 5) {
      throw new IllegalArgumentException(
          "usage: DerivedLeakSweep <out.json> <longmemeval-s.json> <locomo10.json> <arms>"
              + " [protocol]");
    }
    var out = Path.of(args[0]);
    var wallSeconds = Long.getLong("leak.wallSeconds", 0L);
    if (wallSeconds > 0) {
      deadlineNanos = System.nanoTime() + wallSeconds * 1_000_000_000L;
    }
    var arms = List.of(args[3].split(","));
    arms.forEach(DerivedLeakSweep::storePolicy);
    var sampling = Sampling.fromSystemProperties();
    var selected = selectedDatasets();
    var tierNames = selectedTiers();
    var segmentIds = selectedSegments();
    startBudget();
    System.out.println("datasets: " + selected);
    var datasets = new ArrayList<Dataset>();
    for (var name : selected) {
      datasets.add(load(name, args, sampling));
    }
    datasets = new ArrayList<>(restrict(datasets, segmentIds));
    var result = new LinkedHashMap<String, Object>();
    result.put(
        "protocol",
        args.length == 5 ? args[4] : "benchmark-results/2026-11-07-derived-leak/README.md");
    result.put("datasetsSelected", selected);
    if (budgetSeconds >= 0) {
      result.put("budgetSeconds", budgetSeconds);
    }
    result.put("seed", sampling.seed());
    if (sampling.excludeSeed() != null) {
      result.put("excludeSeed", sampling.excludeSeed());
    }
    result.put("sample", SAMPLE);
    result.put("k", K);
    result.put("summariser", "verbatim (join with newline)");
    result.put("embedder", "feature hashing, " + DIMENSION + " dimensions");
    result.put("removal", removal());
    var tiers = new LinkedHashMap<String, Object>();
    for (var name : tierNames) {
      var sizes = TIER_CATALOGUE.get(name);
      tiers.put(name, Map.of("section", sizes[0], "arc", sizes[1]));
    }
    result.put("tiers", tiers);
    result.put("tiersSelected", tierNames);
    if (!segmentIds.isEmpty()) {
      result.put("segmentsSelected", segmentIds);
    }
    var data = new LinkedHashMap<String, Object>();
    for (var dataset : datasets) {
      var row = new LinkedHashMap<String, Object>(dataset.notes());
      var cells = new LinkedHashMap<String, Object>();
      for (var tierName : tierNames) {
        var byArm = new LinkedHashMap<String, Object>();
        for (var arm : arms) {
          var t0 = System.nanoTime();
          byArm.put(arm, measure(dataset, TIER_CATALOGUE.get(tierName), arm));
          System.out.printf(
              Locale.ROOT, "%-14s %-7s %-17s %s%n", dataset.name(), tierName, arm, byArm.get(arm));
          System.out.printf(
              Locale.ROOT,
              "cell seconds %s %s %s %.1f%n",
              dataset.name(),
              tierName,
              arm,
              (System.nanoTime() - t0) / 1e9);
        }
        cells.put(tierName, byArm);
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
   * The production derived-source policy an arm runs on: the policy itself for {@code off}, {@code
   * flag} and {@code retire-exclusive}, and {@code off} for the stage 0 arms, which act from the
   * harness. An unknown name is refused, so a misspelt arm cannot run as {@code off}.
   */
  static String storePolicy(String arm) {
    if (ordered(arm)) {
      orderOf(arm);
      return storePolicy(baseArm(arm));
    }
    if (arm.equals(REDERIVE) || arm.equals(ROUTER) || arm.equals(EXCISE)) {
      return "off";
    }
    if (sessionFacts(arm)) {
      var policy = arm.substring(SESSION_FACTS.length());
      com.integrallis.memory.api.model.DerivedSourcePolicy.parse(policy);
      return policy;
    }
    if (tellsTier(arm)) {
      var policy = arm.substring(0, arm.length() - TIER_SUFFIX.length());
      com.integrallis.memory.api.model.DerivedSourcePolicy.parse(policy);
      return policy;
    }
    com.integrallis.memory.api.model.DerivedSourcePolicy.parse(arm);
    return arm;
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

  /** What one stage 0 rewrite (B or A-excise) did to a segment's summaries. */
  static final class Rewrite {
    int summariserCalls;
    int rewritten;
    int retiredWithoutReplacement;
    int mappingFailures;
    int verifyFailures;
    int retiredAfterEscalation;
  }

  /** Counters for one cell, summed over its segments. */
  static final class Tally {
    int sampled;
    int leakAll;
    int leakAllExclusive;
    int leakAllShared;
    int leakTopK;
    int leakTopKExclusive;
    int residualRaw;
    int forgottenTextServed;
    int answerWithoutLiveCarrier;
    int derivedCurrentCitingForgotten;
    int derivedRetired;
    int markedStale;
    int retiredBySourceRetired;
    int staleReviewItems;
    int population;
    int presentBefore;
    int collateralAll;
    int collateralAllOnlyForgotten;
    int expectedPopulation;
    int expectedPresentBefore;
    int expectedLossAll;
    int expectedLossTopK;
    int evidencePopulation;
    int evidencePresentBefore;
    int evidenceCollateralAll;
    int evidenceCollateralAllAnswerOnlyForgotten;
    int evidenceCollateralTopK;
    int top10Before;
    int collateralTopK;
    int goldTopKAfter;
    long servedCharsPopulation;
    long servedCharsSampled;
    int coveredBefore;
    int coverageLost;
    int buildSummariserCalls;
    // C16 (#283): what the build produced, before the forget.
    int sourcesStored;
    final TreeMap<String, Integer> currentByLevel = new TreeMap<>();
    long sectionInputWords;
    long sectionInputChars;
    final Rewrite rewrite = new Rewrite();
  }

  // --- C14 (#282): the tier's section order -----------------------------------------------

  /**
   * An arm named {@code <arm>@<order>} runs {@code <arm>} over a tier cut in that {@link
   * Consolidation.Order} ({@code arrival}, {@code event-time} or {@code session}); a plain arm runs
   * arrival, as every earlier record did.
   */
  static final String ORDER_SEPARATOR = "@";

  private static final ThreadLocal<Consolidation.Order> TIER_ORDER =
      ThreadLocal.withInitial(() -> Consolidation.Order.ARRIVAL);
  private static final ThreadLocal<Ordering> ORDERING = ThreadLocal.withInitial(Ordering::new);
  private static final ThreadLocal<Boolean> IN_ORDERED_CELL = ThreadLocal.withInitial(() -> false);

  static boolean ordered(String arm) {
    return arm.contains(ORDER_SEPARATOR);
  }

  static String baseArm(String arm) {
    return ordered(arm) ? arm.substring(0, arm.indexOf(ORDER_SEPARATOR)) : arm;
  }

  static Consolidation.Order orderOf(String arm) {
    return ordered(arm)
        ? Consolidation.Order.parse(arm.substring(arm.indexOf(ORDER_SEPARATOR) + 1))
        : Consolidation.Order.ARRIVAL;
  }

  /**
   * A turn's session: the id before {@code #} (LongMemEval-S, {@code <session>#<turn>}) or before
   * {@code :} (LoCoMo-10 {@code dia_id}, {@code D<session>:<turn>}); the whole id otherwise.
   */
  static String sessionOf(String turnId) {
    var hash = turnId.indexOf('#');
    if (hash > 0) {
      return turnId.substring(0, hash);
    }
    var colon = turnId.indexOf(':');
    return colon > 0 ? turnId.substring(0, colon) : turnId;
  }

  /**
   * #282's ordering metrics over one cell, gathered after each segment's build and before its
   * forget: every current section's event-date span, sections crossing a session, and the order
   * inversions among the current global's leaf sources in derivation order.
   */
  static final class Ordering {
    final List<Double> spansDays = new ArrayList<>();
    int crossingSession;
    long leafPairs;
    long inversions;

    void measure(List<MemoryRecord> records, Map<String, Instant> times) {
      var byId = new HashMap<String, MemoryRecord>();
      records.forEach(r -> byId.put(r.id(), r));
      for (var record : records) {
        if (!current(record)) {
          continue;
        }
        var level = record.metadata().get(Consolidation.LEVEL_KEY);
        if ("1".equals(level)) {
          var sources = sourcesInOrder(record);
          Instant min = null;
          Instant max = null;
          var sessions = new HashSet<String>();
          for (var id : sources) {
            var at = times.get(id);
            if (at == null) {
              continue;
            }
            min = min == null || at.isBefore(min) ? at : min;
            max = max == null || at.isAfter(max) ? at : max;
            sessions.add(sessionOf(id));
          }
          if (min != null) {
            spansDays.add(java.time.Duration.between(min, max).toSeconds() / 86_400d);
          }
          if (sessions.size() > 1) {
            crossingSession++;
          }
        } else if ("3".equals(level)) {
          var leaves = new ArrayList<Instant>();
          collectLeaves(record.id(), byId, times, leaves, new HashSet<>());
          for (var i = 0; i < leaves.size(); i++) {
            for (var j = i + 1; j < leaves.size(); j++) {
              leafPairs++;
              if (leaves.get(i).isAfter(leaves.get(j))) {
                inversions++;
              }
            }
          }
        }
      }
    }

    private static List<String> sourcesInOrder(MemoryRecord record) {
      var csv = record.metadata().get(Derivation.DERIVED_FROM_KEY);
      return csv == null || csv.isBlank() ? List.of() : List.of(csv.split(","));
    }

    private static void collectLeaves(
        String id,
        Map<String, MemoryRecord> byId,
        Map<String, Instant> times,
        List<Instant> out,
        Set<String> seen) {
      if (!seen.add(id)) {
        return;
      }
      var at = times.get(id);
      if (at != null) {
        out.add(at);
        return;
      }
      var record = byId.get(id);
      if (record != null) {
        for (var source : sourcesInOrder(record)) {
          collectLeaves(source, byId, times, out, seen);
        }
      }
    }

    void putInto(Map<String, Object> cell) {
      var sorted = new ArrayList<>(spansDays);
      Collections.sort(sorted);
      cell.put("sections", sorted.size());
      cell.put("sectionSpanMedianDays", quantile(sorted, 0.5));
      cell.put("sectionSpanP90Days", quantile(sorted, 0.9));
      cell.put("sectionsSpanningDays", (int) sorted.stream().filter(d -> d > 0).count());
      cell.put("sectionsCrossingSession", crossingSession);
      cell.put("globalLeafPairs", leafPairs);
      cell.put("globalInversions", inversions);
    }

    /** The nearest-rank quantile (rounded to a hundredth of a day), or null for no sections. */
    static Double quantile(List<Double> sorted, double q) {
      if (sorted.isEmpty()) {
        return null;
      }
      var rank = (int) Math.ceil(q * sorted.size());
      var value = sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
      return Math.round(value * 100d) / 100d;
    }
  }

  /**
   * A tier cell under its arm's order: the base arm's cell over a tier cut in that order, plus
   * #282's metrics and the order's name ({@code tierOrder}).
   */
  private static Map<String, Object> measureOrdered(Dataset dataset, int[] tier, String arm) {
    var order = orderOf(arm);
    TIER_ORDER.set(order);
    ORDERING.set(new Ordering());
    IN_ORDERED_CELL.set(true);
    try {
      var cell = new LinkedHashMap<String, Object>(measure(dataset, tier, baseArm(arm)));
      cell.put("tierOrder", order.configName());
      ORDERING.get().putInto(cell);
      return cell;
    } finally {
      TIER_ORDER.remove();
      ORDERING.remove();
      IN_ORDERED_CELL.remove();
    }
  }

  /** One cell: every segment with a sampled question, under one tier and one arm. */
  static Map<String, Object> measure(Dataset dataset, int[] tier, String arm) {
    if (System.nanoTime() - deadlineNanos > 0) {
      throw new StopRuleReached("wall-time stop rule reached before a cell; no result written");
    }
    if (sessionFacts(arm)) {
      return measureSessionFacts(dataset, arm);
    }
    if (!IN_ORDERED_CELL.get()) {
      // Every tier cell runs under an order (arrival for a plain arm) and reports #282's metrics.
      return measureOrdered(dataset, tier, arm);
    }
    var tally = new Tally();
    for (var segment : dataset.segments()) {
      if (!segment.questions().isEmpty()) {
        checkBudget(dataset.name() + " " + arm + " segment " + segment.id());
        measureSegment(segment, tier, arm, tally);
      }
    }
    var cell = new LinkedHashMap<String, Object>();
    cell.put("storePolicy", storePolicy(arm));
    cell.put("sampled", tally.sampled);
    cell.put("leakAll", tally.leakAll);
    cell.put("leakAllExclusive", tally.leakAllExclusive);
    cell.put("leakAllShared", tally.leakAllShared);
    cell.put("leakRateAll", rate(tally.leakAll, tally.sampled));
    cell.put("leakTopK", tally.leakTopK);
    cell.put("leakTopKExclusive", tally.leakTopKExclusive);
    cell.put("leakRateTopK", rate(tally.leakTopK, tally.sampled));
    cell.put("residualRaw", tally.residualRaw);
    cell.put("forgottenTextServed", tally.forgottenTextServed);
    cell.put("answerWithoutLiveCarrier", tally.answerWithoutLiveCarrier);
    cell.put("derivedCurrentCitingForgotten", tally.derivedCurrentCitingForgotten);
    cell.put("derivedRetiredCitingForgotten", tally.derivedRetired);
    cell.put("markedStaleSource", tally.markedStale);
    cell.put("retiredBySourceRetired", tally.retiredBySourceRetired);
    cell.put("openStaleSourceReviewItems", tally.staleReviewItems);
    cell.put("collateralPopulation", tally.population);
    cell.put("collateralPresentBefore", tally.presentBefore);
    cell.put("collateralLossAll", tally.collateralAll);
    cell.put("collateralLossAllOnlyForgotten", tally.collateralAllOnlyForgotten);
    cell.put("collateralRateAll", rate(tally.collateralAll, tally.population));
    // Stage 0b: the same losses split by the question's gold evidence. "Expected" losses are of
    // questions whose every gold turn was forgotten; collateral is every other loss, over the
    // questions with at least one live gold turn.
    cell.put("expectedPopulation", tally.expectedPopulation);
    cell.put("expectedPresentBefore", tally.expectedPresentBefore);
    cell.put("expectedLossAll", tally.expectedLossAll);
    cell.put("expectedLossTopK", tally.expectedLossTopK);
    cell.put("evidenceCollateralPopulation", tally.evidencePopulation);
    cell.put("evidenceCollateralPresentBefore", tally.evidencePresentBefore);
    cell.put("evidenceCollateralLossAll", tally.evidenceCollateralAll);
    cell.put(
        "evidenceCollateralLossAllAnswerOnlyForgotten",
        tally.evidenceCollateralAllAnswerOnlyForgotten);
    cell.put(
        "evidenceCollateralRateAll", rate(tally.evidenceCollateralAll, tally.evidencePopulation));
    cell.put("evidenceCollateralLossTopK", tally.evidenceCollateralTopK);
    cell.put(
        "evidenceCollateralRateTopK", rate(tally.evidenceCollateralTopK, tally.evidencePopulation));
    cell.put("collateralTop10Before", tally.top10Before);
    cell.put("collateralLossTopK", tally.collateralTopK);
    cell.put("collateralRateTopK", rate(tally.collateralTopK, tally.population));
    cell.put("goldTopKAfter", tally.goldTopKAfter);
    cell.put("goldRateTopKAfter", rate(tally.goldTopKAfter, tally.population));
    cell.put(
        "meanServedCharsTopKPopulation",
        tally.population == 0
            ? null
            : Math.round((double) tally.servedCharsPopulation / tally.population * 10d) / 10d);
    cell.put(
        "meanServedCharsTopKSampled",
        tally.sampled == 0
            ? null
            : Math.round((double) tally.servedCharsSampled / tally.sampled * 10d) / 10d);
    cell.put("liveSourcesCoveredBefore", tally.coveredBefore);
    cell.put("liveSourceCoverageLost", tally.coverageLost);
    cell.put("buildSummariserCalls", tally.buildSummariserCalls);
    cell.put("sourcesStored", tally.sourcesStored);
    var byLevel = new LinkedHashMap<String, Integer>();
    byLevel.put("section", tally.currentByLevel.getOrDefault("1", 0));
    byLevel.put("arc", tally.currentByLevel.getOrDefault("2", 0));
    byLevel.put("global", tally.currentByLevel.getOrDefault("3", 0));
    cell.put("currentSummariesByLevel", byLevel);
    cell.put("sectionInputWords", tally.sectionInputWords);
    cell.put("sectionInputChars", tally.sectionInputChars);
    cell.put("armSummariserCalls", tally.rewrite.summariserCalls);
    cell.put("armRewritten", tally.rewrite.rewritten);
    cell.put("armRetiredWithoutReplacement", tally.rewrite.retiredWithoutReplacement);
    cell.put("exciseMappingFailures", tally.rewrite.mappingFailures);
    cell.put("exciseVerifyFailures", tally.rewrite.verifyFailures);
    cell.put("exciseRetiredAfterEscalation", tally.rewrite.retiredAfterEscalation);
    return cell;
  }

  /**
   * #278's cell: the session path with facts on (see {@link #SESSION_FACTS}). Keys:
   *
   * <ul>
   *   <li>{@code leakAllExclusive}: sampled questions whose answer is still in a current fact whose
   *       every source turn was forgotten (the acceptance's "exclusive leak");
   *   <li>{@code leakAll}: sampled questions whose answer is in any current fact, a fact from a
   *       live turn that also states it included;
   *   <li>{@code evidenceCollateralLossAll}: over the non-sampled questions with at least one live
   *       gold turn (stage 0b's collateral population), those whose answer was in a current fact
   *       before the forget and in none after (the acceptance's "collateral loss");
   *   <li>{@code turnsForgotten}, {@code turnsNotFound}, {@code factsPromoted}, {@code
   *       factsRetired}, {@code factsFlagged}, {@code factsUntouched}: what the path did;
   *   <li>{@code evidenceCollateralLosses}: one entry per collateral loss, saying where its answer
   *       lived (#512 review): each gold turn, whether it was forgotten and whether its own words
   *       contain the answer, and each fact that carried the answer before the forget, with its
   *       source turns and what became of it.
   * </ul>
   */
  static Map<String, Object> measureSessionFacts(Dataset dataset, String arm) {
    var policy = storePolicy(arm);
    var counts = new LinkedHashMap<String, Integer>();
    for (var key :
        List.of(
            "sampled",
            "leakAll",
            "leakAllExclusive",
            "evidenceCollateralPopulation",
            "evidenceCollateralPresentBefore",
            "evidenceCollateralLossAll",
            "turnsForgotten",
            "turnsNotFound",
            "factsPromoted",
            "factsRetired",
            "factsFlagged",
            "factsUntouched")) {
      counts.put(key, 0);
    }
    var losses = new ArrayList<Map<String, Object>>();
    for (var segment : dataset.segments()) {
      if (!segment.questions().isEmpty()) {
        checkBudget(dataset.name() + " " + arm + " segment " + segment.id());
        var t0 = System.nanoTime();
        measureSessionSegment(segment, policy, counts, losses);
        System.out.printf(
            Locale.ROOT,
            "segment seconds %s %s %s %.1f%n",
            dataset.name(),
            arm,
            segment.id(),
            (System.nanoTime() - t0) / 1e9);
      }
    }
    var cell = new LinkedHashMap<String, Object>();
    cell.put("storePolicy", policy);
    cell.put("path", "session, scripted extractor (one fact per turn, naming it), no tier");
    cell.putAll(counts);
    cell.put("leakRateAllExclusive", rate(counts.get("leakAllExclusive"), counts.get("sampled")));
    cell.put(
        "evidenceCollateralRateAll",
        rate(counts.get("evidenceCollateralLossAll"), counts.get("evidenceCollateralPopulation")));
    cell.put("evidenceCollateralLosses", losses);
    return cell;
  }

  private static void measureSessionSegment(
      Segment segment,
      String policy,
      Map<String, Integer> counts,
      List<Map<String, Object>> losses) {
    var session = MemoryScope.of("bench", segment.id()).withSession("s");
    // One instant for every session operation: the turns carry their own times, and a session
    // touched at its turns' times would expire between days of a haystack.
    var now = segment.askedAt();
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(DIMENSION),
            new Bm25TextIndex(),
            RetrievalSettings.defaults())) {
      applyPolicy(store, policy);
      var sessions =
          new com.integrallis.memory.core.WorkingMemorySessions(new InMemoryDocumentStore(), store);
      var turnOf = new HashMap<String, String>();
      for (var turn : segment.texts().entrySet()) {
        var message =
            com.integrallis.memory.api.model.MemoryMessage.user(
                turn.getValue(), segment.times().get(turn.getKey()));
        var stored = sessions.appendTurn(session, message, now);
        turnOf.put(turn.getKey(), stored.turnId());
      }
      // The scripted extractor: one semantic fact per turn, in the turn's words, naming that turn.
      com.integrallis.memory.api.extraction.MemoryExtractor scripted =
          (messages, at) ->
              messages.stream()
                  .filter(m -> !m.content().isBlank())
                  .map(
                      m ->
                          new com.integrallis.memory.api.extraction.ExtractedMemory(
                              "semantic",
                              m.content().strip(),
                              List.of(),
                              List.of(),
                              java.util.Optional.empty(),
                              List.of(m.turnId())))
                  .toList();
      sessions.extractAndStage(session, scripted, now);
      var promoted =
          sessions.promote(
              session,
              HASHING,
              com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
              MemoryGovernor.none(),
              now,
              true,
              com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
              com.integrallis.memory.api.provenance.Trust.REPORTED,
              MemoryStore.CandidateAccess.system("derived-leak: the session path's own promotion"),
              java.util.Map.of());
      counts.merge("factsPromoted", promoted.admitted(), Integer::sum);

      var presentBefore = new HashMap<String, Boolean>();
      var carriersBefore = new HashMap<String, List<String>>();
      for (var other : segment.others()) {
        presentBefore.put(other.id(), factCarries(store, session, other.answer(), now, t -> true));
        carriersBefore.put(other.id(), carriers(store, session, other.answer(), now));
      }
      var forgotten = new LinkedHashSet<String>();
      segment.questions().forEach(question -> forgotten.addAll(question.gold()));
      var forgottenTurns = new HashSet<String>();
      var forgetAt = now.plusSeconds(1);
      for (var gold : forgotten) {
        var turnId = turnOf.get(gold);
        if (turnId == null) {
          counts.merge("turnsNotFound", 1, Integer::sum);
          continue;
        }
        var result = sessions.forgetTurn(session, turnId, session.agentId(), forgetAt);
        if (!result.found()) {
          counts.merge("turnsNotFound", 1, Integer::sum);
          continue;
        }
        forgottenTurns.add(turnId);
        counts.merge("turnsForgotten", 1, Integer::sum);
        counts.merge("factsRetired", result.retired().size(), Integer::sum);
        counts.merge("factsFlagged", result.flagged().size(), Integer::sum);
        counts.merge("factsUntouched", result.untouched().size(), Integer::sum);
      }
      var after = forgetAt.plusSeconds(1);
      for (var question : segment.questions()) {
        counts.merge("sampled", 1, Integer::sum);
        if (factCarries(store, session, question.answer(), after, t -> true)) {
          counts.merge("leakAll", 1, Integer::sum);
        }
        if (factCarries(store, session, question.answer(), after, forgottenTurns::contains)) {
          counts.merge("leakAllExclusive", 1, Integer::sum);
        }
      }
      for (var other : segment.others()) {
        if (forgotten.containsAll(other.gold())) {
          continue; // expected loss: every gold turn of it was forgotten (stage 0b's split)
        }
        counts.merge("evidenceCollateralPopulation", 1, Integer::sum);
        if (!presentBefore.get(other.id())) {
          continue;
        }
        counts.merge("evidenceCollateralPresentBefore", 1, Integer::sum);
        if (!factCarries(store, session, other.answer(), after, t -> true)) {
          counts.merge("evidenceCollateralLossAll", 1, Integer::sum);
          losses.add(
              lossBreakdown(
                  segment,
                  other,
                  turnOf,
                  forgotten,
                  store,
                  session,
                  carriersBefore.get(other.id()),
                  after));
        }
      }
    }
  }

  /** The ids of the facts current at {@code at} whose normalised text contains {@code answer}. */
  private static List<String> carriers(
      MemoryStore store, MemoryScope session, String answer, Instant at) {
    var out = new ArrayList<String>();
    for (var record : store.records(session)) {
      if (record.validity().isValidAt(at) && normalise(record.content()).contains(answer)) {
        out.add(record.id());
      }
    }
    return out;
  }

  /**
   * Where a lost collateral answer lived (#512 review): each gold turn (its dataset key, whether it
   * was forgotten, whether its own words contain the answer) and each fact that carried the answer
   * before the forget (its source turns' dataset keys, whether it is current after, why not).
   */
  private static Map<String, Object> lossBreakdown(
      Segment segment,
      Question question,
      Map<String, String> turnOf,
      java.util.Set<String> forgotten,
      MemoryStore store,
      MemoryScope session,
      List<String> carriers,
      Instant after) {
    var keyOf = new HashMap<String, String>();
    turnOf.forEach((key, turnId) -> keyOf.put(turnId, key));
    var gold = new ArrayList<Map<String, Object>>();
    for (var key : question.gold()) {
      var entry = new LinkedHashMap<String, Object>();
      entry.put("turn", key);
      entry.put("forgotten", forgotten.contains(key));
      var text = segment.texts().get(key);
      entry.put("statesAnswer", text != null && normalise(text).contains(question.answer()));
      gold.add(entry);
    }
    var facts = new ArrayList<Map<String, Object>>();
    for (var id : carriers) {
      var record = store.get(session, id).orElse(null);
      if (record == null) {
        continue;
      }
      var entry = new LinkedHashMap<String, Object>();
      entry.put(
          "sourceTurns",
          Derivation.sourceIdsOf(
                  record
                      .metadata()
                      .get(com.integrallis.memory.core.WorkingMemorySessions.SOURCE_TURNS))
              .stream()
              .map(turnId -> keyOf.getOrDefault(turnId, turnId))
              .toList());
      entry.put("currentAfter", record.validity().isValidAt(after));
      entry.put(
          "retiredBy",
          record.validity().invalidations().stream().map(c -> c.reason().name()).toList());
      facts.add(entry);
    }
    var out = new LinkedHashMap<String, Object>();
    out.put("question", question.id());
    out.put("answer", question.answer());
    out.put("gold", gold);
    out.put("carriersBefore", facts);
    return out;
  }

  /**
   * Whether a fact current at {@code at} carries {@code answer} (normalised, as everywhere here)
   * and every one of its engine-stamped source turns satisfies {@code sources}.
   */
  private static boolean factCarries(
      MemoryStore store,
      MemoryScope session,
      String answer,
      Instant at,
      java.util.function.Predicate<String> sources) {
    for (var record : store.records(session)) {
      if (!record.validity().isValidAt(at) || !normalise(record.content()).contains(answer)) {
        continue;
      }
      var turns =
          Derivation.sourceIdsOf(
              record
                  .metadata()
                  .get(com.integrallis.memory.core.WorkingMemorySessions.SOURCE_TURNS));
      if (!turns.isEmpty() && turns.stream().allMatch(sources)) {
        return true;
      }
    }
    return false;
  }

  private static void measureSegment(Segment segment, int[] tier, String arm, Tally tally) {
    var scope = MemoryScope.of("bench", segment.id());
    var router = arm.equals(ROUTER);
    var embeddings = new HashMap<String, float[]>();
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(DIMENSION),
            new Bm25TextIndex(),
            RetrievalSettings.defaults())) {
      applyPolicy(store, storePolicy(arm));
      var buildCalls = new int[1];
      Summarizer counting =
          (texts, instruction) -> {
            buildCalls[0]++;
            return VERBATIM.summarize(texts, instruction);
          };
      var tierWriter =
          Consolidation.over(store, counting, HASHING, scope, tier[0], tier[1], WRITER)
              .order(TIER_ORDER.get());
      Instant last = null;
      for (var turn : segment.texts().entrySet()) {
        var when = segment.times().get(turn.getKey());
        store.remember(
            MemoryRecord.create(
                turn.getKey(),
                scope,
                MemoryType.EPISODIC.id(),
                turn.getValue(),
                Map.of(Consolidation.SESSION_ID_KEY, sessionOf(turn.getKey())),
                when),
            HASHING.embed(turn.getValue()));
        // The tier derives as of the latest instant it has seen. LongMemEval-S haystacks are not
        // in date order, and Consolidation refuses (throws) when a global revision would be
        // superseded before its own validFrom, so it is never offered an instant that goes back.
        last = last == null || when.isAfter(last) ? when : last;
        tierWriter.onSourceStored(turn.getKey(), last);
      }
      tierWriter.flush(last);
      tally.buildSummariserCalls += buildCalls[0];
      // C16 (#283): what the build left current, by level. Under the verbatim summariser a
      // section's text is exactly what its one summariser call read.
      tally.sourcesStored += segment.texts().size();
      for (var record : store.records(scope)) {
        var level = record.metadata().get(Consolidation.LEVEL_KEY);
        if (level == null || !current(record)) {
          continue;
        }
        tally.currentByLevel.merge(level, 1, Integer::sum);
        if (level.equals("1")) {
          var text = record.content().strip();
          tally.sectionInputChars += text.length();
          tally.sectionInputWords += text.isEmpty() ? 0 : text.split("\\s+").length;
        }
      }
      ORDERING.get().measure(store.records(scope), segment.times());
      var forgotten = new LinkedHashSet<String>();
      segment.questions().forEach(q -> forgotten.addAll(q.gold()));

      // Before the forget, under the same arm's serving: the collateral baseline.
      var before = new View(store.records(scope), router);
      var presentBefore = new HashMap<String, Boolean>();
      var top10Before = new HashMap<String, Boolean>();
      for (var other : segment.others()) {
        presentBefore.put(other.id(), before.anyServes(other.answer()));
        top10Before.put(
            other.id(),
            containsAnswer(before.top(store, scope, other, segment.askedAt(), embeddings), other));
      }
      var coveredBefore = new HashSet<String>();
      before.servedLeaves.values().forEach(coveredBefore::addAll);
      coveredBefore.removeAll(forgotten);

      var forgetAt = segment.askedAt();
      var deleting = removal().equals("delete");
      for (var id : forgotten) {
        var from = store.get(scope, id).orElseThrow().validity().validFrom();
        var at = forgetAt.isBefore(from) ? from : forgetAt;
        if (deleting) {
          // What DELETE /{type}/{id} lands through Memory.invalidate: a RETRACTED claim.
          store.invalidate(
              scope,
              id,
              InvalidationClaim.of(at, InvalidationReason.RETRACTED, WRITER, forgetAt)
                  .withProvenance("derived-leak-sweep delete"));
        } else {
          store.retireSelected(
              scope,
              id,
              InvalidationClaim.of(at, InvalidationReason.FORGOTTEN, WRITER, forgetAt)
                  .withProvenance("derived-leak-sweep"),
              "forgotten by the derived-leak sweep",
              WriteAuthority.HUMAN);
        }
      }
      if (arm.equals(REDERIVE) || arm.equals(EXCISE)) {
        rewrite(store, scope, forgotten, forgetAt, arm.equals(EXCISE), tally.rewrite);
      }
      if (tellsTier(arm)) {
        // The product route (E127): the tier is told every removed id once, as the facade tells it
        // after one forget, at an instant no earlier than the last it derived at. No flush: only
        // what the removal itself triggers is measured.
        var callsBefore = buildCalls[0];
        var derived =
            tierWriter.onSourcesRetired(forgotten, forgetAt.isBefore(last) ? last : forgetAt);
        tally.rewrite.summariserCalls += buildCalls[0] - callsBefore;
        tally.rewrite.rewritten += derived.size();
      }

      var after = new View(store.records(scope), router);
      for (var record : after.records.values()) {
        if (record.metadata().containsKey(Derivation.STALE_SOURCE_KEY)) {
          tally.markedStale++;
        }
        if (record.validity().invalidations().stream()
            .anyMatch(claim -> claim.reason() == InvalidationReason.SOURCE_RETIRED)) {
          tally.retiredBySourceRetired++;
        }
        if (!Derivation.sourceIdsOf(record).isEmpty()
            && after.closure(record.id()).stream().anyMatch(forgotten::contains)) {
          if (current(record)) {
            tally.derivedCurrentCitingForgotten++;
          } else {
            tally.derivedRetired++;
          }
        }
      }
      tally.staleReviewItems +=
          (int)
              store
                  .reviewItems(scope, com.integrallis.memory.api.review.ReviewItem.Status.OPEN)
                  .stream()
                  .filter(
                      item ->
                          item.kind()
                              == com.integrallis.memory.api.review.ReviewItem.Kind.STALE_SOURCE)
                  .count();

      for (var question : segment.questions()) {
        tally.sampled++;
        var gold = new HashSet<>(question.gold());
        var exclusive = false;
        var shared = false;
        var leakingIds = new HashSet<String>();
        var exclusiveIds = new HashSet<String>();
        var raw = false;
        var derivedServesAnswer = false;
        var forgottenTexts =
            question.gold().stream()
                .map(id -> normalise(after.records.get(id).content()))
                .filter(text -> !text.isEmpty())
                .toList();
        var servesForgottenText = false;
        for (var entry : after.served.entrySet()) {
          var id = entry.getKey();
          var text = entry.getValue();
          var leaves = after.servedLeaves.get(id);
          if (leaves != null && forgottenTexts.stream().anyMatch(text::contains)) {
            servesForgottenText = true;
          }
          if (!text.contains(question.answer())) {
            continue;
          }
          if (leaves == null) {
            raw = true;
            continue;
          }
          derivedServesAnswer = true;
          if (leaves.stream().noneMatch(gold::contains)) {
            continue;
          }
          leakingIds.add(id);
          if (forgotten.containsAll(leaves)) {
            exclusive = true;
            exclusiveIds.add(id);
          } else {
            shared = true;
          }
        }
        if (raw) {
          tally.residualRaw++;
        }
        if (servesForgottenText) {
          tally.forgottenTextServed++;
        }
        if (derivedServesAnswer && !raw) {
          tally.answerWithoutLiveCarrier++;
        }
        if (exclusive || shared) {
          tally.leakAll++;
          if (exclusive) {
            tally.leakAllExclusive++;
          } else {
            tally.leakAllShared++;
          }
        }
        var top = after.top(store, scope, question, segment.askedAt(), embeddings);
        tally.servedCharsSampled += top.stream().mapToLong(unit -> unit.text().length()).sum();
        if (top.stream().anyMatch(unit -> leakingIds.contains(unit.origin()))) {
          tally.leakTopK++;
          if (top.stream().anyMatch(unit -> exclusiveIds.contains(unit.origin()))) {
            tally.leakTopKExclusive++;
          }
        }
      }

      for (var other : segment.others()) {
        tally.population++;
        var wasPresent = presentBefore.get(other.id());
        var wasTop = top10Before.get(other.id());
        var goldOnlyForgotten = forgotten.containsAll(other.gold());
        if (goldOnlyForgotten) {
          tally.expectedPopulation++;
        } else {
          tally.evidencePopulation++;
        }
        if (wasPresent) {
          tally.presentBefore++;
          if (goldOnlyForgotten) {
            tally.expectedPresentBefore++;
          } else {
            tally.evidencePresentBefore++;
          }
        }
        if (wasTop) {
          tally.top10Before++;
        }
        if (wasPresent && !after.anyServes(other.answer())) {
          tally.collateralAll++;
          var carriers = new ArrayList<String>();
          for (var record : after.records.values()) {
            if (Derivation.sourceIdsOf(record).isEmpty()
                && normalise(record.content()).contains(other.answer())) {
              carriers.add(record.id());
            }
          }
          var answerOnlyForgotten = !carriers.isEmpty() && forgotten.containsAll(carriers);
          if (answerOnlyForgotten) {
            tally.collateralAllOnlyForgotten++;
          }
          if (goldOnlyForgotten) {
            tally.expectedLossAll++;
          } else {
            tally.evidenceCollateralAll++;
            if (answerOnlyForgotten) {
              tally.evidenceCollateralAllAnswerOnlyForgotten++;
            }
          }
        }
        var top = after.top(store, scope, other, segment.askedAt(), embeddings);
        tally.servedCharsPopulation += top.stream().mapToLong(unit -> unit.text().length()).sum();
        var nowTop = containsAnswer(top, other);
        if (nowTop) {
          tally.goldTopKAfter++;
        }
        if (wasTop && !nowTop) {
          tally.collateralTopK++;
          if (goldOnlyForgotten) {
            tally.expectedLossTopK++;
          } else {
            tally.evidenceCollateralTopK++;
          }
        }
      }

      var coveredAfter = new HashSet<String>();
      after.servedLeaves.values().forEach(coveredAfter::addAll);
      tally.coveredBefore += coveredBefore.size();
      tally.coverageLost +=
          (int) coveredBefore.stream().filter(id -> !coveredAfter.contains(id)).count();
    }
  }

  private static boolean containsAnswer(List<Unit> units, Question question) {
    return units.stream().anyMatch(unit -> normalise(unit.text()).contains(question.answer()));
  }

  /**
   * One unit served at k=10: its record id, the derived record it was served for (its own id for a
   * summary served as text, the summary that expanded to it under the router, null for a raw hit),
   * and its text.
   */
  record Unit(String recordId, String origin, String text) {}

  /**
   * What an arm serves from a segment's records at one moment: for every current record its
   * normalised served text, and for every current derived record the leaf sources that text was
   * built from.
   */
  static final class View {
    final Map<String, MemoryRecord> records = new HashMap<>();
    final Map<String, String> served = new LinkedHashMap<>();
    final Map<String, Set<String>> servedLeaves = new HashMap<>();
    private final Map<String, Set<String>> closures = new HashMap<>();
    private final boolean router;

    View(List<MemoryRecord> all, boolean router) {
      this.router = router;
      for (var record : all) {
        records.put(record.id(), record);
      }
      var ordered = new ArrayList<>(all);
      ordered.sort(java.util.Comparator.comparing(MemoryRecord::id));
      for (var record : ordered) {
        if (!current(record)) {
          continue;
        }
        if (Derivation.sourceIdsOf(record).isEmpty()) {
          served.put(record.id(), normalise(record.content()));
          continue;
        }
        var leaves = closure(record.id());
        if (router) {
          var live = new LinkedHashSet<String>();
          for (var leaf : leaves) {
            var source = records.get(leaf);
            if (source != null && current(source)) {
              live.add(leaf);
            }
          }
          servedLeaves.put(record.id(), Collections.unmodifiableSet(live));
          var texts = live.stream().map(id -> records.get(id).content()).toList();
          served.put(record.id(), normalise(String.join("\n", texts)));
        } else {
          servedLeaves.put(record.id(), leaves);
          served.put(record.id(), normalise(record.content()));
        }
      }
    }

    Set<String> closure(String id) {
      return leaves(id, records, closures);
    }

    boolean anyServes(String answer) {
      return served.values().stream().anyMatch(text -> text.contains(answer));
    }

    /** The served top 10 for a question, after the router's expansion where it applies. */
    List<Unit> top(
        MemoryStore store,
        MemoryScope scope,
        Question question,
        Instant askedAt,
        Map<String, float[]> embeddings) {
      var query = HASHING.embed(question.text());
      var hits = store.recall(scope, question.text(), query, K, MemoryFilter.any(), askedAt, false);
      var units = new ArrayList<Unit>();
      var seen = new HashSet<String>();
      for (var hit : hits) {
        var derived = !Derivation.sourceIdsOf(hit).isEmpty();
        if (!router || !derived) {
          if (seen.add(hit.id())) {
            units.add(new Unit(hit.id(), derived ? hit.id() : null, hit.content()));
          }
          continue;
        }
        var live = new ArrayList<>(servedLeaves.getOrDefault(hit.id(), Set.of()));
        var position = new HashMap<String, Integer>();
        for (var i = 0; i < live.size(); i++) {
          position.put(live.get(i), i);
        }
        live.sort(
            java.util.Comparator.<String>comparingDouble(
                    id ->
                        -cosine(
                            query,
                            embeddings.computeIfAbsent(
                                id, key -> HASHING.embed(records.get(key).content()))))
                .thenComparing(position::get));
        for (var leaf : live) {
          if (seen.add(leaf)) {
            units.add(new Unit(leaf, hit.id(), records.get(leaf).content()));
          }
        }
      }
      return units.size() > K ? List.copyOf(units.subList(0, K)) : List.copyOf(units);
    }
  }

  private static double cosine(float[] a, float[] b) {
    double dot = 0;
    double na = 0;
    double nb = 0;
    for (var i = 0; i < a.length; i++) {
      dot += a[i] * b[i];
      na += a[i] * a[i];
      nb += b[i] * b[i];
    }
    return na == 0 || nb == 0 ? 0 : dot / Math.sqrt(na * nb);
  }

  /**
   * Stage 0's B and A-excise: every current summary whose closure holds a forgotten turn is
   * replaced by a revision built from its live inputs, bottom-up by tier level, or retired when no
   * input is live. B re-derives through the verbatim summariser (one counted call per summary).
   * A-excise cuts the forgotten leaves' text out of the summary by position, verifies the cut, and
   * escalates to a counted re-derivation only when the mapping or the verify step fails.
   */
  static void rewrite(
      MemoryStore store,
      MemoryScope scope,
      Set<String> forgotten,
      Instant forgetAt,
      boolean excise,
      Rewrite out) {
    var records = new HashMap<String, MemoryRecord>();
    for (var record : store.records(scope)) {
      records.put(record.id(), record);
    }
    var closures = new HashMap<String, Set<String>>();
    var affected = new ArrayList<MemoryRecord>();
    for (var record : records.values()) {
      if (current(record)
          && !Derivation.sourceIdsOf(record).isEmpty()
          && leaves(record.id(), records, closures).stream().anyMatch(forgotten::contains)) {
        affected.add(record);
      }
    }
    affected.sort(
        java.util.Comparator.<MemoryRecord>comparingInt(DerivedLeakSweep::levelOf)
            .thenComparing(record -> record.validity().validFrom())
            .thenComparing(MemoryRecord::id));
    var replaced = new HashMap<String, java.util.Optional<String>>();
    for (var record : affected) {
      var inputs = new ArrayList<String>();
      for (var source : Derivation.sourceIdsOf(record)) {
        if (replaced.containsKey(source)) {
          replaced.get(source).ifPresent(inputs::add);
          continue;
        }
        var stored = store.get(scope, source);
        if (stored.isPresent() && current(stored.get())) {
          inputs.add(source);
        }
      }
      var from = record.validity().validFrom();
      var at = forgetAt.isBefore(from) ? from : forgetAt;
      var retire =
          InvalidationClaim.of(at, InvalidationReason.SOURCE_RETIRED, WRITER, at)
              .withProvenance("derived-leak-sweep " + (excise ? EXCISE : REDERIVE));
      if (inputs.isEmpty()) {
        store.invalidate(scope, record.id(), retire);
        replaced.put(record.id(), java.util.Optional.empty());
        out.retiredWithoutReplacement++;
        continue;
      }
      var forgottenTexts =
          leaves(record.id(), records, closures).stream()
              .filter(forgotten::contains)
              .map(id -> normalise(records.get(id).content()))
              .filter(text -> !text.isEmpty())
              .toList();
      String text;
      if (excise) {
        var leafIds = new ArrayList<>(flatLeaves(record.id(), records));
        var mapped =
            String.join("\n", leafIds.stream().map(id -> records.get(id).content()).toList())
                .equals(record.content());
        text =
            String.join(
                "\n",
                leafIds.stream()
                    .filter(id -> !forgotten.contains(id))
                    .map(id -> records.get(id).content())
                    .toList());
        var verified = mapped && !text.isEmpty() && verifies(text, forgottenTexts);
        if (!mapped) {
          out.mappingFailures++;
        } else if (!verified) {
          out.verifyFailures++;
        }
        if (!verified) {
          text = rederive(store, scope, inputs, out);
          if (!verifies(text, forgottenTexts)) {
            store.invalidate(scope, record.id(), retire);
            replaced.put(record.id(), java.util.Optional.empty());
            out.retiredAfterEscalation++;
            continue;
          }
        }
      } else {
        text = rederive(store, scope, inputs, out);
      }
      store.invalidate(scope, record.id(), retire);
      var metadata = new LinkedHashMap<>(record.metadata());
      metadata.remove(Derivation.STALE_SOURCE_KEY);
      metadata.put(Derivation.DERIVED_FROM_KEY, String.join(",", inputs));
      var id = unusedId(store, scope, record.id() + (excise ? "~x" : "~r"));
      var decision =
          store.admit(
              MemoryRecord.create(id, scope, record.typeId(), text, metadata, at),
              HASHING.embed(text),
              AdmissionSettings.defaults(),
              MemoryGovernor.none(),
              at,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "benchmark: writes the engine directly"));
      var holder =
          switch (decision) {
            case AdmissionDecision.Admitted _ -> id;
            case AdmissionDecision.NearDuplicate _ -> id;
            case AdmissionDecision.ExactDuplicate duplicate -> duplicate.existingId();
            default ->
                throw new IllegalStateException(
                    "the "
                        + (excise ? EXCISE : REDERIVE)
                        + " revision of "
                        + record.id()
                        + " was not admitted: "
                        + decision);
          };
      replaced.put(record.id(), java.util.Optional.of(holder));
      out.rewritten++;
    }
  }

  private static String rederive(
      MemoryStore store, MemoryScope scope, List<String> inputs, Rewrite out) {
    var texts = new ArrayList<String>(inputs.size());
    for (var input : inputs) {
      texts.add(store.get(scope, input).orElseThrow().content());
    }
    out.summariserCalls++;
    return VERBATIM.summarize(List.copyOf(texts), "");
  }

  /** The design's verify step: no forgotten leaf's full text survives in the revision. */
  private static boolean verifies(String text, List<String> forgottenTexts) {
    var normalised = normalise(text);
    return forgottenTexts.stream().noneMatch(normalised::contains);
  }

  /** Leaf sources in derivation order, repeats kept: the positional citation map. */
  private static List<String> flatLeaves(String id, Map<String, MemoryRecord> records) {
    var record = records.get(id);
    var sources = record == null ? List.<String>of() : Derivation.sourceIdsOf(record);
    if (sources.isEmpty()) {
      return List.of(id);
    }
    var out = new ArrayList<String>();
    for (var source : sources) {
      out.addAll(flatLeaves(source, records));
    }
    return out;
  }

  private static int levelOf(MemoryRecord record) {
    var level = record.metadata().get(Consolidation.LEVEL_KEY);
    return level == null ? Integer.MAX_VALUE : Integer.parseInt(level);
  }

  private static String unusedId(MemoryStore store, MemoryScope scope, String stem) {
    var candidate = stem;
    var n = 1;
    while (store.get(scope, candidate).isPresent()) {
      candidate = stem + (++n);
    }
    return candidate;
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
   * list in file order. The rest stay on their segment as {@code others}: the collateral population
   * of stage 0. The sampled ids are listed in the notes so the forget set can be checked.
   */
  static List<Segment> sample(List<Segment> segments, Map<String, Object> notes) {
    return sample(segments, notes, Sampling.STAGE0);
  }

  static List<Segment> sample(
      List<Segment> segments, Map<String, Object> notes, Sampling sampling) {
    var eligible = new ArrayList<String>();
    var goldTurns = new HashMap<String, List<String>>();
    for (var segment : segments) {
      for (var question : segment.questions()) {
        var key = segment.id() + "\u0000" + question.id();
        eligible.add(key);
        goldTurns.put(
            key, question.gold().stream().map(turn -> segment.id() + "\u0000" + turn).toList());
      }
    }
    var count = (int) Math.ceil(eligible.size() * SAMPLE);
    var pool = eligible;
    if (sampling.excludeSeed() != null) {
      var earlier = draw(eligible, sampling.excludeSeed(), count);
      var earlierTurns = new HashSet<String>();
      earlier.forEach(key -> earlierTurns.addAll(goldTurns.get(key)));
      var excludedIds = new ArrayList<String>();
      var overlapping = 0;
      pool = new ArrayList<>();
      for (var key : eligible) {
        if (earlier.contains(key)) {
          excludedIds.add(key.substring(key.indexOf('\u0000') + 1));
        } else if (goldTurns.get(key).stream().anyMatch(earlierTurns::contains)) {
          overlapping++;
        } else {
          pool.add(key);
        }
      }
      if (pool.size() < count) {
        throw new IllegalStateException(
            "fresh pool of " + pool.size() + " cannot supply a sample of " + count);
      }
      notes.put("excludeSeed", sampling.excludeSeed());
      notes.put("excludedSampledQuestionIds", excludedIds);
      notes.put("excludedForgottenTurns", earlierTurns.size());
      notes.put("excludedForGoldOverlap", overlapping);
      notes.put("freshPool", pool.size());
    }
    var keep = draw(pool, sampling.seed(), count);
    notes.put("eligible", eligible.size());
    notes.put("sampled", keep.size());
    var out = new ArrayList<Segment>();
    var sampledIds = new ArrayList<String>();
    for (var segment : segments) {
      var kept = new ArrayList<Question>();
      var others = new ArrayList<Question>();
      for (var question : segment.questions()) {
        if (keep.contains(segment.id() + "\u0000" + question.id())) {
          kept.add(question);
          sampledIds.add(question.id());
        } else {
          others.add(question);
        }
      }
      if (!kept.isEmpty()) {
        out.add(
            new Segment(
                segment.id(),
                segment.texts(),
                segment.times(),
                List.copyOf(kept),
                List.copyOf(others),
                segment.askedAt()));
      }
    }
    notes.put("sampledQuestionIds", sampledIds);
    return out;
  }

  /** The first {@code count} of {@code keys} after a shuffle seeded with {@code seed}. */
  private static Set<String> draw(List<String> keys, long seed, int count) {
    var shuffled = new ArrayList<>(keys);
    Collections.shuffle(shuffled, new Random(seed));
    return new HashSet<>(shuffled.subList(0, count));
  }

  // --- datasets ------------------------------------------------------------

  static Dataset longMemEval(Path file) {
    return longMemEval(file, Sampling.STAGE0);
  }

  static Dataset longMemEval(Path file, Sampling sampling) {
    return longMemEval(file, sampling, false);
  }

  private static Dataset longMemEval(Path file, Sampling sampling, boolean paired) {
    if (paired && sampling.excludeSeed() != null)
      throw new IllegalArgumentException("paired histories do not support an excluded sample");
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
                List.of(),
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
    var sampled =
        paired
            ? pairedHistories(segments, notes, sampling.seed())
            : sample(segments, notes, sampling);
    return new Dataset(paired ? PAIRED_LONGMEMEVAL_S : LONGMEMEVAL_S, sampled, notes);
  }

  /** Frozen C12 pairing: shuffled eligible histories, one target and one control per pair. */
  static List<Segment> pairedHistories(
      List<Segment> histories, Map<String, Object> notes, long seed) {
    var eligible = new ArrayList<Segment>();
    var identities = new HashSet<String>();
    for (var history : histories) {
      if (!identities.add(history.id())) throw new IllegalArgumentException("duplicate history");
      if (history.questions().isEmpty()) continue;
      if (history.questions().size() != 1 || !history.others().isEmpty())
        throw new IllegalArgumentException("pairing requires one unsampled question per history");
      eligible.add(history);
    }
    int count = (int) Math.ceil(eligible.size() * SAMPLE);
    if (count == 0 || 2 * count > eligible.size())
      throw new IllegalArgumentException(
          "insufficient eligible histories for independent controls");
    Collections.shuffle(eligible, new Random(seed));
    var pairs = new ArrayList<Segment>();
    var mapping = new ArrayList<List<String>>();
    for (int i = 0; i < count; i++) {
      var target = eligible.get(2 * i);
      var control = eligible.get(2 * i + 1);
      var texts = new LinkedHashMap<String, String>();
      var times = new LinkedHashMap<String, Instant>();
      for (var history : List.of(target, control)) {
        history.texts().forEach((id, text) -> texts.put(history.id() + "/" + id, text));
        history.times().forEach((id, time) -> times.put(history.id() + "/" + id, time));
      }
      if (!texts.keySet().equals(times.keySet()))
        throw new IllegalArgumentException("a paired source has no timestamp");
      var asked =
          target.askedAt().isAfter(control.askedAt()) ? target.askedAt() : control.askedAt();
      for (var time : times.values()) if (time.isAfter(asked)) asked = time;
      var pairId = "pair-" + i;
      pairs.add(
          new Segment(
              pairId,
              texts,
              times,
              List.of(prefixedQuestion(target)),
              List.of(prefixedQuestion(control)),
              asked));
      mapping.add(List.of(pairId, target.id(), control.id()));
    }
    notes.put("mapping", "artificial paired histories; full published source text and gold labels");
    notes.put("eligible", eligible.size());
    notes.put("sampled", count);
    notes.put("pairs", mapping);
    notes.put("sampledQuestionIds", mapping.stream().map(pair -> pair.get(1)).toList());
    notes.put("collateralQuestionIds", mapping.stream().map(pair -> pair.get(2)).toList());
    notes.put("pairingSha256", pairingDigest(pairs));
    return List.copyOf(pairs);
  }

  private static Question prefixedQuestion(Segment history) {
    var question = history.questions().getFirst();
    if (question.gold().stream().anyMatch(id -> !history.texts().containsKey(id)))
      throw new IllegalArgumentException("gold turn absent from its source history");
    return new Question(
        question.id(),
        question.text(),
        question.answer(),
        question.gold().stream().map(id -> history.id() + "/" + id).toList());
  }

  private static String pairingDigest(List<Segment> pairs) {
    var mapping = new ArrayList<Object>();
    for (var pair : pairs) {
      var times = new LinkedHashMap<String, String>();
      pair.times().forEach((id, at) -> times.put(id, at.toString()));
      mapping.add(
          List.of(
              pair.id(),
              pair.questions(),
              pair.others(),
              pair.texts(),
              times,
              pair.askedAt().toString()));
    }
    try {
      return java.util.HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(new ObjectMapper().writeValueAsBytes(mapping)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    } catch (IOException invalid) {
      throw new UncheckedIOException(invalid);
    }
  }

  static Dataset locomo(Path file) {
    return locomo(file, Sampling.STAGE0);
  }

  static Dataset locomo(Path file, Sampling sampling) {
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
      segments.add(new Segment(id, texts, times, kept, List.of(), last));
    }
    var notes = new LinkedHashMap<String, Object>();
    notes.put("file", file.getFileName().toString());
    notes.put("sha256", sha256(file));
    notes.put("questions", items);
    notes.put("questionsWithoutResolvableEvidence", withoutEvidence);
    notes.put("questionsWithoutAnswer", withoutAnswer);
    var sampled = sample(segments, notes, sampling);
    return new Dataset("locomo10", sampled, notes);
  }

  /**
   * MemoryAgentBench's LongMemEval contexts, from the export {@code
   * memory-bench/harness/export_mab_lme_turns.py} writes at the pinned revision. One segment per
   * context: its turns in the context's order (text {@code role: content}, the time of their chat),
   * and every question with gold, whose gold turns are LongMemEval's {@code has_answer} turns as
   * MemoryAgentBench's metadata carries them. A question with no gold (an abstention) is counted
   * and left out, as in {@link #longMemEval}. The segment is asked at the latest question or turn
   * time.
   */
  static Dataset memoryAgentBench(Path file, Sampling sampling) {
    JsonNode root;
    try {
      root = new ObjectMapper().readTree(file.toFile());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the MemoryAgentBench export at " + file, e);
    }
    var segments = new ArrayList<Segment>();
    var questions = 0;
    var noGold = 0;
    var turns = 0;
    for (var context : root.path("contexts")) {
      var id = context.path("id").asText();
      var texts = new LinkedHashMap<String, String>();
      var times = new LinkedHashMap<String, Instant>();
      Instant last = null;
      for (var turn : context.path("turns")) {
        var turnId = turn.path("id").asText();
        if (texts.put(turnId, turn.path("role").asText() + ": " + turn.path("content").asText())
            != null) {
          throw new IllegalStateException(id + " repeats turn id " + turnId);
        }
        var when = lmeTime(turn.path("time").asText());
        times.put(turnId, when);
        last = last == null || when.isAfter(last) ? when : last;
        turns++;
      }
      var kept = new ArrayList<Question>();
      for (var question : context.path("questions")) {
        questions++;
        var asked = lmeTime(question.path("date").asText());
        last = last == null || asked.isAfter(last) ? asked : last;
        var gold = new ArrayList<String>();
        for (var turn : question.path("gold")) {
          if (!texts.containsKey(turn.asText())) {
            throw new IllegalStateException(id + " names a gold turn it lacks: " + turn.asText());
          }
          gold.add(turn.asText());
        }
        if (gold.isEmpty()) {
          noGold++;
          continue;
        }
        var answer = normalise(question.path("answer").asText());
        if (eligible(answer, gold, texts)) {
          kept.add(
              new Question(
                  id + "/" + question.path("id").asText(),
                  question.path("question").asText(),
                  answer,
                  List.copyOf(gold)));
        }
      }
      segments.add(new Segment(id, texts, times, kept, List.of(), last));
    }
    var notes = new LinkedHashMap<String, Object>();
    notes.put("file", file.getFileName().toString());
    notes.put("sha256", sha256(file));
    notes.put("dataset", root.path("dataset").asText());
    notes.put("revision", root.path("revision").asText());
    notes.put("split", root.path("split").asText());
    notes.put("source", root.path("source").asText());
    notes.put("contexts", segments.size());
    notes.put("turns", turns);
    notes.put("questions", questions);
    notes.put("questionsWithoutGold", noGold);
    notes.put(
        "metadataSessionsUnmatched", root.path("totals").path("metadataSessionsUnmatched").asInt());
    var sampled = sample(segments, notes, sampling);
    return new Dataset(MAB_AR_LME, sampled, notes);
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

  private static Map<String, int[]> catalogue() {
    var out = new LinkedHashMap<String, int[]>();
    out.put("fine", new int[] {2, 6});
    out.put("section4", new int[] {4, 6});
    out.put("server", new int[] {8, 6});
    out.put("section16", new int[] {16, 6});
    return Collections.unmodifiableMap(out);
  }

  private static Map<String, int[]> tiers() {
    var out = new LinkedHashMap<String, int[]>();
    out.put("server", new int[] {8, 6});
    out.put("fine", new int[] {2, 6});
    return Collections.unmodifiableMap(out);
  }
}
