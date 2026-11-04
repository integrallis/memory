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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.codec.MemoryRecordCodec;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.Deliberation;
import com.integrallis.memory.core.dreaming.Dream;
import com.integrallis.memory.core.dreaming.DreamStage;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.core.dreaming.ProposedGeneration;
import com.integrallis.memory.core.dreaming.StaleProposalException;
import com.integrallis.memory.core.dreaming.Transcript;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

/**
 * #29: a proposal is a diff to review; acceptance is a compare-and-set commit against the basis the
 * proposal recorded, applied change by change through the path a direct write takes; rejection
 * leaves no trace. Stub embedder and stub dreams only.
 */
class ProposalReviewTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  /** Deterministic, and calls a hook first so a test can act inside acceptance's preparation. */
  private static final class StubEmbedder implements Embedder {
    final AtomicReference<Runnable> onEmbed = new AtomicReference<>(() -> {});

    @Override
    public float[] embed(String text) {
      onEmbed.get().run();
      var vector = new float[16];
      vector[Math.floorMod(text.hashCode(), 16)] = 1;
      return vector;
    }

    @Override
    public int dimension() {
      return 16;
    }
  }

  /** A segment, its journal, and a dream whose stage the test chooses. */
  private static final class Rig implements AutoCloseable {
    final StubEmbedder embedder = new StubEmbedder();
    final List<AdmissionJournal.Entry> lines = new java.util.concurrent.CopyOnWriteArrayList<>();
    final Memory memory;

    Rig(BiFunction<Generation, Integer, List<Change>> proposer) {
      this(proposer, true);
    }

    /**
     * @param staged whether the dream runs as a staged job, whose own checks refuse a proposal that
     *     reuses an id; false builds the proposal directly, as any other Dream may
     */
    Rig(BiFunction<Generation, Integer, List<Change>> proposer, boolean staged) {
      var runs = new AtomicInteger();
      var stage =
          new DreamStage() {
            @Override
            public String name() {
              return "review-fixture";
            }

            @Override
            public List<Change> propose(Generation generation, List<Transcript> transcripts) {
              return proposer.apply(generation, runs.incrementAndGet());
            }
          };
      var clock = Clock.fixed(T1, ZoneOffset.UTC);
      memory =
          Memory.builder()
              .embedder(embedder)
              .clock(clock)
              .dream(
                  staged
                      ? Dream.staged(clock, List.of(stage))
                      : (scope, g, t) ->
                          new ProposedGeneration(
                              scope,
                              g.basis(),
                              List.of(),
                              T1,
                              List.of(stage.name()),
                              stage.propose(g, t)))
              .build();
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    }

    MemoryStore engine() {
      return memory.engine();
    }

    /** Every record's persisted bytes and every journal line: the serving generation, as bytes. */
    List<String> bytes() {
      var out = new ArrayList<String>();
      Generation.of(engine(), JORDAN).records().forEach(r -> out.add(MemoryRecordCodec.encode(r)));
      lines.forEach(line -> out.add(line.toJsonLine()));
      return out;
    }

    @Override
    public void close() {
      memory.close();
    }
  }

  private static MemoryRecord note(String id, String content) {
    return MemoryRecord.create(
        id, JORDAN, "semantic", content, Map.of(WriteAuthority.KEY, "AGENT"), T0);
  }

  private static Deliberation because(Generation g, String id, String rationale) {
    return Deliberation.of(
        "review-fixture",
        List.of(new Citation.RecordInput(id, g.record(id).orElseThrow().contentHash())),
        rationale);
  }

  /** One change of every kind over m1, m2, m3; the ADD's id carries the run number. */
  private static List<Change> everyKind(Generation g, int run) {
    return List.of(
        Change.add(
            note("n" + run, "Jordan reviews proposals, run " + run + "."),
            because(g, "m1", "recurs")),
        Change.supersede(
            "m1",
            note("r" + run, "Jordan prefers phone, run " + run + "."),
            because(g, "m1", "said so")),
        Change.invalidate("m2", because(g, "m2", "left Initech")),
        Change.verify("m3", because(g, "m3", "confirmed in session")));
  }

  private static Rig seeded(BiFunction<Generation, Integer, List<Change>> proposer) {
    return seeded(new Rig(proposer));
  }

  private static Rig seeded(Rig rig) {
    rig.memory.remember(SELF, note("m1", "Jordan prefers email."));
    rig.memory.remember(SELF, note("m2", "Jordan works at Initech."));
    rig.memory.remember(SELF, note("m3", "Jordan lives in Lisbon."));
    return rig;
  }

  // ------------------------------------------------------------------ the diff

  @Test
  void aProposalReadsAsADiffAgainstTheSegmentAndReadingItWritesNothing() {
    try (var rig = seeded(ProposalReviewTest::everyKind)) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      var before = rig.bytes();

      var diff = rig.memory.proposalDiff(SELF, JORDAN, proposal.id()).orElseThrow();

      assertThat(diff.current()).isTrue();
      assertThat(diff.entries())
          .extracting(e -> e.operation())
          .containsExactly(
              Change.Operation.ADD,
              Change.Operation.SUPERSEDE,
              Change.Operation.INVALIDATE,
              Change.Operation.VERIFY);
      var supersede = diff.entries().get(1);
      assertThat(supersede.before().orElseThrow().content()).isEqualTo("Jordan prefers email.");
      assertThat(supersede.after().orElseThrow().content()).startsWith("Jordan prefers phone");
      assertThat(supersede.deliberation().rationale()).isEqualTo("said so");
      assertThat(diff.entries().getFirst().before()).isEmpty();
      assertThat(diff.entries().get(2).after()).isEmpty();
      assertThat(diff.count(Change.Operation.VERIFY)).isEqualTo(1);
      assertThat(rig.memory.proposals(SELF, JORDAN))
          .extracting(ProposedGeneration::id)
          .contains(proposal.id());
      assertThat(rig.bytes()).isEqualTo(before);

      rig.memory.remember(SELF, note("m4", "Jordan has a cat."));
      assertThat(rig.memory.proposalDiff(SELF, JORDAN, proposal.id()).orElseThrow().current())
          .isFalse();
    }
  }

  // ------------------------------------------------------------------ acceptance

  @Test
  void acceptanceAppliesEachChangeThroughItsJournalledPathAsTheAcceptingPrincipal() {
    try (var rig = seeded(ProposalReviewTest::everyKind)) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      var journalBefore = rig.lines.size();

      var accepted = rig.memory.acceptProposal(SELF, JORDAN, proposal.id());

      var outcomes = accepted.applied().stream().map(ProposalReview.Applied::outcome).toList();
      // The stub embedder buckets text, so a near duplicate is possible; both store.
      assertThat(outcomes.subList(0, 2)).isSubsetOf(Set.of("Admitted", "NearDuplicate"));
      assertThat(outcomes.subList(2, 4)).containsExactly("invalidated", "verified");
      assertThat(rig.engine().get(JORDAN, "r1")).isPresent();
      var engine = rig.engine();
      var added = engine.get(JORDAN, "n1").orElseThrow();
      assertThat(WriteAuthority.of(added.metadata())).contains(WriteAuthority.CONSOLIDATION);
      assertThat(added.metadata()).containsEntry(ProposalReview.PROPOSAL_KEY, proposal.id());
      var m1 = engine.get(JORDAN, "m1").orElseThrow();
      assertThat(m1.validity().isOpenValidity()).isFalse();
      assertThat(m1.metadata()).containsEntry(MemoryStore.SUPERSEDED_BY_KEY, "r1");
      var m2 = engine.get(JORDAN, "m2").orElseThrow();
      assertThat(m2.validity().isOpenValidity()).isFalse();
      assertThat(m2.validity().invalidations())
          .anySatisfy(claim -> assertThat(claim.provenanceRef()).contains(proposal.id()));
      var verified = Verification.latest(engine.get(JORDAN, "m3").orElseThrow().metadata());
      assertThat(verified.orElseThrow().note().orElseThrow()).contains(proposal.id());
      assertThat(verified.get().by()).isEqualTo("jordan");

      // One journal line per change on its own path, then the line that ties them together.
      var written = rig.lines.subList(journalBefore, rig.lines.size());
      assertThat(written)
          .extracting(AdmissionJournal.Entry::outcome)
          .contains(
              AdmissionJournal.Outcome.ADMITTED,
              AdmissionJournal.Outcome.RETIRED,
              AdmissionJournal.Outcome.VERIFIED);
      var last = written.getLast();
      assertThat(last.outcome()).isEqualTo(AdmissionJournal.Outcome.PROPOSAL_ACCEPTED);
      assertThat(last.recordId()).isEqualTo(MemoryStore.PROPOSAL_LINE);
      assertThat(last.otherId()).contains(proposal.id());
      assertThat(last.authority()).contains(WriteAuthority.CONSOLIDATION);
      assertThat(last.detail()).contains("accepted by jordan");
      assertThat(accepted.state()).isEqualTo(Generation.of(engine, JORDAN).stateHash());
      // Accepted once: it is no longer held.
      assertThat(rig.memory.proposals(SELF, JORDAN)).isEmpty();
      assertThatExceptionOfType(NoSuchElementException.class)
          .isThrownBy(() -> rig.memory.acceptProposal(SELF, JORDAN, proposal.id()));
    }
  }

  @Test
  void anAcceptedProposalLosesNoRecordOverSeededSegmentsAndProposals() {
    for (var seed = 0; seed < 25; seed++) {
      var random = new Random(seed);
      var count = 2 + random.nextInt(8);
      try (var rig =
          new Rig(
              (g, run) -> {
                var current =
                    g.records().stream().filter(r -> r.validity().isOpenValidity()).toList();
                var changes = new ArrayList<Change>();
                var closed = new HashSet<String>();
                for (var i = 0; i < 1 + random.nextInt(6); i++) {
                  var target = current.get(random.nextInt(current.size())).id();
                  var why = because(g, target, "seeded " + i);
                  switch (random.nextInt(4)) {
                    case 0 -> changes.add(Change.add(note("a" + i, "Added fact " + i + "."), why));
                    case 1 -> {
                      if (closed.add(target)) {
                        changes.add(
                            Change.supersede(target, note("s" + i, "Replaced " + i + "."), why));
                      }
                    }
                    case 2 -> {
                      if (closed.add(target)) {
                        changes.add(Change.invalidate(target, why));
                      }
                    }
                    default -> changes.add(Change.verify(target, why));
                  }
                }
                return changes;
              })) {
        for (var i = 0; i < count; i++) {
          rig.memory.remember(SELF, note("m" + i, "Seeded fact " + seed + "-" + i + "."));
        }
        var before = Generation.of(rig.engine(), JORDAN).records();
        var proposal = rig.memory.dream(SELF, JORDAN);

        rig.memory.acceptProposal(SELF, JORDAN, proposal.id());

        var after = Generation.of(rig.engine(), JORDAN);
        for (var record : before) {
          var kept = after.record(record.id());
          assertThat(kept).as("seed %d lost %s", seed, record.id()).isPresent();
          assertThat(kept.get().content()).isEqualTo(record.content());
          assertThat(kept.get().typeId()).isEqualTo(record.typeId());
          assertThat(kept.get().scope()).isEqualTo(record.scope());
        }
        assertThat(after.records().size()).isGreaterThanOrEqualTo(before.size());
      }
    }
  }

  @Test
  void aProposalThatWouldOverwriteARecordIsRefusedBeforeAnythingIsWritten() {
    try (var rig =
        seeded(
            new Rig(
                (g, run) ->
                    List.of(
                        Change.invalidate("m2", because(g, "m2", "first, and harmless alone")),
                        Change.add(note("m1", "A different m1."), because(g, "m1", "collides"))),
                false))) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      var before = rig.bytes();

      assertThatExceptionOfType(ProposalReview.ProposalRefusedException.class)
          .isThrownBy(() -> rig.memory.acceptProposal(SELF, JORDAN, proposal.id()))
          .withMessageContaining("m1")
          .withMessageContaining("replace a record");

      assertThat(rig.bytes()).isEqualTo(before);
      assertThat(rig.memory.proposals(SELF, JORDAN)).hasSize(1);
    }
  }

  @Test
  void theWritePolicyRefusesConsolidationBeforeAnythingIsWritten() {
    try (var rig = seeded(ProposalReviewTest::everyKind)) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      rig.engine()
          .writePolicies(WritePolicies.of(WritePolicy.of("HUMAN,AGENT", "HUMAN,AGENT"), Map.of()));
      var before = rig.bytes();

      assertThatExceptionOfType(ProposalReview.ProposalRefusedException.class)
          .isThrownBy(() -> rig.memory.acceptProposal(SELF, JORDAN, proposal.id()))
          .withMessageContaining("CONSOLIDATION may not write");

      assertThat(rig.bytes()).isEqualTo(before);
    }
  }

  // ------------------------------------------------------------------ the CAS

  @Test
  void aStoreThatMovedSinceTheProposalRefusesAcceptanceNamingWhatChangedAndAppliesNothing() {
    try (var rig = seeded(ProposalReviewTest::everyKind)) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      rig.memory.remember(SELF, note("m4", "Jordan has a cat."));
      var before = rig.bytes();

      assertThatExceptionOfType(StaleProposalException.class)
          .isThrownBy(() -> rig.memory.acceptProposal(SELF, JORDAN, proposal.id()))
          .withMessageContaining("is stale")
          .withMessageContaining("records 3 -> 4")
          .withMessageContaining("ADMITTED m4")
          .withMessageContaining("Nothing was applied")
          .satisfies(
              e ->
                  assertThat(e.currentState())
                      .isEqualTo(Generation.of(rig.engine(), JORDAN).stateHash()));

      assertThat(rig.bytes()).isEqualTo(before);
      // Refused, not consumed: the reviewer can still read it, and reject it.
      assertThat(rig.memory.proposals(SELF, JORDAN)).hasSize(1);
    }
  }

  @Test
  void aWriteThatLandsWhileAcceptanceIsPreparingIsCaughtByTheCompareAndSet() throws Exception {
    try (var rig = seeded(ProposalReviewTest::everyKind)) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      var executor = Executors.newSingleThreadExecutor();
      try {
        // Acceptance embeds its records before it takes the write lock. The first embed call it
        // makes lets another thread write and waits for that write to land: the store changes
        // between reading the proposal and the commit.
        var raced = new CountDownLatch(1);
        rig.embedder.onEmbed.set(
            () -> {
              if (raced.getCount() == 1) {
                raced.countDown();
                rig.embedder.onEmbed.set(() -> {});
                try {
                  executor
                      .submit(() -> rig.memory.remember(SELF, note("m9", "Raced in.")))
                      .get(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
              }
            });

        assertThatExceptionOfType(StaleProposalException.class)
            .isThrownBy(() -> rig.memory.acceptProposal(SELF, JORDAN, proposal.id()))
            .withMessageContaining("ADMITTED m9");

        assertThat(raced.getCount()).isZero();
        var engine = rig.engine();
        assertThat(engine.get(JORDAN, "m9")).isPresent();
        assertThat(engine.get(JORDAN, "n1")).isEmpty();
        assertThat(engine.get(JORDAN, "m1").orElseThrow().validity().isOpenValidity()).isTrue();
        assertThat(rig.lines)
            .noneMatch(l -> l.outcome() == AdmissionJournal.Outcome.PROPOSAL_ACCEPTED);
      } finally {
        executor.shutdownNow();
      }
    }
  }

  @Test
  void aRecallBetweenProposalAndAcceptanceDoesNotMakeItStale() {
    try (var rig = seeded(ProposalReviewTest::everyKind)) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      var basis = Generation.of(rig.engine(), JORDAN);

      assertThat(rig.memory.recall(SELF, JORDAN, "Jordan prefers email", 3)).isNotEmpty();

      // The recall wrote access state back: the content hash moved and the state hash did not.
      var now = Generation.of(rig.engine(), JORDAN);
      assertThat(now.contentHash()).isNotEqualTo(basis.contentHash());
      assertThat(now.stateHash()).isEqualTo(basis.stateHash());
      assertThat(proposal.basis().state()).contains(basis.stateHash());
      assertThat(rig.memory.acceptProposal(SELF, JORDAN, proposal.id()).applied()).hasSize(4);
    }
  }

  @Test
  void ofTwoConcurrentAcceptancesOnOneBasisOneWinsAndTheOtherIsToldTheCurrentHash()
      throws Exception {
    for (var round = 0; round < 10; round++) {
      try (var rig = seeded(ProposalReviewTest::everyKind)) {
        var first = rig.memory.dream(SELF, JORDAN);
        var second = rig.memory.dream(SELF, JORDAN);
        assertThat(first.id()).isNotEqualTo(second.id());
        assertThat(first.basis()).isEqualTo(second.basis());

        var outcomes = race(rig, first.id(), second.id());

        assertThat(outcomes.stream().filter(o -> o instanceof ProposalReview.Acceptance))
            .as("round %d: %s", round, outcomes)
            .hasSize(1);
        var loser =
            (StaleProposalException)
                outcomes.stream()
                    .filter(o -> o instanceof StaleProposalException)
                    .findFirst()
                    .orElseThrow();
        var winner =
            (ProposalReview.Acceptance)
                outcomes.stream()
                    .filter(o -> o instanceof ProposalReview.Acceptance)
                    .findFirst()
                    .orElseThrow();
        assertThat(loser.currentState())
            .isEqualTo(winner.state())
            .isEqualTo(Generation.of(rig.engine(), JORDAN).stateHash());
        assertThat(rig.lines)
            .filteredOn(l -> l.outcome() == AdmissionJournal.Outcome.PROPOSAL_ACCEPTED)
            .hasSize(1);
      }
    }
  }

  @Test
  void theSameProposalAcceptedTwiceConcurrentlyCommitsOnce() throws Exception {
    for (var round = 0; round < 10; round++) {
      try (var rig = seeded(ProposalReviewTest::everyKind)) {
        var proposal = rig.memory.dream(SELF, JORDAN);

        var outcomes = race(rig, proposal.id(), proposal.id());

        assertThat(outcomes.stream().filter(o -> o instanceof ProposalReview.Acceptance))
            .as("round %d: %s", round, outcomes)
            .hasSize(1);
        assertThat(outcomes)
            .anySatisfy(
                o ->
                    assertThat(o)
                        .isInstanceOfAny(
                            StaleProposalException.class, NoSuchElementException.class));
        assertThat(rig.engine().records(JORDAN)).hasSize(5);
      }
    }
  }

  /** Accepts both ids at once from two threads; each outcome is an Acceptance or the exception. */
  private static List<Object> race(Rig rig, String a, String b) throws Exception {
    var barrier = new CyclicBarrier(2);
    var executor = Executors.newFixedThreadPool(2);
    try {
      var tasks = new ArrayList<Callable<Object>>();
      for (var id : List.of(a, b)) {
        tasks.add(
            () -> {
              barrier.await(10, TimeUnit.SECONDS);
              try {
                return rig.memory.acceptProposal(SELF, JORDAN, id);
              } catch (StaleProposalException | NoSuchElementException e) {
                return e;
              }
            });
      }
      var out = new ArrayList<Object>();
      for (var future : executor.invokeAll(tasks, 30, TimeUnit.SECONDS)) {
        out.add(future.get());
      }
      return out;
    } finally {
      executor.shutdownNow();
    }
  }

  // ------------------------------------------------------------------ rejection

  @Test
  void aRejectedProposalLeavesTheServingGenerationAndTheJournalByteForByteUnchanged() {
    try (var rig = seeded(ProposalReviewTest::everyKind)) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      var before = rig.bytes();
      var hash = Generation.of(rig.engine(), JORDAN).contentHash();

      assertThat(rig.memory.rejectProposal(SELF, JORDAN, proposal.id())).isTrue();

      assertThat(rig.bytes()).isEqualTo(before);
      assertThat(Generation.of(rig.engine(), JORDAN).contentHash()).isEqualTo(hash);
      assertThat(rig.engine().get(JORDAN, "n1")).isEmpty();
      assertThat(rig.memory.proposals(SELF, JORDAN)).isEmpty();
      assertThat(rig.memory.rejectProposal(SELF, JORDAN, proposal.id())).isFalse();
      assertThatExceptionOfType(NoSuchElementException.class)
          .isThrownBy(() -> rig.memory.acceptProposal(SELF, JORDAN, proposal.id()));
    }
  }

  // ------------------------------------------------------------------ who may review

  @Test
  void anotherUserReadsAndDecidesNothingAndAReadOnlyAttachmentDecidesNothing() {
    try (var rig = seeded(ProposalReviewTest::everyKind)) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      var mallory = Principal.user("mallory", "acme");
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> rig.memory.proposals(mallory, JORDAN));
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> rig.memory.proposalDiff(mallory, JORDAN, proposal.id()));
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> rig.memory.acceptProposal(mallory, JORDAN, proposal.id()));
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> rig.memory.rejectProposal(mallory, JORDAN, proposal.id()));

      var helper = Principal.agent("helper", "acme", "jordan");
      rig.memory.attach(helper, JORDAN, AccessMode.READ_ONLY);
      var before = rig.bytes();
      assertThat(rig.memory.proposalDiff(helper, JORDAN, proposal.id())).isPresent();
      assertThatExceptionOfType(SecuredMemoryStore.ReadOnlyAttachmentException.class)
          .isThrownBy(() -> rig.memory.acceptProposal(helper, JORDAN, proposal.id()));
      assertThatExceptionOfType(SecuredMemoryStore.ReadOnlyAttachmentException.class)
          .isThrownBy(() -> rig.memory.rejectProposal(helper, JORDAN, proposal.id()));
      assertThat(rig.bytes()).isEqualTo(before);
      assertThat(rig.memory.proposals(SELF, JORDAN)).hasSize(1);
    }
  }

  @Test
  void anAgentWhileAgentMemoriesArePrivateIsRefusedAndTheProposalStays() {
    try (var rig = seeded(ProposalReviewTest::everyKind)) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      rig.memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      var agent = Principal.agent("planner", "acme", "jordan");

      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> rig.memory.acceptProposal(agent, JORDAN, proposal.id()));
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> rig.memory.rejectProposal(agent, JORDAN, proposal.id()));
      assertThat(rig.memory.proposals(SELF, JORDAN)).hasSize(1);
      assertThat(rig.memory.acceptProposal(SELF, JORDAN, proposal.id()).applied()).hasSize(4);
    }
  }
}
