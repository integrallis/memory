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
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ResolutionRefusedException;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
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
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #84's last item: a dreamed proposal (#29) is a review item of kind PROPOSAL, so one queue lists
 * conflicts, inferred records and proposals. Resolving the item routes to {@link
 * ProposalReview#accept} or {@link ProposalReview#reject}, and deciding on the proposal paths
 * closes the item, so the two views cannot disagree. Stub embedder and stub dream only.
 */
class ProposalReviewQueueTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  /** A segment, its journal, and a dream proposing one change of each kind over m1..m3. */
  private static final class Rig implements AutoCloseable {
    final List<AdmissionJournal.Entry> lines = new CopyOnWriteArrayList<>();
    final Memory memory;

    Rig() {
      this(null);
    }

    Rig(Path directory) {
      var runs = new AtomicInteger();
      var stage =
          new DreamStage() {
            @Override
            public String name() {
              return "queue-fixture";
            }

            @Override
            public List<Change> propose(Generation generation, List<Transcript> transcripts) {
              var run = runs.incrementAndGet();
              if (generation.record("m1").isEmpty()) {
                return List.of();
              }
              return List.of(
                  Change.add(
                      note("n" + run, "Jordan reviews proposals, run " + run + "."),
                      because(generation, "m1", "recurs")),
                  Change.supersede(
                      "m1",
                      note("r" + run, "Jordan prefers phone, run " + run + "."),
                      because(generation, "m1", "said so")),
                  Change.invalidate("m2", because(generation, "m2", "left Initech")),
                  Change.verify("m3", because(generation, "m3", "confirmed")));
            }
          };
      var clock = Clock.fixed(T1, ZoneOffset.UTC);
      var builder =
          Memory.builder()
              .embedder(EMBEDDER)
              .clock(clock)
              .dream(Dream.staged(clock, List.of(stage)));
      if (directory != null) {
        builder.persistentIn(directory);
      }
      memory = builder.build();
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    }

    Rig seeded() {
      memory.remember(SELF, note("m1", "Jordan prefers email."));
      memory.remember(SELF, note("m2", "Jordan works at Initech."));
      memory.remember(SELF, note("m3", "Jordan lives in Lisbon."));
      return this;
    }

    MemoryStore engine() {
      return memory.engine();
    }

    List<ReviewItem> open() {
      return memory.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN);
    }

    List<ReviewItem> resolved() {
      return memory.reviewItems(SELF, JORDAN, ReviewItem.Status.RESOLVED);
    }

    ReviewItem itemFor(ProposedGeneration proposal) {
      return open().stream()
          .filter(i -> i.candidateId().equals(proposal.id()))
          .findFirst()
          .orElseThrow();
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

  private static MemoryRecord claim(String id, String text, String trust) {
    return MemoryRecord.create(
        id,
        JORDAN,
        "semantic",
        text,
        Map.of("subject", "jordan", "predicate", "employer", "trust", trust, "authority", "AGENT"),
        T0);
  }

  private static Deliberation because(Generation g, String id, String rationale) {
    return Deliberation.of(
        "queue-fixture",
        List.of(new Citation.RecordInput(id, g.record(id).orElseThrow().contentHash())),
        rationale);
  }

  private static ReviewItem resolve(Rig rig, Principal who, String itemId, String action) {
    return rig.memory.resolve(
        who,
        JORDAN,
        itemId,
        ReviewResolution.Action.valueOf(action),
        WriteAuthority.HUMAN,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        "reviewed");
  }

  // ------------------------------------------------------------------ opening

  @Test
  void aDreamThatProposesChangesOpensAProposalItemWithoutMovingTheSegment() {
    try (var rig = new Rig().seeded()) {
      var basis = Generation.of(rig.engine(), JORDAN);
      var journalBefore = rig.lines.size();

      var proposal = rig.memory.dream(SELF, JORDAN);

      var item = rig.itemFor(proposal);
      assertThat(item.kind()).isEqualTo(ReviewItem.Kind.PROPOSAL);
      assertThat(item.candidateId()).isEqualTo(proposal.id());
      assertThat(item.incumbentId()).isEmpty();
      assertThat(item.derivedFrom()).containsExactly("m1", "m2", "m3");
      assertThat(item.evidence())
          .contains("1 ADD")
          .contains("1 SUPERSEDE")
          .contains("queue-fixture");
      assertThat(item.createdAt()).isEqualTo(T1);
      // Opening the item writes no record and no journal line, so queueing a proposal does not
      // make it stale.
      assertThat(rig.lines).hasSize(journalBefore);
      assertThat(Generation.of(rig.engine(), JORDAN).stateHash()).isEqualTo(basis.stateHash());
      assertThat(rig.engine().openReviewCount()).isEqualTo(1);
    }
  }

  @Test
  void anIdentityProposalHasNothingToDecideAndOpensNoItem() {
    try (var rig = new Rig()) {
      var proposal = rig.memory.dream(SELF, JORDAN);

      assertThat(proposal.isIdentity()).isTrue();
      assertThat(rig.memory.proposals(SELF, JORDAN)).hasSize(1);
      assertThat(rig.open()).isEmpty();
    }
  }

  @Test
  void theQueueListsConflictsAndProposalsTogether() {
    try (var rig = new Rig().seeded()) {
      rig.engine().reviewQueue(true);
      rig.memory.remember(SELF, claim("old", "Jordan works at Acme.", "authoritative"));
      rig.memory.remember(SELF, claim("new", "Jordan works at Globex.", "untrusted"));
      var proposal = rig.memory.dream(SELF, JORDAN);

      assertThat(rig.open())
          .extracting(ReviewItem::kind)
          .containsExactlyInAnyOrder(ReviewItem.Kind.CONFLICT, ReviewItem.Kind.PROPOSAL);
      assertThat(rig.itemFor(proposal).kind()).isEqualTo(ReviewItem.Kind.PROPOSAL);
    }
  }

  // ------------------------------------------------------------------ resolving through the queue

  @Test
  void acceptingTheItemAppliesTheProposalThroughTheCompareAndSetPath() {
    try (var rig = new Rig().seeded()) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      var item = rig.itemFor(proposal);

      var resolved = resolve(rig, SELF, item.id(), "ACCEPT_CANDIDATE");

      assertThat(resolved.id()).isEqualTo(item.id());
      assertThat(resolved.status()).isEqualTo(ReviewItem.Status.RESOLVED);
      var how = resolved.resolution().orElseThrow();
      assertThat(how.action()).isEqualTo(ReviewResolution.Action.ACCEPT_CANDIDATE);
      assertThat(how.by()).isEqualTo("jordan");
      assertThat(how.authority()).isEqualTo(WriteAuthority.HUMAN);
      // The proposal's changes landed, each on its own path, then the line tying them together.
      var engine = rig.engine();
      assertThat(engine.get(JORDAN, "n1").orElseThrow().metadata())
          .containsEntry(ProposalReview.PROPOSAL_KEY, proposal.id());
      assertThat(engine.get(JORDAN, "m1").orElseThrow().validity().isOpenValidity()).isFalse();
      assertThat(engine.get(JORDAN, "m2").orElseThrow().validity().isOpenValidity()).isFalse();
      var last = rig.lines.getLast();
      assertThat(last.outcome()).isEqualTo(AdmissionJournal.Outcome.PROPOSAL_ACCEPTED);
      assertThat(last.otherId()).contains(proposal.id());
      assertThat(last.detail()).contains("accepted by jordan");
      // Both views agree: the proposal is no longer held and the item is no longer open.
      assertThat(rig.memory.proposals(SELF, JORDAN)).isEmpty();
      assertThat(rig.open()).isEmpty();
      assertThat(rig.resolved()).extracting(ReviewItem::id).containsExactly(item.id());
    }
  }

  @Test
  void rejectingTheItemLeavesTheSegmentAndTheJournalByteForByteUnchanged() {
    for (var action : List.of("DISMISS", "KEEP_INCUMBENT")) {
      try (var rig = new Rig().seeded()) {
        var proposal = rig.memory.dream(SELF, JORDAN);
        var item = rig.itemFor(proposal);
        var before = rig.bytes();

        var resolved = resolve(rig, SELF, item.id(), action);

        assertThat(resolved.resolution().orElseThrow().action().name()).isEqualTo(action);
        assertThat(rig.bytes()).as(action).isEqualTo(before);
        assertThat(rig.engine().get(JORDAN, "n1")).isEmpty();
        assertThat(rig.memory.proposals(SELF, JORDAN)).isEmpty();
        assertThat(rig.open()).isEmpty();
      }
    }
  }

  @Test
  void keepBothHasNoMeaningForAProposalAndIsRefused() {
    try (var rig = new Rig().seeded()) {
      var item = rig.itemFor(rig.memory.dream(SELF, JORDAN));

      assertThatExceptionOfType(IllegalArgumentException.class)
          .isThrownBy(() -> resolve(rig, SELF, item.id(), "KEEP_BOTH"))
          .withMessageContaining("proposal");
      assertThat(rig.open()).extracting(ReviewItem::id).containsExactly(item.id());
    }
  }

  @Test
  void aStaleProposalResolvedThroughTheQueueIsRefusedAndTheItemStaysOpen() {
    try (var rig = new Rig().seeded()) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      var item = rig.itemFor(proposal);
      rig.memory.remember(SELF, note("m4", "Jordan has a cat."));
      var before = rig.bytes();

      assertThatExceptionOfType(StaleProposalException.class)
          .isThrownBy(() -> resolve(rig, SELF, item.id(), "ACCEPT_CANDIDATE"))
          .withMessageContaining("is stale")
          .withMessageContaining("ADMITTED m4")
          .withMessageContaining("Nothing was applied");

      assertThat(rig.bytes()).isEqualTo(before);
      assertThat(rig.open()).extracting(ReviewItem::id).containsExactly(item.id());
      assertThat(rig.memory.proposals(SELF, JORDAN)).hasSize(1);
      // Still decidable: dismissing it closes it.
      resolve(rig, SELF, item.id(), "DISMISS");
      assertThat(rig.open()).isEmpty();
    }
  }

  @Test
  void aProposalTheWritePolicyRefusesStaysOpenAndNothingIsJournalled() {
    try (var rig = new Rig().seeded()) {
      var item = rig.itemFor(rig.memory.dream(SELF, JORDAN));
      rig.engine()
          .writePolicies(WritePolicies.of(WritePolicy.of("HUMAN,AGENT", "HUMAN,AGENT"), Map.of()));
      var before = rig.bytes();

      assertThatExceptionOfType(ProposalReview.ProposalRefusedException.class)
          .isThrownBy(() -> resolve(rig, SELF, item.id(), "ACCEPT_CANDIDATE"))
          .withMessageContaining("CONSOLIDATION may not write");

      assertThat(rig.bytes()).isEqualTo(before);
      assertThat(rig.open()).extracting(ReviewItem::id).containsExactly(item.id());
    }
  }

  @Test
  void theResolversAuthorityIsCheckedAgainstTheWritePolicyWithoutMovingTheSegment() {
    try (var rig = new Rig().seeded()) {
      var item = rig.itemFor(rig.memory.dream(SELF, JORDAN));
      // Consolidation may write and supersede here; an agent's authority may not write at all.
      rig.engine()
          .writePolicies(
              WritePolicies.of(
                  WritePolicy.of("HUMAN,CONSOLIDATION", "HUMAN,CONSOLIDATION"), Map.of()));
      var before = rig.bytes();

      for (var action : List.of("ACCEPT_CANDIDATE", "DISMISS")) {
        assertThatExceptionOfType(ResolutionRefusedException.class)
            .isThrownBy(
                () ->
                    rig.memory.resolve(
                        SELF,
                        JORDAN,
                        item.id(),
                        ReviewResolution.Action.valueOf(action),
                        WriteAuthority.AGENT,
                        com.integrallis.memory.api.provenance.Trust.REPORTED,
                        "as the agent"))
            .withMessageContaining("AGENT may not write");
      }

      // No REFUSED line: a journal line would move the state hash and make the proposal stale.
      assertThat(rig.bytes()).isEqualTo(before);
      assertThat(rig.open()).extracting(ReviewItem::id).containsExactly(item.id());
      assertThat(resolve(rig, SELF, item.id(), "ACCEPT_CANDIDATE").status())
          .isEqualTo(ReviewItem.Status.RESOLVED);
    }
  }

  @Test
  void anAuthorityThatMayNotSupersedeCannotAcceptAProposalThatClosesARecord() {
    try (var rig = new Rig().seeded()) {
      var item = rig.itemFor(rig.memory.dream(SELF, JORDAN));
      rig.engine()
          .writePolicies(
              WritePolicies.of(WritePolicy.of("HUMAN,CONSOLIDATION", "CONSOLIDATION"), Map.of()));

      assertThatExceptionOfType(ResolutionRefusedException.class)
          .isThrownBy(() -> resolve(rig, SELF, item.id(), "ACCEPT_CANDIDATE"))
          .withMessageContaining("HUMAN may not supersede");
      assertThat(rig.open()).extracting(ReviewItem::id).containsExactly(item.id());
      // Dismissing writes nothing that supersedes, so the same authority may do it.
      resolve(rig, SELF, item.id(), "DISMISS");
      assertThat(rig.open()).isEmpty();
    }
  }

  // ------------------------------------------------------------------ the proposal paths

  @Test
  void acceptingOnTheProposalPathClosesTheItem() {
    try (var rig = new Rig().seeded()) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      var item = rig.itemFor(proposal);

      rig.memory.acceptProposal(SELF, JORDAN, proposal.id());

      assertThat(rig.open()).isEmpty();
      var closed = rig.resolved().getFirst();
      assertThat(closed.id()).isEqualTo(item.id());
      var how = closed.resolution().orElseThrow();
      assertThat(how.action()).isEqualTo(ReviewResolution.Action.ACCEPT_CANDIDATE);
      assertThat(how.by()).isEqualTo("jordan");
      assertThat(how.authority()).isEqualTo(WriteAuthority.CONSOLIDATION);
      assertThatExceptionOfType(NoSuchElementException.class)
          .isThrownBy(() -> resolve(rig, SELF, item.id(), "ACCEPT_CANDIDATE"));
    }
  }

  @Test
  void rejectingOnTheProposalPathClosesTheItemAndStillLeavesNoTrace() {
    try (var rig = new Rig().seeded()) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      var before = rig.bytes();

      assertThat(rig.memory.rejectProposal(SELF, JORDAN, proposal.id())).isTrue();

      assertThat(rig.bytes()).isEqualTo(before);
      assertThat(rig.open()).isEmpty();
      assertThat(rig.resolved().getFirst().resolution().orElseThrow().action())
          .isEqualTo(ReviewResolution.Action.DISMISS);
    }
  }

  @Test
  void aStaleAcceptanceOnTheProposalPathLeavesTheItemOpen() {
    try (var rig = new Rig().seeded()) {
      var proposal = rig.memory.dream(SELF, JORDAN);
      rig.memory.remember(SELF, note("m4", "Jordan has a cat."));

      assertThatExceptionOfType(StaleProposalException.class)
          .isThrownBy(() -> rig.memory.acceptProposal(SELF, JORDAN, proposal.id()));

      assertThat(rig.open()).extracting(ReviewItem::candidateId).containsExactly(proposal.id());
    }
  }

  @Test
  void anItemWhoseProposalWasNotKeptAcrossARestartIsClosedNamingWhy(@TempDir Path directory) {
    String itemId;
    try (var rig = new Rig(directory).seeded()) {
      itemId = rig.itemFor(rig.memory.dream(SELF, JORDAN)).id();
    }
    // Proposals are held in memory: a new Memory over the same store holds none, so the item that
    // pointed at one awaits nothing and is closed rather than left open forever.
    try (var reopened = new Rig(directory)) {
      assertThat(reopened.memory.proposals(SELF, JORDAN)).isEmpty();
      assertThat(reopened.open()).isEmpty();
      var closed = reopened.resolved().getFirst();
      assertThat(closed.id()).isEqualTo(itemId);
      assertThat(closed.resolution().orElseThrow().action())
          .isEqualTo(ReviewResolution.Action.DISMISS);
      assertThat(closed.resolution().orElseThrow().reason()).contains("no longer held");
    }
  }

  // ------------------------------------------------------------------ who may resolve

  @Test
  void anotherUserAndAReadOnlyAttachmentCannotResolveAndTheItemStaysOpen() {
    try (var rig = new Rig().seeded()) {
      var item = rig.itemFor(rig.memory.dream(SELF, JORDAN));
      var mallory = Principal.user("mallory", "acme");
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> rig.memory.reviewItems(mallory, JORDAN, ReviewItem.Status.OPEN));
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> resolve(rig, mallory, item.id(), "ACCEPT_CANDIDATE"));

      var helper = Principal.agent("helper", "acme", "jordan");
      rig.memory.attach(helper, JORDAN, AccessMode.READ_ONLY);
      var before = rig.bytes();
      // Listing is a read: the read-only attachment sees the item.
      assertThat(rig.memory.reviewItems(helper, JORDAN, ReviewItem.Status.OPEN))
          .extracting(ReviewItem::id)
          .containsExactly(item.id());
      for (var action : List.of("ACCEPT_CANDIDATE", "DISMISS")) {
        assertThatExceptionOfType(SecuredMemoryStore.ReadOnlyAttachmentException.class)
            .isThrownBy(() -> resolve(rig, helper, item.id(), action));
      }
      assertThat(rig.bytes()).isEqualTo(before);
      assertThat(rig.open()).extracting(ReviewItem::id).containsExactly(item.id());
      assertThat(rig.memory.proposals(SELF, JORDAN)).hasSize(1);
    }
  }

  @Test
  void anAgentWhileAgentMemoriesArePrivateNeitherSeesNorResolvesAProposalItem() {
    try (var rig = new Rig().seeded()) {
      var item = rig.itemFor(rig.memory.dream(SELF, JORDAN));
      rig.memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      var agent = Principal.agent("planner", "acme", "jordan");

      // A proposal is segment-wide, as on the proposal paths: withheld from the listing, and the
      // withholding journalled as a read-side line.
      assertThat(rig.memory.reviewItems(agent, JORDAN, ReviewItem.Status.OPEN)).isEmpty();
      assertThat(rig.lines)
          .anyMatch(
              l ->
                  l.outcome() == AdmissionJournal.Outcome.ACCESS_DENIED
                      && l.detail().contains("planner withheld 1"));
      for (var action : List.of("ACCEPT_CANDIDATE", "DISMISS")) {
        assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
            .isThrownBy(() -> resolve(rig, agent, item.id(), action));
      }
      assertThat(rig.open()).extracting(ReviewItem::id).containsExactly(item.id());
      assertThat(rig.memory.proposals(SELF, JORDAN)).hasSize(1);
      // With isolation off the same agent may decide it.
      rig.memory.secured().isolation(IsolationPolicy.open());
      assertThat(resolve(rig, agent, item.id(), "ACCEPT_CANDIDATE").status())
          .isEqualTo(ReviewItem.Status.RESOLVED);
    }
  }

  @Test
  void theEngineRefusesToSettleAProposalItemAroundTheReviewPath() {
    try (var rig = new Rig().seeded()) {
      var item = rig.itemFor(rig.memory.dream(SELF, JORDAN));

      assertThatExceptionOfType(IllegalArgumentException.class)
          .isThrownBy(
              () ->
                  rig.engine()
                      .resolve(
                          JORDAN,
                          item.id(),
                          ReviewResolution.Action.ACCEPT_CANDIDATE,
                          "jordan",
                          WriteAuthority.HUMAN,
                          com.integrallis.memory.api.provenance.Trust.REPORTED,
                          "",
                          T1))
          .withMessageContaining("ProposalReview");
      assertThat(rig.open()).extracting(ReviewItem::id).containsExactly(item.id());
    }
  }
}
