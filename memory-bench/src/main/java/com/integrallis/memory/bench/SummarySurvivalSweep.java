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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.bench.dataset.LongMemEvalEvalSet;
import com.integrallis.memory.core.Compaction;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.core.graph.ClaimGraph;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Fact survival through a summarising pass (#265, ledger rows C6 and C23). Every pass this store
 * runs retires its sources on the assumption that the summary kept what mattered; this measures
 * whether it did, with no reader and no spend: each dataset question's gold answer string is looked
 * for in what is still current after the pass.
 *
 * <p>Arms, each a switch on the real code path:
 *
 * <ul>
 *   <li>{@code consolidate}: {@link Compaction#consolidateOlderThan} as shipped, one summary of at
 *       most 200 words over every foldable memory of the segment.
 *   <li>{@code fanin:<m>}: the same pass with at most {@code m} sources per summary (#265).
 *   <li>{@code extractive}: the same pass with a verbatim summariser that joins its sources; the
 *       harness's own kill criterion, because it must keep everything.
 *   <li>{@code wm}: recursive working-memory compaction ({@code WorkingMemorySessions#compact}, the
 *       mechanism #10 relies on), the segment's turns appended to one session under a small token
 *       budget and compacted whenever it is over budget; what is current is the rolling summary
 *       plus the turns not yet folded.
 * </ul>
 *
 * <p>The score is string containment after whitespace and case normalisation: a summary that keeps
 * "Business Administration" as "business admin" counts as a loss. That is the primary metric #265
 * names, and C7 (whether containment ranks arms the way judged accuracy does) is a separate
 * question this harness does not answer.
 */
public final class SummarySurvivalSweep {

  static final int DIMENSION = 8;
  private static final String TYPE = MemoryType.EPISODIC.id();

  private SummarySurvivalSweep() {}

  /** One turn of a segment, in the unit the retrieval harness uses ({@code role: content}). */
  record Turn(String id, String text, Instant at) {}

  /**
   * A claim the dataset states about a segment (C11, #277): stored beside the segment's turns,
   * never one of them. LoCoMo's {@code observation} facts; LongMemEval-S's {@code has_answer}
   * turns.
   */
  record Claim(String id, String subject, String predicate, String text, Instant at) {
    Claim {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(subject, "subject");
      Objects.requireNonNull(predicate, "predicate");
      Objects.requireNonNull(text, "text");
      Objects.requireNonNull(at, "at");
    }
  }

  /**
   * One question's haystack: its turns, its gold answer strings, when it was asked, and the claims
   * the dataset states about it (empty when it states none).
   */
  record Case(
      String id,
      String group,
      List<Turn> turns,
      List<String> answers,
      Instant askedAt,
      List<Claim> claims) {
    Case {
      turns = List.copyOf(turns);
      answers = List.copyOf(answers);
      Objects.requireNonNull(askedAt, "askedAt");
      claims = List.copyOf(claims);
    }

    Case(String id, String group, List<Turn> turns, List<String> answers, Instant askedAt) {
      this(id, group, turns, answers, askedAt, List.of());
    }
  }

  /** What a summariser did during one arm: calls and characters in and out. */
  static final class Metered implements Summarizer {
    private final Summarizer delegate;
    final AtomicLong calls = new AtomicLong();
    final AtomicLong charsIn = new AtomicLong();
    final AtomicLong charsOut = new AtomicLong();

    Metered(Summarizer delegate) {
      this.delegate = delegate;
    }

    @Override
    public String summarize(List<String> texts, String instruction) {
      calls.incrementAndGet();
      texts.forEach(t -> charsIn.addAndGet(t.length()));
      var out = delegate.summarize(texts, instruction);
      if (out != null) {
        charsOut.addAndGet(out.length());
      }
      return out;
    }
  }

  /** The verbatim summariser: joins its sources, so it keeps everything by construction. */
  static final Summarizer VERBATIM = (texts, instruction) -> String.join("\n", texts);

  /** Dimension of {@link #BAG_OF_WORDS}, the claims arms' probe vectors. */
  static final int CLAIMS_DIMENSION = 256;

  /**
   * A deterministic bag-of-words hashing embedder for the claims arms (C11): each lower-cased word
   * adds one to the slot its hash names, then the vector is normalised. The probe recall is hybrid,
   * so BM25 carries most of it; this keeps the semantic half from being a single-slot constant.
   */
  static final Function<String, float[]> BAG_OF_WORDS =
      text -> {
        var vector = new float[CLAIMS_DIMENSION];
        for (var word : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
          if (!word.isEmpty()) {
            vector[Math.floorMod(word.hashCode(), CLAIMS_DIMENSION)] += 1f;
          }
        }
        var norm = 0.0;
        for (var v : vector) {
          norm += v * v;
        }
        if (norm == 0) {
          vector[0] = 1f;
          return vector;
        }
        var scale = (float) (1 / Math.sqrt(norm));
        for (var i = 0; i < vector.length; i++) {
          vector[i] *= scale;
        }
        return vector;
      };

  /** A deterministic embedder: the pass needs vectors, the measurement does not read them. */
  static final Function<String, float[]> HASHING =
      text -> {
        var vector = new float[DIMENSION];
        vector[Math.floorMod(text.hashCode(), DIMENSION)] = 1f;
        return vector;
      };

  // --- datasets ------------------------------------------------------------

  /**
   * LongMemEval-S: one case per question, turns and times through the harness's own loader, the
   * gold answer from the file's {@code answer} field. Abstention questions ({@code _abs}) carry no
   * fact to survive and are skipped; the count is reported.
   */
  static List<Case> longMemEval(Path file, int limit) throws IOException {
    var answers = new LinkedHashMap<String, String>();
    var types = new LinkedHashMap<String, String>();
    for (var question : new ObjectMapper().readTree(file.toFile())) {
      answers.put(question.path("question_id").asText(), question.path("answer").asText());
      types.put(question.path("question_id").asText(), question.path("question_type").asText());
    }
    var set = LongMemEvalEvalSet.load(file, Integer.MAX_VALUE, null);
    var cases = new ArrayList<Case>();
    for (var query : set.queries()) {
      if (query.id().endsWith("_abs") || !answers.containsKey(query.id())) {
        continue;
      }
      var turns = new ArrayList<Turn>();
      for (var entry : query.documents().entrySet()) {
        var at = query.documentTimes().getOrDefault(entry.getKey(), query.askedAt());
        turns.add(new Turn(entry.getKey(), entry.getValue(), at));
      }
      turns.sort(java.util.Comparator.comparing(Turn::at));
      // C11: the turns the dataset flags as holding the answer, each stored again as a claim
      // beside its turn. LongMemEval-S publishes no atomic facts; these stand in for them.
      var claims = new ArrayList<Claim>();
      for (var id : query.relevant()) {
        var text = query.documents().get(id);
        if (text == null) {
          continue;
        }
        var colon = text.indexOf(':');
        claims.add(
            new Claim(
                "claim-" + id,
                colon > 0 ? text.substring(0, colon) : "unknown",
                "evidence",
                text,
                query.documentTimes().getOrDefault(id, query.askedAt())));
      }
      cases.add(
          new Case(
              query.id(),
              types.getOrDefault(query.id(), "unknown"),
              turns,
              List.of(answers.get(query.id())),
              query.askedAt(),
              claims));
      if (cases.size() >= limit) {
        break;
      }
    }
    return cases;
  }

  /**
   * LoCoMo-10: one case per conversation, every dialogue turn as {@code speaker: text}, the answers
   * of every question except category 5 (adversarial, no answer). Turn times are synthetic and
   * monotone (session index in days, turn index in minutes): the pass orders by them and nothing
   * here depends on calendar time.
   */
  static List<Case> locomo(Path file, int limit) throws IOException {
    var root = new ObjectMapper().readTree(file.toFile());
    var cases = new ArrayList<Case>();
    var epoch = Instant.parse("2000-01-01T00:00:00Z");
    for (var sample : root) {
      var conversation = sample.path("conversation");
      var turns = new ArrayList<Turn>();
      var claims = new ArrayList<Claim>();
      for (var session = 1; conversation.has("session_" + session); session++) {
        var i = 0;
        for (var turn : conversation.path("session_" + session)) {
          turns.add(
              new Turn(
                  turn.path("dia_id").asText("s" + session + "-" + i),
                  turn.path("speaker").asText() + ": " + turn.path("text").asText(),
                  epoch.plus(Duration.ofDays(session)).plus(Duration.ofMinutes(i))));
          i++;
        }
        // C11: the dataset's own observations for this session, each a claim filed under the
        // speaker it names, dated at the end of the session.
        var sessionEnd = epoch.plus(Duration.ofDays(session)).plus(Duration.ofMinutes(i));
        var observations =
            sample.path("observation").path("session_" + session + "_observation").properties();
        for (var bySpeaker : observations) {
          var n = 0;
          for (var fact : bySpeaker.getValue()) {
            claims.add(
                new Claim(
                    "obs-" + session + "-" + bySpeaker.getKey() + "-" + n++,
                    bySpeaker.getKey(),
                    "observation",
                    fact.path(0).asText(),
                    sessionEnd));
          }
        }
      }
      var answers = new ArrayList<String>();
      for (var qa : sample.path("qa")) {
        if (qa.path("category").asInt() == 5 || !qa.has("answer")) {
          continue;
        }
        answers.add(qa.path("answer").asText());
      }
      var askedAt = turns.isEmpty() ? epoch : turns.getLast().at().plus(Duration.ofDays(1));
      cases.add(
          new Case(
              sample.path("sample_id").asText("sample-" + cases.size()),
              "locomo",
              turns,
              answers,
              askedAt,
              claims));
      if (cases.size() >= limit) {
        break;
      }
    }
    return cases;
  }

  // --- case selection --------------------------------------------------------

  /**
   * The cases a run measures: an explicit id list (in the order given; a missing id is an error),
   * or a stratified sample {@code n:seed}, or all of them. Only one of the two properties may be
   * set.
   */
  static List<Case> select(List<Case> cases, String caseIds, String sample) {
    if (caseIds != null && !caseIds.isBlank() && sample != null && !sample.isBlank()) {
      throw new IllegalArgumentException("set caseIds or sample, not both");
    }
    if (caseIds != null && !caseIds.isBlank()) {
      var byId = new LinkedHashMap<String, Case>();
      cases.forEach(c -> byId.put(c.id(), c));
      var selected = new ArrayList<Case>();
      for (var id : caseIds.split(",")) {
        var c = byId.get(id.trim());
        if (c == null) {
          throw new IllegalArgumentException("unknown case id " + id.trim());
        }
        selected.add(c);
      }
      return selected;
    }
    if (sample != null && !sample.isBlank()) {
      var parts = sample.split(":");
      if (parts.length != 2) {
        throw new IllegalArgumentException("sample must be n:seed, got " + sample);
      }
      return stratifiedSample(
          cases, Integer.parseInt(parts[0].trim()), Long.parseLong(parts[1].trim()));
    }
    return cases;
  }

  /**
   * A deterministic sample of {@code n} cases stratified by {@link Case#group()}: each group's
   * share is proportional to its size (largest remainder), every group with members gets at least
   * one when {@code n} allows, and the cases within a group are taken in the order of a {@link
   * Random} shuffle seeded with {@code seed} over the group's ids sorted. The same inputs always
   * give the same ids in the same order, so a record can name the sample by {@code n:seed} alone.
   */
  static List<Case> stratifiedSample(List<Case> cases, int n, long seed) {
    if (n < 1) {
      throw new IllegalArgumentException("sample size must be positive: " + n);
    }
    if (n >= cases.size()) {
      return cases;
    }
    var groups = new TreeMap<String, List<Case>>();
    for (var c : cases) {
      groups.computeIfAbsent(c.group(), k -> new ArrayList<>()).add(c);
    }
    // Proportional allocation by largest remainder, then a floor of one per group while n allows.
    var quota = new LinkedHashMap<String, Integer>();
    var remainder = new LinkedHashMap<String, Double>();
    var allocated = 0;
    for (var e : groups.entrySet()) {
      var exact = n * (double) e.getValue().size() / cases.size();
      var floor = (int) Math.floor(exact);
      quota.put(e.getKey(), floor);
      remainder.put(e.getKey(), exact - floor);
      allocated += floor;
    }
    var byRemainder = new ArrayList<>(remainder.keySet());
    byRemainder.sort((a, b) -> Double.compare(remainder.get(b), remainder.get(a)));
    for (var g : byRemainder) {
      if (allocated >= n) {
        break;
      }
      quota.merge(g, 1, Integer::sum);
      allocated++;
    }
    if (n >= groups.size()) {
      for (var g : groups.keySet()) {
        if (quota.get(g) == 0) {
          var donor =
              quota.entrySet().stream()
                  .filter(e -> e.getValue() > 1)
                  .max(Map.Entry.comparingByValue())
                  .orElseThrow()
                  .getKey();
          quota.merge(donor, -1, Integer::sum);
          quota.put(g, 1);
        }
      }
    }
    var selected = new ArrayList<Case>();
    for (var e : groups.entrySet()) {
      var ids = new ArrayList<>(e.getValue().stream().map(Case::id).sorted().toList());
      Collections.shuffle(ids, new Random(seed ^ e.getKey().hashCode()));
      var want = quota.get(e.getKey());
      var byId = new LinkedHashMap<String, Case>();
      e.getValue().forEach(c -> byId.put(c.id(), c));
      for (var id : ids.subList(0, Math.min(want, ids.size()))) {
        selected.add(byId.get(id));
      }
    }
    return selected;
  }

  // --- the pass and the score ------------------------------------------------

  /** One arm over one case: what stays current afterwards, as text, and the summariser's meter. */
  record Outcome(
      String rawText, String aliveText, long calls, long charsIn, long charsOut, int summaries) {}

  static Outcome run(String arm, Case c, Summarizer summarizer, int wmTokens) {
    var metered = new Metered(arm.equals("extractive") ? VERBATIM : summarizer);
    var scope = MemoryScope.of("bench", c.id());
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(DIMENSION),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
      var raw = new StringBuilder();
      c.turns().forEach(turn -> raw.append(turn.text()).append('\n'));
      if (arm.equals("wm")) {
        return workingMemory(store, scope, c, metered, wmTokens, raw.toString());
      }
      for (var turn : c.turns()) {
        store.remember(
            MemoryRecord.create(
                turn.id(),
                scope,
                TYPE,
                turn.text(),
                Map.of(WriteAuthority.KEY, WriteAuthority.HUMAN.name()),
                turn.at()),
            HASHING.apply(turn.text()));
      }
      var fanIn = arm.startsWith("fanin:") ? Integer.parseInt(arm.substring("fanin:".length())) : 0;
      var stats =
          new Compaction("survival-bench")
              .consolidateOlderThan(
                  store, scope, TYPE, Duration.ZERO, 2, metered, HASHING, c.askedAt(), fanIn);
      var alive = new StringBuilder();
      var after = c.askedAt().plusSeconds(1);
      for (var record : store.records(scope)) {
        if (record.validity().isValidAt(after)) {
          alive.append(record.content()).append('\n');
        }
      }
      return new Outcome(
          raw.toString(),
          alive.toString(),
          metered.calls.get(),
          metered.charsIn.get(),
          metered.charsOut.get(),
          stats.summariesWritten());
    }
  }

  private static Outcome workingMemory(
      MemoryStore store, MemoryScope scope, Case c, Metered metered, int wmTokens, String raw) {
    var sessions = new WorkingMemorySessions(new InMemoryDocumentStore(), store);
    // Working memory is per session: the case is one conversation, so one session id.
    var session = scope.withSession("survival");
    var start = c.turns().isEmpty() ? c.askedAt() : c.turns().getFirst().at();
    // The record's own constructor: a session that never expires across a haystack that spans
    // months, and a budget small enough that compaction fires while turns still arrive.
    sessions.save(
        new WorkingMemory(
            session,
            List.of(),
            Optional.empty(),
            List.of(),
            Map.of(),
            wmTokens,
            Duration.ofDays(36500),
            start,
            start));
    var compactions = 0;
    for (var turn : c.turns()) {
      var appended =
          sessions.append(
              session,
              MemoryMessage.user(turn.text(), turn.at()),
              turn.at(),
              com.integrallis.memory.api.provenance.Trust.REPORTED);
      // Compaction folds only turns extraction has consumed (#296, #349); in the served pipeline
      // extraction runs before compaction, so every turn appended so far counts as consumed here.
      sessions.save(appended.withMessagesPersisted(turn.at()));
      if (sessions.compact(session, metered, 4, turn.at()) > 0) {
        compactions++;
      }
    }
    var memory = sessions.get(session, c.askedAt()).orElseThrow();
    var alive = new StringBuilder();
    memory.summary().ifPresent(s -> alive.append(s).append('\n'));
    // contextMessages(), not messages(): what a reader of the session would be handed (#296).
    for (var message : memory.contextMessages()) {
      alive.append(message.content()).append('\n');
    }
    return new Outcome(
        raw,
        alive.toString(),
        metered.calls.get(),
        metered.charsIn.get(),
        metered.charsOut.get(),
        compactions);
  }

  static String normalize(String text) {
    return text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
  }

  /** The answers of a case contained in {@code text}, after normalisation. */
  static List<String> contained(Case c, String text) {
    var haystack = normalize(text);
    var found = new ArrayList<String>();
    for (var answer : c.answers()) {
      var needle = normalize(answer);
      if (!needle.isEmpty() && haystack.contains(needle)) {
        found.add(answer);
      }
    }
    return found;
  }

  /**
   * How many answers survived: an answer counts only if the raw haystack held it verbatim to begin
   * with. The first pilot (2026-11-25, verbatim summariser, ten LongMemEval-S cases) found 2 of 10
   * dataset answers absent from their own turns as strings, so containment cannot score them in any
   * arm; they are reported as unmeasurable, not as lost, and the extractive control is 100 % of the
   * measurable answers by construction.
   */
  record Scored(int measurable, int survived) {}

  static Scored score(Case c, String rawText, String aliveText) {
    var measurable = contained(c, rawText);
    var alive = normalize(aliveText);
    var survived = 0;
    for (var answer : measurable) {
      if (alive.contains(normalize(answer))) {
        survived++;
      }
    }
    return new Scored(measurable.size(), survived);
  }

  /**
   * Convenience for the tests: survival over the case's answers as if every one were measurable.
   */
  static int survived(Case c, String aliveText) {
    return contained(c, aliveText).size();
  }

  /** One arm over one dataset, with per-group breakdown. */
  record Cell(
      String dataset,
      String arm,
      int cases,
      int answers,
      int measurable,
      int survived,
      int casesAllSurvived,
      long calls,
      long charsIn,
      long charsOut,
      int summaries,
      double seconds,
      Map<String, int[]> byGroup) {
    double survival() {
      return measurable == 0 ? Double.NaN : (double) survived / measurable;
    }

    int unmeasurable() {
      return answers - measurable;
    }
  }

  static Cell measure(
      String dataset, String arm, List<Case> cases, Summarizer summarizer, int wmTokens) {
    var t0 = System.nanoTime();
    var answers = 0;
    var measurable = 0;
    var survived = 0;
    var allSurvived = 0;
    long calls = 0;
    long charsIn = 0;
    long charsOut = 0;
    var summaries = 0;
    var byGroup = new TreeMap<String, int[]>();
    for (var c : cases) {
      checkDeadline();
      var outcome = run(arm, c, summarizer, wmTokens);
      var scored = score(c, outcome.rawText(), outcome.aliveText());
      var kept = scored.survived();
      answers += c.answers().size();
      measurable += scored.measurable();
      survived += kept;
      if (scored.measurable() > 0 && kept == scored.measurable()) {
        allSurvived++;
      }
      calls += outcome.calls();
      charsIn += outcome.charsIn();
      charsOut += outcome.charsOut();
      summaries += outcome.summaries();
      var g = byGroup.computeIfAbsent(c.group(), k -> new int[2]);
      g[0] += scored.measurable();
      g[1] += kept;
    }
    return new Cell(
        dataset,
        arm,
        cases.size(),
        answers,
        measurable,
        survived,
        allSurvived,
        calls,
        charsIn,
        charsOut,
        summaries,
        (System.nanoTime() - t0) / 1e9,
        byGroup);
  }

  // --- C11 (#277): claims beside the episodes ------------------------------------

  /**
   * The run's wall-time stop rule ({@code memory.bench.survival.wallSeconds}): checked before every
   * case, so a run past its limit stops between cases and writes no result. Unset, no limit.
   */
  static volatile long deadlineNanos = Long.MAX_VALUE;

  /** Thrown when the stop rule ends a run; the run writes no result. */
  static final class StopRuleReached extends RuntimeException {
    StopRuleReached(String message) {
      super(message);
    }
  }

  static void checkDeadline() {
    if (System.nanoTime() - deadlineNanos > 0) {
      throw new StopRuleReached("wall-time stop rule reached; no result written");
    }
  }

  /** How many hits the claims probe reads: a claim is retrievable when its id is among them. */
  static final int CLAIMS_PROBE_K = 10;

  /** One claims arm over one dataset (C11). */
  record ClaimCell(
      String dataset,
      String arm,
      int cases,
      int claims,
      int current,
      int retrievableBefore,
      int retrievableAfter,
      int lostToPass,
      int summariesCitingClaims,
      int episodesFolded,
      int summaries,
      double seconds,
      int invalidated,
      int notYetValid,
      int casesReadLater,
      int offered,
      int casesPassedLater) {}

  /**
   * Where the claims arms read validity and run the "after" probe ({@code
   * memory.bench.survival.readAt}). {@code question} (the default, #605's record) reads one second
   * after the question time; {@code latest-event} (#277's follow-up record) reads one second after
   * the latest of the case's question, turns and claims, so a claim a dataset dates after its
   * question is in scope. Where the pass and the "before" probe run is {@link PassAt}.
   */
  enum ReadAt {
    QUESTION("question"),
    LATEST_EVENT("latest-event");

    final String id;

    ReadAt(String id) {
      this.id = id;
    }

    static ReadAt parse(String value) {
      if (value == null) {
        return QUESTION;
      }
      for (var r : values()) {
        if (r.id.equals(value)) {
          return r;
        }
      }
      throw new IllegalArgumentException(
          "memory.bench.survival.readAt must be question or latest-event, not " + value);
    }

    /** The instant validity is read at, and the "after" probe runs at, for {@code c}. */
    Instant readInstant(Case c) {
      var latest = c.askedAt();
      if (this == LATEST_EVENT) {
        for (var turn : c.turns()) {
          latest = turn.at().isAfter(latest) ? turn.at() : latest;
        }
        for (var claim : c.claims()) {
          latest = claim.at().isAfter(latest) ? claim.at() : latest;
        }
      }
      return latest.plusSeconds(1);
    }
  }

  /**
   * Where the claims arms run the consolidation pass and the "before" probe ({@code
   * memory.bench.survival.passAt}). {@code question} (the default, #605's and #620's records) runs
   * them at the question time, so a claim dated after the question is newer than the zero-day
   * cutoff and never offered to the fold. {@code latest-event} (#277's second follow-up record)
   * runs them at {@link ReadAt#LATEST_EVENT}'s instant, the latest of the case's question, turns
   * and claims plus one second, so every claim is offered. It requires {@code readAt=latest-event}:
   * validity read before the pass would not measure it.
   */
  enum PassAt {
    QUESTION("question"),
    LATEST_EVENT("latest-event");

    final String id;

    PassAt(String id) {
      this.id = id;
    }

    static PassAt parse(String value) {
      if (value == null) {
        return QUESTION;
      }
      for (var p : values()) {
        if (p.id.equals(value)) {
          return p;
        }
      }
      throw new IllegalArgumentException(
          "memory.bench.survival.passAt must be question or latest-event, not " + value);
    }

    /** The instant the pass and the "before" probe run at for {@code c}. */
    Instant passInstant(Case c) {
      return this == LATEST_EVENT ? ReadAt.LATEST_EVENT.readInstant(c) : c.askedAt();
    }

    /** Refuses a pairing whose validity read comes before the pass. */
    void requireReadAfterPass(ReadAt readAt) {
      if (this == LATEST_EVENT && readAt != ReadAt.LATEST_EVENT) {
        throw new IllegalArgumentException(
            "memory.bench.survival.passAt=latest-event requires readAt=latest-event, not "
                + readAt.id
                + ": validity read before the pass would not measure it");
      }
    }
  }

  /**
   * Per case, what {@link #runClaims} counted; summed into a {@link ClaimCell}. {@code invalidated}
   * counts claims whose record carries any invalidation after the pass; {@code notYetValid} counts
   * claims dated after the instant validity is read at (added after the C11 run as a diagnostic: a
   * dataset can date evidence after its question).
   */
  record ClaimOutcome(
      int claims,
      int current,
      int retrievableBefore,
      int retrievableAfter,
      int lostToPass,
      int summariesCitingClaims,
      int episodesFolded,
      int summaries,
      int invalidated,
      int notYetValid,
      int readLater,
      int offered,
      int passedLater) {}

  /**
   * The claims arms: how a claim is stored beside the segment's episodic turns. {@code claims}
   * stores it as extraction does ({@code semantic}, with subject, predicate and object); {@code
   * claims:spo-episodic} as an episode carrying claim metadata; {@code claims:bare-episodic} as a
   * plain episode, the sensitivity control the pass is expected to fold.
   */
  static boolean isClaimsArm(String arm) {
    return arm.equals("claims") || arm.startsWith("claims:");
  }

  static ClaimCell measureClaims(String dataset, String arm, List<Case> cases) {
    return measureClaims(dataset, arm, cases, ReadAt.QUESTION);
  }

  static ClaimCell measureClaims(String dataset, String arm, List<Case> cases, ReadAt readAt) {
    return measureClaims(dataset, arm, cases, readAt, PassAt.QUESTION);
  }

  static ClaimCell measureClaims(
      String dataset, String arm, List<Case> cases, ReadAt readAt, PassAt passAt) {
    passAt.requireReadAfterPass(readAt);
    if (!List.of("claims", "claims:spo-episodic", "claims:bare-episodic").contains(arm)) {
      throw new IllegalArgumentException("unknown claims arm " + arm);
    }
    var t0 = System.nanoTime();
    var sum = new int[13];
    for (var c : cases) {
      checkDeadline();
      var o = runClaims(arm, c, readAt, passAt);
      sum[0] += o.claims();
      sum[1] += o.current();
      sum[2] += o.retrievableBefore();
      sum[3] += o.retrievableAfter();
      sum[4] += o.lostToPass();
      sum[5] += o.summariesCitingClaims();
      sum[6] += o.episodesFolded();
      sum[7] += o.summaries();
      sum[8] += o.invalidated();
      sum[9] += o.notYetValid();
      sum[10] += o.readLater();
      sum[11] += o.offered();
      sum[12] += o.passedLater();
    }
    return new ClaimCell(
        dataset,
        arm,
        cases.size(),
        sum[0],
        sum[1],
        sum[2],
        sum[3],
        sum[4],
        sum[5],
        sum[6],
        sum[7],
        (System.nanoTime() - t0) / 1e9,
        sum[8],
        sum[9],
        sum[10],
        sum[11],
        sum[12]);
  }

  /**
   * One claims arm over one case: turns stored as episodes, the case's claims stored as {@code arm}
   * says, a hybrid recall of each claim's own text before the pass (access write-back off, so the
   * probe changes nothing), the shipped consolidation pass over {@code episodic} with the verbatim
   * summariser and unbounded fan-in, then the same probe and each claim's validity afterwards.
   */
  static ClaimOutcome runClaims(String arm, Case c) {
    return runClaims(arm, c, ReadAt.QUESTION);
  }

  static ClaimOutcome runClaims(String arm, Case c, ReadAt readAt) {
    return runClaims(arm, c, readAt, PassAt.QUESTION);
  }

  static ClaimOutcome runClaims(String arm, Case c, ReadAt readAt, PassAt passAt) {
    passAt.requireReadAfterPass(readAt);
    var scope = MemoryScope.of("bench", c.id());
    var human = Map.of(WriteAuthority.KEY, WriteAuthority.HUMAN.name());
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(CLAIMS_DIMENSION),
            new Bm25TextIndex(),
            RetrievalSettings.defaults().hybrid())) {
      for (var turn : c.turns()) {
        store.remember(
            MemoryRecord.create(turn.id(), scope, TYPE, turn.text(), human, turn.at()),
            BAG_OF_WORDS.apply(turn.text()));
      }
      var claimIds = new java.util.HashSet<String>();
      for (var claim : c.claims()) {
        var metadata = new LinkedHashMap<String, String>(human);
        var type = TYPE;
        switch (arm) {
          case "claims" -> {
            type = MemoryType.SEMANTIC.id();
            putClaim(metadata, claim);
          }
          case "claims:spo-episodic" -> putClaim(metadata, claim);
          case "claims:bare-episodic" -> {}
          default -> throw new IllegalArgumentException("unknown claims arm " + arm);
        }
        store.remember(
            MemoryRecord.create(claim.id(), scope, type, claim.text(), metadata, claim.at()),
            BAG_OF_WORDS.apply(claim.text()));
        claimIds.add(claim.id());
      }
      var now = passAt.passInstant(c);
      var after = readAt.readInstant(c);
      // Offered to the fold: recorded before the pass's zero-day cutoff, read from the store.
      var offered = 0;
      for (var claim : c.claims()) {
        if (store
            .get(scope, claim.id())
            .map(r -> r.validity().recordedAt().isBefore(now))
            .orElse(false)) {
          offered++;
        }
      }
      var before = probe(store, scope, c.claims(), now);
      var stats =
          new Compaction("survival-bench")
              .consolidateOlderThan(
                  store, scope, TYPE, Duration.ZERO, 2, VERBATIM, BAG_OF_WORDS, now, 0);
      var afterHits = probe(store, scope, c.claims(), after);
      var current = 0;
      var invalidated = 0;
      var notYetValid = 0;
      for (var claim : c.claims()) {
        var record = store.get(scope, claim.id());
        if (record.map(r -> r.validity().isValidAt(after)).orElse(false)) {
          current++;
        }
        if (record.map(r -> !r.validity().invalidations().isEmpty()).orElse(false)) {
          invalidated++;
        }
        if (claim.at().isAfter(after)) {
          notYetValid++;
        }
      }
      var lost = 0;
      for (var id : before) {
        if (!afterHits.contains(id)) {
          lost++;
        }
      }
      var citing = 0;
      for (var record : store.records(scope)) {
        var from = record.metadata().get(Derivation.DERIVED_FROM_KEY);
        if (from != null && java.util.Arrays.stream(from.split(",")).anyMatch(claimIds::contains)) {
          citing++;
        }
      }
      return new ClaimOutcome(
          c.claims().size(),
          current,
          before.size(),
          afterHits.size(),
          lost,
          citing,
          stats.consolidated(),
          stats.summariesWritten(),
          invalidated,
          notYetValid,
          after.isAfter(c.askedAt().plusSeconds(1)) ? 1 : 0,
          offered,
          // Moved by a later event, as readLater counts; latest-event alone adds one second.
          now.isAfter(c.askedAt().plusSeconds(1)) ? 1 : 0);
    }
  }

  private static void putClaim(Map<String, String> metadata, Claim claim) {
    metadata.put(ClaimGraph.SUBJECT_KEY, claim.subject());
    metadata.put(ClaimGraph.PREDICATE_KEY, claim.predicate());
    metadata.put(ClaimGraph.OBJECT_KEY, claim.text());
  }

  /**
   * The ids of the claims a hybrid recall of their own text finds in its top {@link
   * #CLAIMS_PROBE_K}.
   */
  private static java.util.Set<String> probe(
      MemoryStore store, MemoryScope scope, List<Claim> claims, Instant at) {
    var found = new java.util.HashSet<String>();
    for (var claim : claims) {
      var hits =
          store.recall(
              scope,
              claim.text(),
              BAG_OF_WORDS.apply(claim.text()),
              CLAIMS_PROBE_K,
              MemoryFilter.any(),
              at,
              false);
      if (hits.stream().anyMatch(h -> h.id().equals(claim.id()))) {
        found.add(claim.id());
      }
    }
    return found;
  }

  static Map<String, Object> describe(ClaimCell cell) {
    var m = new LinkedHashMap<String, Object>();
    m.put("dataset", cell.dataset());
    m.put("arm", cell.arm());
    m.put("cases", cell.cases());
    m.put("claims", cell.claims());
    m.put("current", cell.current());
    m.put("retrievableBefore", cell.retrievableBefore());
    m.put("retrievableAfter", cell.retrievableAfter());
    m.put("lostToPass", cell.lostToPass());
    m.put("summariesCitingClaims", cell.summariesCitingClaims());
    m.put("episodesFolded", cell.episodesFolded());
    m.put("summaries", cell.summaries());
    m.put("seconds", Math.round(cell.seconds() * 10) / 10.0);
    m.put("invalidated", cell.invalidated());
    m.put("notYetValid", cell.notYetValid());
    m.put("casesReadLater", cell.casesReadLater());
    m.put("offered", cell.offered());
    m.put("casesPassedLater", cell.casesPassedLater());
    return m;
  }

  static String line(ClaimCell cell) {
    return String.format(
        "%-14s %-22s cases=%d claims=%d current=%d retrievable=%d->%d lost=%d citing=%d folded=%d summaries=%d invalidated=%d notYetValid=%d readLater=%d offered=%d passedLater=%d %.1fs",
        cell.dataset(),
        cell.arm(),
        cell.cases(),
        cell.claims(),
        cell.current(),
        cell.retrievableBefore(),
        cell.retrievableAfter(),
        cell.lostToPass(),
        cell.summariesCitingClaims(),
        cell.episodesFolded(),
        cell.summaries(),
        cell.invalidated(),
        cell.notYetValid(),
        cell.casesReadLater(),
        cell.offered(),
        cell.casesPassedLater(),
        cell.seconds());
  }

  // --- the run ---------------------------------------------------------------

  /**
   * {@code main <datasets dir> <result.json> [summary.md]}; properties {@code
   * memory.bench.survival.arms} (comma list, default {@code extractive,consolidate,fanin:8,wm}),
   * {@code .limit} (cases per dataset, default all), {@code .datasets} ({@code
   * longmemeval-s,locomo}), {@code .summarizer} ({@code verbatim} or a ModelJars coordinate;
   * default the server's local summariser default), {@code .wmTokens} (default 1500), {@code
   * .caseIds} (comma list of ids to run, in that order) or {@code .sample} ({@code n:seed}, a
   * deterministic stratified sample by question type; the chosen ids are written to the result),
   * {@code .protocol} (the record the result names), {@code .wallSeconds} (a stop rule: past it the
   * run stops between cases, exits non-zero and writes no result). The arms {@code claims}, {@code
   * claims:spo-episodic} and {@code claims:bare-episodic} (C11, #277) measure the dataset's claims
   * instead of its answers and are written under {@code claimCells}; a run of only those arms uses
   * the verbatim summariser and loads no model; {@code .readAt} ({@code question} or {@code
   * latest-event}, see {@link ReadAt}) sets where they read validity, and {@code .passAt} (the same
   * values, see {@link PassAt}) where they run the pass.
   */
  public static void main(String[] args) throws IOException {
    var wallSeconds = Long.getLong("memory.bench.survival.wallSeconds", 0L);
    if (wallSeconds > 0) {
      deadlineNanos = System.nanoTime() + wallSeconds * 1_000_000_000L;
    }
    var datasetsDir = Path.of(args[0]);
    var out = Path.of(args[1]);
    var arms =
        List.of(
            System.getProperty("memory.bench.survival.arms", "extractive,consolidate,fanin:8,wm")
                .split(","));
    var limit = Integer.getInteger("memory.bench.survival.limit", Integer.MAX_VALUE);
    var names =
        List.of(
            System.getProperty("memory.bench.survival.datasets", "longmemeval-s,locomo")
                .split(","));
    var which =
        System.getProperty(
            "memory.bench.survival.summarizer",
            com.integrallis.memory.server.StageModels.DEFAULT_SUMMARIZER);
    var wmTokens = Integer.getInteger("memory.bench.survival.wmTokens", 1500);
    var caseIds = System.getProperty("memory.bench.survival.caseIds");
    var sample = System.getProperty("memory.bench.survival.sample");
    var readAt = ReadAt.parse(System.getProperty("memory.bench.survival.readAt"));
    var passAt = PassAt.parse(System.getProperty("memory.bench.survival.passAt"));
    passAt.requireReadAfterPass(readAt);
    var datasets = new LinkedHashMap<String, List<Case>>();
    for (var name : names) {
      var loaded =
          switch (name) {
            case "longmemeval-s" ->
                longMemEval(datasetsDir.resolve("cache/longmemeval-s.json"), limit);
            case "locomo" -> locomo(datasetsDir.resolve("cache/locomo10.json"), limit);
            default -> throw new IllegalArgumentException("unknown dataset " + name);
          };
      datasets.put(name, select(loaded, caseIds, sample));
    }
    var result = new LinkedHashMap<String, Object>();
    result.put(
        "protocol",
        System.getProperty(
            "memory.bench.survival.protocol",
            "benchmark-results/2026-11-25-c6-summary-survival/README.md"));
    result.put("summarizer", which);
    result.put("wmTokens", wmTokens);
    result.put("arms", arms);
    if (sample != null && !sample.isBlank()) {
      result.put("sample", sample);
    }
    var selectedIds = new LinkedHashMap<String, List<String>>();
    datasets.forEach((d, cs) -> selectedIds.put(d, cs.stream().map(Case::id).toList()));
    result.put("caseIds", selectedIds);
    var cells = new ArrayList<Map<String, Object>>();
    var claimCells = new ArrayList<Map<String, Object>>();
    Optional<AutoCloseable> closeable = Optional.empty();
    Summarizer summarizer;
    if (arms.stream().allMatch(arm -> isClaimsArm(arm.trim()))) {
      // C11: the claims arms run the verbatim summariser whatever .summarizer says; no model loads.
      summarizer = VERBATIM;
      result.put("summarizer", "verbatim");
    } else if (which.equals("verbatim")) {
      summarizer = VERBATIM;
    } else {
      var model =
          com.integrallis.memory.inference.LocalChatModel.open(
              which, 1, org.modeljars.ModelLoadOptions.UNBOUNDED_CONTEXT);
      var local = new com.integrallis.memory.server.consolidation.LocalSummarizer(model);
      summarizer = local;
      closeable = Optional.of(local);
      result.put("summarizerRoute", local.route());
    }
    try {
      for (var dataset : datasets.entrySet()) {
        for (var arm : arms) {
          if (isClaimsArm(arm.trim())) {
            var cell =
                measureClaims(dataset.getKey(), arm.trim(), dataset.getValue(), readAt, passAt);
            claimCells.add(describe(cell));
            System.out.println(line(cell));
            continue;
          }
          var cell =
              measure(dataset.getKey(), arm.trim(), dataset.getValue(), summarizer, wmTokens);
          cells.add(describe(cell));
          System.out.println(line(cell));
        }
      }
    } finally {
      if (closeable.isPresent()) {
        try {
          closeable.get().close();
        } catch (Exception ignored) {
          // the run's numbers are already in hand
        }
      }
    }
    result.put("cells", cells);
    if (!claimCells.isEmpty()) {
      result.put("claimsProbe", Map.of("k", CLAIMS_PROBE_K, "dimension", CLAIMS_DIMENSION));
      result.put("readAt", readAt.id);
      result.put("passAt", passAt.id);
      result.put("claimCells", claimCells);
    }
    Files.createDirectories(out.toAbsolutePath().getParent());
    Files.writeString(
        out,
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(result),
        StandardCharsets.UTF_8);
    if (args.length > 2) {
      Files.writeString(Path.of(args[2]), summary(result), StandardCharsets.UTF_8);
    }
    System.out.println("Done.");
  }

  static Map<String, Object> describe(Cell cell) {
    var m = new LinkedHashMap<String, Object>();
    m.put("dataset", cell.dataset());
    m.put("arm", cell.arm());
    m.put("cases", cell.cases());
    m.put("answers", cell.answers());
    m.put("measurable", cell.measurable());
    m.put("unmeasurable", cell.unmeasurable());
    m.put("survived", cell.survived());
    m.put(
        "survival",
        Double.isNaN(cell.survival()) ? null : Math.round(cell.survival() * 10000) / 10000.0);
    m.put("casesAllSurvived", cell.casesAllSurvived());
    m.put("summarizerCalls", cell.calls());
    m.put("charsIn", cell.charsIn());
    m.put("charsOut", cell.charsOut());
    m.put("summaries", cell.summaries());
    m.put("seconds", Math.round(cell.seconds() * 10) / 10.0);
    var groups = new LinkedHashMap<String, Object>();
    cell.byGroup().forEach((g, v) -> groups.put(g, Map.of("answers", v[0], "survived", v[1])));
    m.put("byGroup", groups);
    return m;
  }

  static String line(Cell cell) {
    return String.format(
        "%-14s %-14s cases=%d answers=%d measurable=%d survived=%d (%.4f) allSurvived=%d calls=%d in=%d out=%d summaries=%d %.1fs",
        cell.dataset(),
        cell.arm(),
        cell.cases(),
        cell.answers(),
        cell.measurable(),
        cell.survived(),
        cell.survival(),
        cell.casesAllSurvived(),
        cell.calls(),
        cell.charsIn(),
        cell.charsOut(),
        cell.summaries(),
        cell.seconds());
  }

  /** The table the record's README copies; generated, never typed. */
  @SuppressWarnings("unchecked")
  static String summary(Map<String, Object> result) {
    var sb =
        new StringBuilder(
            "# Summary survival (generated by SummarySurvivalSweep; do not edit)\n\n");
    sb.append("summarizer: ")
        .append(result.get("summarizer"))
        .append("; wmTokens: ")
        .append(result.get("wmTokens"))
        .append("\n\n");
    sb.append(
        "| dataset | arm | cases | answers | measurable | survived | survival | cases all survived | calls | chars in | chars out | summaries |\n|---|---|---|---|---|---|---|---|---|---|---|---|\n");
    for (var cell : (List<Map<String, Object>>) result.get("cells")) {
      sb.append("| ")
          .append(cell.get("dataset"))
          .append(" | ")
          .append(cell.get("arm"))
          .append(" | ")
          .append(cell.get("cases"))
          .append(" | ")
          .append(cell.get("answers"))
          .append(" | ")
          .append(cell.get("measurable"))
          .append(" | ")
          .append(cell.get("survived"))
          .append(" | ")
          .append(cell.get("survival"))
          .append(" | ")
          .append(cell.get("casesAllSurvived"))
          .append(" | ")
          .append(cell.get("summarizerCalls"))
          .append(" | ")
          .append(cell.get("charsIn"))
          .append(" | ")
          .append(cell.get("charsOut"))
          .append(" | ")
          .append(cell.get("summaries"))
          .append(" |\n");
    }
    return sb.toString();
  }
}
