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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.PredicateEquivalence;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.consolidation.PredicateConsolidation;
import com.integrallis.memory.core.consolidation.PredicateConsolidationPlan;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.Deliberation;
import com.integrallis.memory.core.dreaming.Dream;
import com.integrallis.memory.core.dreaming.DreamStage;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.core.dreaming.Transcript;
import com.integrallis.memory.core.graph.TrunkStrategy;
import com.integrallis.memory.core.types.AgentTypes;
import com.integrallis.memory.core.types.DecisionLog;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.FileErasureLedger;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #317: nothing derived from an erased segment's content survives the erasure, wherever the
 * derivation runs relative to it. The two windows that matter: between the erasure's write-ahead
 * step (its epoch is open) and its deletions, which covers {@code alsoErase}, the session sweep and
 * the tiers; and after an erasure that failed and stays BEGUN until the purge pass rolls it
 * forward. Every derivation entry point is run against the erased segment in each window, and once
 * the erasure is PURGED nothing derived from the erased content may exist: no record, proposal,
 * review item, session turn, journal line or byte on disk.
 *
 * <p>Read-time hiding is what holds this: once the epoch opens, nothing stamped below it is
 * readable in any store, so no derivation can read it. Each derived record is also stamped with the
 * lowest epoch of its sources, so one that read its sources before the epoch opened is itself below
 * the epoch.
 */
class ErasureWindowDerivationTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("chat-1");
  private static final Principal WHO = Principal.user("jordan", "acme");

  /** In every erased record, turn and staged memory, so a derivation that read one carries it. */
  private static final String MARKER = "Ravenmoor11";

  private static final Set<String> ERASED_IDS =
      Set.of("ep-1", "ep-2", "c-asia", "c-oceania", "staged-1");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          Gate.pauseIf(text);
          var random = new Random(text.hashCode());
          var vector = new float[8];
          for (int i = 0; i < vector.length; i++) {
            vector[i] = (float) random.nextGaussian();
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private static final Summarizer SUMMARIZER =
      (texts, instruction) -> {
        var summary = "SUMMARY: " + String.join(" | ", texts);
        Gate.pauseIf(summary);
        return summary;
      };

  /**
   * Pauses a derivation between reading erased content and writing what it derived, while the
   * erasure runs to completion on another thread: the post-deletion straddle. The embedder, the
   * summarizer and the dream stage pass through it with whatever text they handle; it pauses once,
   * at the first text carrying the marker, when armed.
   */
  static final class Gate {
    static volatile CountDownLatch entered;
    static volatile CountDownLatch release;

    static void pauseIf(String text) {
      var e = entered;
      var r = release;
      if (e != null && r != null && text.contains(MARKER)) {
        e.countDown();
        try {
          r.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    }

    static void arm() {
      release = new CountDownLatch(1);
      entered = new CountDownLatch(1);
    }

    static void disarm() {
      var r = release;
      entered = null;
      release = null;
      if (r != null) {
        r.countDown();
      }
    }
  }

  private static final PredicateEquivalence SIGNAL =
      PredicateEquivalence.fromVocabulary(
          PredicateVocabulary.of(
              Map.of(
                  "location", PredicateVocabulary.Term.of("location"),
                  "located-in", PredicateVocabulary.Term.of("location"))));

  @TempDir Path directory;

  private final MovableClock clock = new MovableClock();

  /** Where the derivation runs relative to the erasure. */
  enum Window {
    /** Inside {@code alsoErase}: the epoch is open, the deletions have not run. */
    WRITE_AHEAD,
    /** After an erasure that failed in {@code alsoErase} and stays BEGUN until the pass. */
    BEGUN,
    /**
     * Started before the erasure and paused between its reads and its write while the erasure runs
     * to completion, deletions included: the derivation writes after the deletion step.
     */
    POST_DELETION_STRADDLE
  }

  /** Every entry point that writes something derived from what it reads. */
  enum Derive {
    CONSOLIDATE {
      @Override
      void run(Fixture f) {
        f.memory.consolidate(JORDAN, MemoryType.EPISODIC.id(), Duration.ofDays(1), 2, SUMMARIZER);
      }
    },
    TRUNKS {
      @Override
      void run(Fixture f) {
        f.memory.rebuildTrunks(WHO, JORDAN, TrunkStrategy.fixed(3), 3, 40, f.clock.instant());
      }
    },
    DREAM {
      @Override
      void run(Fixture f) {
        f.memory.dream(WHO, JORDAN);
      }
    },
    REKEY {
      @Override
      void prepare(Fixture f) {
        f.plan = f.memory.engine().proposePredicateConsolidation(JORDAN, SIGNAL, "test");
        assertThat(f.plan.moves()).as("the plan moves an erased claim").isNotEmpty();
      }

      @Override
      void run(Fixture f) {
        f.memory
            .engine()
            .applyPredicateConsolidation(f.plan, "jordan", WriteAuthority.HUMAN, f.clock.instant());
      }
    },
    REVERT {
      @Override
      void prepare(Fixture f) {
        f.plan = f.memory.engine().proposePredicateConsolidation(JORDAN, SIGNAL, "test");
        f.memory
            .engine()
            .applyPredicateConsolidation(f.plan, "jordan", WriteAuthority.HUMAN, f.clock.instant());
      }

      @Override
      void run(Fixture f) {
        f.memory
            .engine()
            .revertPredicateConsolidation(
                JORDAN, f.plan.id(), "jordan", WriteAuthority.HUMAN, f.clock.instant());
      }
    },
    SUPERSEDE {
      @Override
      void run(Fixture f) {
        f.memory.supersede(
            WHO,
            JORDAN,
            "c-asia",
            null,
            MemoryRecord.create(
                "c-asia-v2",
                JORDAN,
                MemoryType.SEMANTIC.id(),
                "A replacement written by the caller",
                Map.of("subject", "bengaluru", "predicate", "location"),
                f.clock.instant()));
      }
    },
    DECISION {
      @Override
      void run(Fixture f) {
        f.memory.remember(
            WHO,
            MemoryRecord.create(
                "decision-1",
                JORDAN,
                AgentTypes.DECISION,
                "Decided: rotate the vault key",
                Map.of(
                    DecisionLog.RATIONALE_KEY,
                    "the holder is known",
                    Derivation.DERIVED_FROM_KEY,
                    "ep-1,c-asia",
                    "subject",
                    "vault",
                    "predicate",
                    "decision"),
                f.clock.instant()));
      }
    },
    INFERRED {
      @Override
      void run(Fixture f) {
        var engine = f.memory.engine();
        // As an inference does: the epoch first, then the read, then the write (#340).
        var readEpoch = engine.erasureEpoch(JORDAN);
        var source = engine.get(JORDAN, "ep-1");
        if (source.isEmpty()) {
          return; // nothing to infer from: the source is erased or hidden
        }
        var text = "inferred from: " + source.get().content();
        var embedding = EMBEDDER.embed(text);
        engine.queueInferred(
            MemoryRecord.create(
                "inferred-1",
                JORDAN,
                MemoryType.SEMANTIC.id(),
                text,
                Map.of(
                    "subject",
                    "inferred",
                    "predicate",
                    "note",
                    Derivation.DERIVED_FROM_KEY,
                    "ep-1",
                    WriteAuthority.KEY,
                    "AGENT"),
                f.clock.instant()),
            embedding,
            f.clock.instant(),
            readEpoch);
      }
    },
    SESSION_APPEND {
      @Override
      void run(Fixture f) {
        f.memory.append(WHO, SESSION, MemoryMessage.user("hello again", f.clock.instant()));
      }
    },
    SESSION_COMPACT {
      @Override
      void run(Fixture f) {
        f.memory.compactSession(WHO, SESSION, SUMMARIZER, 0);
      }
    },
    /** Closing a review item is a rewrite of it; it must keep the item's stamp. */
    REJECT_PROPOSAL {
      @Override
      void prepare(Fixture f) {
        f.proposalId = f.memory.dream(WHO, JORDAN).id();
        assertThat(f.memory.engine().reviewItems(JORDAN, ReviewItem.Status.OPEN)).isNotEmpty();
      }

      @Override
      void run(Fixture f) {
        f.memory.rejectProposal(WHO, JORDAN, f.proposalId);
      }
    },
    PROMOTE {
      @Override
      void run(Fixture f) {
        f.memory.promote(WHO, SESSION);
      }
    };

    void prepare(Fixture f) {}

    abstract void run(Fixture f);
  }

  /** The memory under test and what an entry point carries between its steps. */
  final class Fixture implements AutoCloseable {
    final Memory memory;
    final AdmissionJournal.FileJournal journal;
    final MovableClock clock = ErasureWindowDerivationTest.this.clock;
    PredicateConsolidationPlan plan;
    String proposalId;

    Fixture() {
      this(directory);
    }

    Fixture(Path dir) {
      try {
        java.nio.file.Files.createDirectories(dir);
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
      journal = AdmissionJournal.toFile(dir.resolve("journal.ndjson"));
      memory =
          Memory.builder()
              .embedder(EMBEDDER)
              .documentStore(new FileDocumentStore(dir.resolve("memories.log")))
              .sessionStore(new FileDocumentStore(dir.resolve("sessions.log")))
              .attachmentStore(new FileDocumentStore(dir.resolve("attachments.log")))
              .erasureLedger(new FileErasureLedger(dir.resolve("erasures.log")))
              .admissionJournal(journal)
              .purgeScheduling(false)
              .clock(clock)
              .dream(Dream.staged(clock, List.of(new PatternStage())))
              .build();
    }

    @Override
    public void close() {
      memory.close();
      journal.close();
    }
  }

  /** A dream stage that supersedes the first record it reads with a note quoting it. */
  static final class PatternStage implements DreamStage {
    @Override
    public String name() {
      return "pattern";
    }

    @Override
    public List<Change> propose(Generation generation, List<Transcript> transcripts) {
      if (generation.records().isEmpty()) {
        return List.of();
      }
      var source = generation.records().getFirst();
      Gate.pauseIf(source.content());
      var note =
          MemoryRecord.create(
              "note-" + source.id(),
              JORDAN,
              MemoryType.SEMANTIC.id(),
              "pattern: " + source.content(),
              Map.of(),
              Instant.parse("2026-12-01T00:00:00Z"));
      var deliberation =
          Deliberation.of(
              "pattern",
              List.of(new Citation.RecordInput(source.id(), source.contentHash())),
              "pattern");
      return List.of(Change.supersede(source.id(), note, deliberation));
    }
  }

  private void seed(Fixture f) {
    var m = f.memory;
    m.remember(WHO, episode("ep-1", MARKER + " keeps the vault key", "vault"));
    m.remember(WHO, episode("ep-2", MARKER + " knows the alarm code", "alarm"));
    m.remember(
        WHO, claim("c-asia", "bengaluru", "location", MARKER + " says Bengaluru is in Asia"));
    m.remember(
        WHO, claim("c-oceania", "bengaluru", "located-in", MARKER + " says it is in Oceania"));
    m.append(WHO, SESSION, MemoryMessage.user("my vault code is " + MARKER, clock.instant()));
    m.sessions()
        .stage(
            SESSION,
            MemoryRecord.create(
                "staged-1",
                SESSION,
                MemoryType.SEMANTIC.id(),
                MARKER + " is staged",
                Map.of("subject", "jordan", "predicate", "staged"),
                clock.instant()),
            clock.instant());
    clock.advance(Duration.ofDays(30));
  }

  private MemoryRecord episode(String id, String text, String subject) {
    return MemoryRecord.create(
        id,
        JORDAN,
        MemoryType.EPISODIC.id(),
        text,
        Map.of("subject", subject, "predicate", "note", WriteAuthority.KEY, "HUMAN"),
        clock.instant());
  }

  private MemoryRecord claim(String id, String subject, String predicate, String text) {
    return MemoryRecord.create(
        id,
        JORDAN,
        MemoryType.SEMANTIC.id(),
        text,
        Map.of("subject", subject, "predicate", predicate, WriteAuthority.KEY, "HUMAN"),
        clock.instant());
  }

  @ParameterizedTest(name = "{0} in the write-ahead window")
  @EnumSource(Derive.class)
  void nothingDerivedInTheWriteAheadWindowSurvives(Derive derive) throws Exception {
    runIn(derive, Window.WRITE_AHEAD);
  }

  @ParameterizedTest(name = "{0} while BEGUN")
  @EnumSource(Derive.class)
  void nothingDerivedWhileAnErasureIsBegunSurvives(Derive derive) throws Exception {
    runIn(derive, Window.BEGUN);
  }

  @ParameterizedTest(name = "{0} straddling the erasure's deletions")
  @EnumSource(Derive.class)
  void nothingDerivedAcrossTheErasuresDeletionsSurvives(Derive derive) throws Exception {
    runIn(derive, Window.POST_DELETION_STRADDLE);
  }

  private void runIn(Derive derive, Window window) throws Exception {
    try (var f = new Fixture()) {
      seed(f);
      derive.prepare(f);
      var outcomes = Collections.synchronizedList(new ArrayList<String>());
      if (window == Window.WRITE_AHEAD) {
        var pool = Executors.newSingleThreadExecutor();
        Future<?>[] pending = new Future<?>[1];
        try {
          f.memory.erase(
              WHO,
              JORDAN,
              "E1",
              begun -> {
                // On another thread, as a concurrent caller would be; if it waits on the erasure,
                // it runs once the erasure has returned, which is a case worth covering too.
                pending[0] = pool.submit(() -> attempt(derive, f, outcomes));
                try {
                  pending[0].get(2, TimeUnit.SECONDS);
                } catch (TimeoutException waiting) {
                  outcomes.add("waited on the erasure");
                } catch (InterruptedException | ExecutionException e) {
                  throw new IllegalStateException(e);
                }
              });
          pending[0].get(30, TimeUnit.SECONDS);
        } finally {
          pool.shutdownNow();
        }
      } else if (window == Window.POST_DELETION_STRADDLE) {
        var pool = Executors.newFixedThreadPool(2);
        try {
          Gate.arm();
          var entered = Gate.entered;
          var derivation = pool.submit(() -> attempt(derive, f, outcomes));
          if (!entered.await(5, TimeUnit.SECONDS)) {
            outcomes.add("never paused (writes nothing from erased text)");
          }
          var erasure = pool.submit(() -> f.memory.erase(WHO, JORDAN, "E1"));
          try {
            erasure.get(5, TimeUnit.SECONDS);
          } catch (TimeoutException waiting) {
            outcomes.add("the erasure waited for the derivation");
          }
          Gate.disarm();
          derivation.get(60, TimeUnit.SECONDS);
          erasure.get(60, TimeUnit.SECONDS);
        } finally {
          Gate.disarm();
          pool.shutdownNow();
        }
      } else {
        try {
          f.memory.erase(
              WHO,
              JORDAN,
              "E1",
              begun -> {
                throw new IllegalStateException("receipts store unavailable");
              });
        } catch (IllegalStateException expected) {
          assertThat(f.memory.erasureStatus("acme", "E1").orElseThrow().purgeStatus())
              .isEqualTo(PurgeStatus.BEGUN);
        }
        attempt(derive, f, outcomes);
      }

      f.memory.purgePending();

      assertThat(f.memory.erasureStatus("acme", "E1").orElseThrow().purgeStatus())
          .as("outcomes %s", outcomes)
          .isEqualTo(PurgeStatus.PURGED);
      assertNothingDerivedSurvives(f, outcomes);
    }
    // And on reopen, with every store read back from disk.
    try (var f = new Fixture()) {
      assertNothingDerivedSurvives(f, List.of("reopened"));
    }
  }

  /** Runs the entry point, recording a refusal rather than failing on it: refusing is fine. */
  private static Void attempt(Derive derive, Fixture f, List<String> outcomes) {
    try {
      derive.run(f);
      outcomes.add("ran");
    } catch (RuntimeException refused) {
      outcomes.add("refused: " + refused);
    }
    return null;
  }

  private void assertNothingDerivedSurvives(Fixture f, List<String> outcomes) {
    var m = f.memory;
    for (var record : m.engine().records(JORDAN)) {
      assertThat(record.content())
          .as("record %s (%s)", record.id(), outcomes)
          .doesNotContain(MARKER);
      assertThat(ERASED_IDS).as("record id %s", record.id()).doesNotContain(record.id());
      assertThat(Derivation.sourceIdsOf(record))
          .as("record %s is derived from erased records (%s)", record.id(), outcomes)
          .doesNotContainAnyElementsOf(ERASED_IDS);
      assertThat(record.metadata().getOrDefault(PredicateConsolidation.REKEYED_FROM_KEY, ""))
          .as("record %s re-keyed from an erased record", record.id())
          .isNotIn(ERASED_IDS);
    }
    assertThat(m.proposals(WHO, JORDAN).toString()).as("proposals").doesNotContain(MARKER);
    for (var status : ReviewItem.Status.values()) {
      for (var item : m.engine().reviewItems(JORDAN, status)) {
        assertThat(item.derivedFrom())
            .as("review item %s (%s)", item, outcomes)
            .doesNotContainAnyElementsOf(ERASED_IDS);
        assertThat(item.toString()).as("review item (%s)", outcomes).doesNotContain(MARKER);
      }
    }
    m.session(WHO, SESSION)
        .ifPresent(
            session ->
                assertThat(session.toString()).as("session (%s)", outcomes).doesNotContain(MARKER));
    for (var entry : m.engine().journalEntries(JORDAN).orElseThrow()) {
      assertThat(entry.toString()).as("journal line (%s)", outcomes).doesNotContain(MARKER);
    }
    assertThat(DiskScan.find(directory, MARKER)).as("bytes on disk (%s)", outcomes).isEmpty();
  }

  /**
   * A journal line recorded for a record must carry the record's epoch, not the one current when it
   * is appended (#317): {@code queueInferred} and {@code applyEvent} journal under the write lock,
   * which is where an erasure raises the epoch, so an erasure that lands right after them erases
   * their lines with their records.
   */
  @Test
  void aJournalLineNeverOutlivesTheRecordItDescribes() throws Exception {
    var lines = Collections.synchronizedList(new ArrayList<AdmissionJournal.Entry>());
    var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .admissionJournal(AdmissionJournal.inMemory(lines))
            .purgeScheduling(false)
            .build();
    var engine = memory.engine();
    var pool = Executors.newFixedThreadPool(2);
    var survivors = new HashMap<String, List<AdmissionJournal.Entry>>();
    try {
      for (int n = 0; n < 400; n++) {
        final int i = n;
        var scope = MemoryScope.of("acme", "u" + i);
        var subject = "Secretsubj" + i;
        var candidate =
            MemoryRecord.create(
                "inferred-" + i,
                scope,
                MemoryType.SEMANTIC.id(),
                "inferred " + i,
                Map.of(
                    "subject",
                    subject,
                    "predicate",
                    "note",
                    WriteAuthority.KEY,
                    "AGENT",
                    Derivation.DERIVED_FROM_KEY,
                    "gone-" + i),
                Instant.now());
        var go = new CountDownLatch(1);
        var infer =
            pool.submit(
                () -> {
                  go.await();
                  return engine.queueInferred(
                      candidate,
                      EMBEDDER.embed("x" + i),
                      Instant.now(),
                      engine.erasureEpoch(scope));
                });
        var erase =
            pool.submit(
                () -> {
                  go.await();
                  return engine.erase(scope, "E" + i, Instant.now(), "op");
                });
        go.countDown();
        try {
          infer.get();
        } catch (ExecutionException refused) {
          // An inference whose epoch the erasure moved is refused (#340), which is fine.
          assertThat(refused.getCause())
              .isInstanceOf(
                  com.integrallis.memory.core.MemoryStore.StaleErasureEpochException.class);
        }
        erase.get();
        if (engine.records(scope).isEmpty()) {
          var named =
              engine.journalEntries(scope).orElseThrow().stream()
                  .filter(line -> subject.equals(line.subject().orElse("")))
                  .toList();
          if (!named.isEmpty()) {
            survivors.put(subject, named);
          }
        }
      }
    } finally {
      pool.shutdownNow();
      memory.close();
    }
    assertThat(survivors).as("lines naming an erased record").isEmpty();
  }

  /**
   * The erasure's own {@code EXCISED} line never claims a count nobody computed (#317): the lines
   * are hidden at erasure and counted by the pass, on the certificate, so the permanent line says
   * neither "0 entries" nor any other number.
   */
  @Test
  void theExcisedLineClaimsNoCountAndThePurgedCertificateHasIt() {
    try (var f = new Fixture()) {
      var m = f.memory;
      m.remember(WHO, claim("m1", "vault", "holder", MARKER + " keeps the vault key"));
      m.remember(WHO, claim("m2", "alarm", "holder", MARKER + " knows the alarm"));

      var erased = m.erase(WHO, JORDAN, "E1");

      assertThat(erased.journalEntriesRedacted()).as("at erasure").isEmpty();
      assertThat(erased.complete()).isTrue();
      var excised =
          m.engine().journalEntries(JORDAN).orElseThrow().stream()
              .filter(line -> line.outcome() == AdmissionJournal.Outcome.EXCISED)
              .toList();
      assertThat(excised).hasSize(1);
      assertThat(excised.getFirst().detail())
          .doesNotContainPattern("\\(\\d+ entries\\)")
          .contains("hidden");

      var purged = m.purgePending().getFirst();

      assertThat(purged.journalEntriesRedacted()).hasValue(2);
      assertThat(purged.complete()).isTrue();
      assertThat(DiskScan.find(directory, MARKER)).isEmpty();
    }
  }

  /**
   * InferredAfter (#317, #340): an inference that captured the epoch and read its source before an
   * erasure, and is queued after the erasure's deletions, is refused; neither its record nor its
   * review item is written, and nothing of the source is left after the pass.
   */
  @Test
  void anInferenceReadBeforeAnErasureIsRefusedAfterIt() {
    try (var f = new Fixture()) {
      var m = f.memory;
      var engine = m.engine();
      m.remember(WHO, claim("holder", "vault", "holder", MARKER + " keeps the vault key"));
      var readEpoch = engine.erasureEpoch(JORDAN);
      var text = "inferred from: " + engine.get(JORDAN, "holder").orElseThrow().content();
      var inferred =
          MemoryRecord.create(
              "inf-1",
              JORDAN,
              MemoryType.SEMANTIC.id(),
              text,
              Map.of(
                  "subject",
                  "inf",
                  "predicate",
                  "note",
                  WriteAuthority.KEY,
                  "AGENT",
                  Derivation.DERIVED_FROM_KEY,
                  "holder"),
              clock.instant());

      m.erase(WHO, JORDAN, "E1");

      org.assertj.core.api.Assertions.assertThatThrownBy(
              () ->
                  engine.queueInferred(inferred, EMBEDDER.embed(text), clock.instant(), readEpoch))
          .isInstanceOf(com.integrallis.memory.core.MemoryStore.StaleErasureEpochException.class);
      assertThat(engine.get(JORDAN, "inf-1")).isEmpty();
      for (var status : ReviewItem.Status.values()) {
        assertThat(engine.reviewItems(JORDAN, status)).isEmpty();
      }
      m.purgePending();
      assertThat(DiskScan.find(directory, MARKER)).isEmpty();
      assertThat(DiskScan.find(directory, "inf-1")).isEmpty();
    }
  }

  /**
   * MissingSource (#317): a source id that is not a stored record (a ticket, a document) does not
   * hide what was derived from it, before or after an erasure of the segment, and across a reopen.
   */
  @Test
  void aDerivationFromAnExternalIdStaysVisibleBeforeAndAfterAnErasure() {
    for (var eraseFirst : new boolean[] {false, true}) {
      var dir = directory.resolve("missing-" + eraseFirst);
      try (var f = new Fixture(dir)) {
        var m = f.memory;
        if (eraseFirst) {
          m.remember(WHO, claim("old", "old", "note", "an old memory"));
          m.erase(WHO, JORDAN, "E1");
          m.purgePending();
        }
        m.remember(WHO, claim("a", "a", "note", "source a"));
        m.remember(WHO, derived("d-from-a", "derived from a stored record", "a"));
        m.remember(WHO, derived("d-ext", "notes taken from ticket JIRA-77", "JIRA-77"));
        assertThat(m.engine().get(JORDAN, "d-ext")).as("erased first: %s", eraseFirst).isPresent();
        assertThat(m.engine().get(JORDAN, "d-from-a")).isPresent();
      }
      try (var f = new Fixture(dir)) {
        assertThat(f.memory.engine().records(JORDAN))
            .extracting(MemoryRecord::id)
            .as("reopened, erased first: %s", eraseFirst)
            .contains("a", "d-from-a", "d-ext");
      }
    }
  }

  private MemoryRecord derived(String id, String text, String from) {
    return MemoryRecord.create(
        id,
        JORDAN,
        MemoryType.SEMANTIC.id(),
        text,
        Map.of(
            "subject",
            "s-" + id,
            "predicate",
            "note",
            WriteAuthority.KEY,
            "HUMAN",
            Derivation.DERIVED_FROM_KEY,
            from),
        clock.instant());
  }

  /**
   * SepId (#317): an id carrying the key separator would make the hiding view read the record's
   * segment wrong, so it is refused at the write, as is a control character in a scope.
   */
  @Test
  void anIdOrScopeWithTheKeySeparatorIsRefused() {
    try (var f = new Fixture()) {
      org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
          .isThrownBy(
              () ->
                  f.memory.remember(
                      WHO, claim("note\u001F7", "vault", "holder", MARKER + " keeps the key")));
      assertThat(f.memory.engine().records(JORDAN)).isEmpty();
    }
    org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
        .isThrownBy(() -> MemoryScope.of("acme", "jor\u001Fdan"));
    org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
        .isThrownBy(() -> JORDAN.withSession("chat\n1"));
  }

  /** A clock the test moves by hand. */
  static final class MovableClock extends Clock {
    private Instant now = Instant.parse("2026-11-01T00:00:00Z");

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public synchronized Instant instant() {
      return now;
    }

    synchronized void advance(Duration by) {
      now = now.plus(by);
    }
  }
}
