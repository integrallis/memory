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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.EngineProvenance;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #554, follow-ups from the review of #552's un-fold (#530): a retry repairs an un-fold that failed
 * partway, and one that cannot complete writes nothing; a summary the caller edited is un-folded
 * like the one it replaced; a reinstated episode keeps its folded original's authorship for a task
 * revert; reinstated ids stay bounded across un-fold cycles; only a compaction summary is
 * un-folded; and the write policy is asked for every write an un-fold makes.
 */
class UnfoldFollowUpsTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-01T00:01:00Z");
  private static final Instant T2 = Instant.parse("2026-03-01T00:02:00Z");
  private static final Instant T3 = Instant.parse("2026-03-01T00:03:00Z");
  private static final Instant T4 = Instant.parse("2026-03-01T00:04:00Z");

  private static final String LISBON = "user: I moved to Lisbon.";
  private static final String BIKE = "user: I bought a red bike.";
  private static final String CHESS = "user: I play chess on Fridays.";

  /** One direction per distinct text. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[32];
          vector[Math.floorMod(text.hashCode(), 32)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 32;
        }
      };

  private static final Summarizer JOINING = (texts, instruction) -> String.join(" | ", texts);

  /**
   * The real in-memory store, which refuses the n-th write of a reinstated version once armed: the
   * failure an un-fold meets partway through.
   */
  private static final class FailingDocuments implements DocumentStore {
    private final InMemoryDocumentStore delegate = new InMemoryDocumentStore();
    private final AtomicInteger reinstatedWritesLeft = new AtomicInteger(-1);

    void failReinstatedWriteAfter(int successes) {
      reinstatedWritesLeft.set(successes);
    }

    void disarm() {
      reinstatedWritesLeft.set(-1);
    }

    private void check(String value) {
      if (value.contains(EngineProvenance.UNFOLDED_FROM)
          && reinstatedWritesLeft.get() >= 0
          && reinstatedWritesLeft.getAndDecrement() == 0) {
        throw new IllegalStateException("injected: the disk refused a reinstated version");
      }
    }

    @Override
    public void put(String key, String value) {
      check(value);
      delegate.put(key, value);
    }

    @Override
    public void put(String key, String value, Duration ttl) {
      check(value);
      delegate.put(key, value, ttl);
    }

    @Override
    public boolean putIfAbsent(String key, String value) {
      check(value);
      return delegate.putIfAbsent(key, value);
    }

    @Override
    public Optional<String> get(String key) {
      return delegate.get(key);
    }

    @Override
    public boolean contains(String key) {
      return delegate.contains(key);
    }

    @Override
    public boolean delete(String key) {
      return delegate.delete(key);
    }

    @Override
    public List<String> keysWithPrefix(String prefix) {
      return delegate.keysWithPrefix(prefix);
    }

    @Override
    public int size() {
      return delegate.size();
    }

    @Override
    public void clear() {
      delegate.clear();
    }

    @Override
    public void compact() {
      delegate.compact();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  private final FailingDocuments documents = new FailingDocuments();
  private final BruteForceVectorIndex vectors = new BruteForceVectorIndex(32);
  private final MemoryStore longTerm =
      new MemoryStore(documents, vectors, null, RetrievalSettings.defaults().semanticOnly());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), longTerm);
  private List<String> turns;

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  private static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  private List<MemoryRecord> current() {
    return longTerm.records(SESSION).stream().filter(UnfoldFollowUpsTest::isCurrent).toList();
  }

  private MemoryRecord summary() {
    return current().stream()
        .filter(r -> r.metadata().containsKey(Compaction.SUMMARY_KEY))
        .findFirst()
        .orElseThrow();
  }

  private MemoryRecord episode(String content) {
    return longTerm.records(SESSION).stream()
        .filter(r -> r.content().equals(content))
        .filter(r -> !r.metadata().containsKey(EngineProvenance.UNFOLDED_FROM))
        .findFirst()
        .orElseThrow();
  }

  private void promote(Instant at, String... texts) {
    var offset = 0;
    for (var text : texts) {
      sessions.append(
          SESSION,
          MemoryMessage.user(text, at.plusMillis(offset++)),
          at,
          com.integrallis.memory.api.provenance.Trust.REPORTED);
    }
    sessions.extractAndStage(SESSION, new TurnExtractor(), at);
    sessions.promote(
        SESSION,
        EMBEDDER,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        true,
        com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        MemoryStore.CandidateAccess.system("test: writes the engine directly"),
        java.util.Map.of());
    turns =
        sessions.get(SESSION, at).orElseThrow().messages().stream()
            .map(MemoryMessage::turnId)
            .toList();
  }

  private int compact(Instant at) {
    return new Compaction("test")
        .consolidateOlderThan(
            longTerm,
            SESSION,
            MemoryType.EPISODIC.id(),
            Duration.ZERO,
            2,
            JOINING,
            EMBEDDER::embed,
            at)
        .summariesWritten();
  }

  /** Lisbon, bike and chess promoted, then folded into one compaction summary. */
  private MemoryRecord folded(DerivedSourcePolicy policy) {
    longTerm.derivedSourcePolicy(policy);
    promote(T0, "I moved to Lisbon.", "I bought a red bike.", "I play chess on Fridays.");
    assertThat(compact(T2)).isEqualTo(1);
    return summary();
  }

  private void assertUnfoldedOnce(MemoryRecord summary) {
    assertThat(isCurrent(longTerm.get(SESSION, summary.id()).orElseThrow())).isFalse();
    assertThat(current()).extracting(MemoryRecord::content).containsExactlyInAnyOrder(BIKE, CHESS);
  }

  // ---------- #554 item 1: atomic, or repaired by a retry ----------

  /**
   * The disk refuses the second reinstated version. The forget fails; forgetting the turn again
   * finishes the un-fold: both remaining episodes are current exactly once and the summary is
   * retired.
   */
  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aRetryFinishesAnUnfoldThatFailedPartway(DerivedSourcePolicy policy) {
    var summary = folded(policy);
    documents.failReinstatedWriteAfter(1);

    assertThatThrownBy(() -> sessions.forgetTurn(SESSION, turns.get(0), SESSION.agentId(), T3))
        .hasMessageContaining("injected");
    documents.disarm();
    var retry = sessions.forgetTurn(SESSION, turns.get(0), SESSION.agentId(), T4);

    assertThat(retry.retired()).contains(summary.id());
    assertUnfoldedOnce(summary);
  }

  /**
   * An episode to reinstate has no stored embedding: the un-fold writes nothing at all (the summary
   * is flagged and the refusal journalled, as for a write-policy refusal) rather than retiring the
   * summary with episodes still folded inside it. Once the embedding is back, a retry un-folds it.
   */
  @Test
  void anUnfoldThatCannotCompleteWritesNothingAndARetryFinishesIt() {
    var summary = folded(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    var chess = episode(CHESS);
    var chessVector = vectors.vectorOf(SESSION, chess.id()).orElseThrow();
    vectors.delete(SESSION, chess.id());

    var first = sessions.forgetTurn(SESSION, turns.get(0), SESSION.agentId(), T3);

    assertThat(first.retired()).doesNotContain(summary.id());
    assertThat(first.reinstated()).isEmpty();
    assertThat(first.flagged()).contains(summary.id());
    var kept = longTerm.get(SESSION, summary.id()).orElseThrow();
    assertThat(isCurrent(kept)).isTrue();
    assertThat(kept.metadata()).containsKey(Derivation.STALE_SOURCE_KEY);
    assertThat(current()).noneMatch(r -> r.content().equals(BIKE) || r.content().equals(CHESS));

    vectors.upsert(chess, chessVector);
    var retry = sessions.forgetTurn(SESSION, turns.get(0), SESSION.agentId(), T4);

    assertThat(retry.retired()).contains(summary.id());
    assertUnfoldedOnce(summary);
  }

  // ---------- #554 item 2: an edited summary ----------

  /** The caller edits the compaction summary, then the folded turn is forgotten. */
  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aSummaryTheCallerEditedIsUnfoldedToo(DerivedSourcePolicy policy) {
    var summary = folded(policy);
    var metadata = new HashMap<>(summary.metadata());
    metadata.keySet().removeIf(k -> EngineProvenance.reservedKeyIn(Map.of(k, "")).isPresent());
    metadata.put(WriteAuthority.KEY, WriteAuthority.HUMAN.name());
    var edited =
        MemoryRecord.create(
            "edited",
            SESSION,
            summary.typeId(),
            summary.content() + " (edited by the user)",
            metadata,
            T3);
    longTerm.supersede(
        SESSION,
        summary.id(),
        null,
        edited,
        EMBEDDER.embed(edited.content()),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T3,
        "jordan",
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));

    var result = sessions.forgetTurn(SESSION, turns.get(0), SESSION.agentId(), T4);

    assertThat(result.retired()).contains("edited");
    assertThat(result.reinstated()).hasSize(2);
    assertThat(current()).extracting(MemoryRecord::content).noneMatch(c -> c.contains("Lisbon"));
    assertThat(current()).extracting(MemoryRecord::content).containsExactlyInAnyOrder(BIKE, CHESS);
  }

  /**
   * #558 review: the user edits the compaction summary, a revert of that edit brings the summary
   * back as a revert version, and then the folded turn is forgotten. The revert version is the
   * summary's current version, so it is un-folded.
   */
  @Test
  void aSummaryATaskRevertBroughtBackIsUnfolded() {
    var summary = folded(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    var metadata = EngineProvenance.withoutReserved(summary.metadata());
    metadata.put(WriteAuthority.KEY, WriteAuthority.HUMAN.name());
    var edited =
        MemoryRecord.create(
            "edited", SESSION, summary.typeId(), "a short edit, no city", metadata, T3);
    longTerm.supersede(
        SESSION,
        summary.id(),
        null,
        edited,
        EMBEDDER.embed(edited.content()),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T3,
        "jordan",
        MemoryStore.CandidateAccess.system("test: writes the engine directly"));
    var access = MemoryStore.CandidateAccess.system("test: writes the engine directly");
    var plan = longTerm.planTaskRevert(SESSION, T3, null, access);
    assertThat(plan.reinstate()).hasSize(1);
    var restored =
        longTerm
            .applyTaskRevert(
                SESSION,
                T3,
                null,
                plan.fingerprint(),
                "jordan",
                WriteAuthority.HUMAN,
                com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
                T3.plusSeconds(30),
                access)
            .reinstated()
            .getFirst()
            .restoredId();
    assertThat(longTerm.get(SESSION, restored).orElseThrow().content()).contains("Lisbon");

    var result = sessions.forgetTurn(SESSION, turns.get(0), SESSION.agentId(), T4);

    assertThat(result.retired()).contains(restored);
    assertThat(result.reinstated()).hasSize(2);
    assertThat(current()).extracting(MemoryRecord::content).noneMatch(c -> c.contains("Lisbon"));
    assertThat(current()).extracting(MemoryRecord::content).containsExactlyInAnyOrder(BIKE, CHESS);
  }

  /**
   * #558 review: a summary compaction wrote before #508 carries no {@code compactionSummary} mark.
   * It is still the engine's (authority {@code CONSOLIDATION}, which no caller may state) and every
   * episode it folded names it by id on its fold claim, so it is un-folded as #530 un-folds a
   * marked one.
   */
  @ParameterizedTest
  @EnumSource(
      value = DerivedSourcePolicy.class,
      names = {"FLAG", "RETIRE_EXCLUSIVE"})
  void aSummaryWrittenBeforeTheMarkIsUnfolded(DerivedSourcePolicy policy) {
    longTerm.derivedSourcePolicy(policy);
    promote(T0, "I moved to Lisbon.", "I bought a red bike.", "I play chess on Fridays.");
    var episodes = current();
    var text = String.join(" | ", episodes.stream().map(MemoryRecord::content).toList());
    var legacy =
        MemoryRecord.create(
            "consolidated-legacy",
            SESSION,
            MemoryType.EPISODIC.id(),
            text,
            Map.of(
                Derivation.DERIVED_FROM_KEY,
                String.join(",", episodes.stream().map(MemoryRecord::id).toList()),
                WriteAuthority.KEY,
                WriteAuthority.CONSOLIDATION.name()),
            T2);
    longTerm.remember(legacy, EMBEDDER.embed(text));
    var stored = longTerm.get(SESSION, legacy.id()).orElseThrow();
    for (var episode : episodes) {
      longTerm.retireByCompaction(
          SESSION,
          episode.id(),
          InvalidationClaim.causedBy(
                  T2, InvalidationReason.SUPERSEDED, stored.contentHash(), "test", T2)
              .withProvenance(legacy.id()),
          com.integrallis.memory.api.provenance.Trust.of(stored.metadata()),
          legacy.id());
    }

    var result = sessions.forgetTurn(SESSION, turns.get(0), SESSION.agentId(), T3);

    assertThat(result.retired()).contains(legacy.id());
    assertThat(result.reinstated()).hasSize(2);
    assertThat(current()).extracting(MemoryRecord::content).containsExactlyInAnyOrder(BIKE, CHESS);
  }

  // ---------- #554 item 4: authorship ----------

  /**
   * The session's own writes were folded and un-folded: reverting the session task retires them.
   */
  @Test
  void aTaskRevertRetiresTheReinstatedVersionsOfItsOwnWrites() {
    folded(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    var result = sessions.forgetTurn(SESSION, turns.get(0), SESSION.agentId(), T3);
    assertThat(result.reinstated()).hasSize(2);

    var plan =
        longTerm.planTaskRevert(
            SESSION, T0, null, MemoryStore.CandidateAccess.system("test: reads the engine"));

    assertThat(plan.retire()).containsAll(result.reinstated());
  }

  /** A task that began after the episodes were written did not write them, un-folded or not. */
  @Test
  void aTaskThatBeganAfterTheOriginalsDoesNotOwnTheirReinstatedVersions() {
    folded(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    var result = sessions.forgetTurn(SESSION, turns.get(0), SESSION.agentId(), T3);

    var plan =
        longTerm.planTaskRevert(
            SESSION, T2, null, MemoryStore.CandidateAccess.system("test: reads the engine"));

    assertThat(plan.retire()).doesNotContainAnyElementsOf(result.reinstated());
  }

  // ---------- #554 item 5: bounded ids ----------

  /**
   * Five un-fold cycles, each followed by a compaction that folds the reinstated episodes again:
   * every reinstated id is freshly minted (no chain of summary ids), so a projection filename built
   * from it stays bounded, and {@code unfoldedFrom} names the folded version it reinstates.
   */
  @Test
  void reinstatedIdsStayBoundedAcrossUnfoldCycles() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    promote(T0, "one", "two", "three", "four", "five", "six", "seven");
    var allTurns = turns;
    var at = T2;
    assertThat(compact(at)).isEqualTo(1);
    for (var cycle = 0; cycle < 5; cycle++) {
      at = at.plusSeconds(60);
      var result = sessions.forgetTurn(SESSION, allTurns.get(cycle), SESSION.agentId(), at);
      assertThat(result.reinstated()).as("cycle %d", cycle).isNotEmpty();
      for (var id : result.reinstated()) {
        assertThat(id).as("cycle %d", cycle).doesNotContain("~").hasSizeLessThanOrEqualTo(64);
        var version = longTerm.get(SESSION, id).orElseThrow();
        var original =
            longTerm
                .get(SESSION, version.metadata().get(EngineProvenance.UNFOLDED_FROM))
                .orElseThrow();
        assertThat(isCurrent(original)).isFalse();
        assertThat(original.content()).isEqualTo(version.content());
      }
      at = at.plusSeconds(60);
      assertThat(compact(at)).as("cycle %d refolds", cycle).isEqualTo(1);
    }
  }

  // ---------- #554 item 6: only a compaction summary; the write policy for every write ----------

  /**
   * A record that folded the episodes but is not a compaction summary (no {@code compactionSummary}
   * marker) is not un-folded: under {@code flag} it is marked {@code staleSource}, as any other
   * record derived from the forgotten turn.
   */
  @Test
  void aFoldThatIsNotACompactionSummaryIsNotUnfolded() {
    longTerm.derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    promote(T0, "I moved to Lisbon.", "I bought a red bike.", "I play chess on Fridays.");
    var episodes = longTerm.records(SESSION);
    var digest =
        MemoryRecord.create(
            "digest",
            SESSION,
            MemoryType.EPISODIC.id(),
            "a digest of three turns",
            Map.of(
                Derivation.DERIVED_FROM_KEY,
                String.join(",", episodes.stream().map(MemoryRecord::id).toList())),
            T1);
    longTerm.remember(digest, EMBEDDER.embed(digest.content()));
    var stored = longTerm.get(SESSION, "digest").orElseThrow();
    for (var episode : episodes) {
      longTerm.invalidate(
          SESSION,
          episode.id(),
          InvalidationClaim.causedBy(
                  T2, InvalidationReason.SUPERSEDED, stored.contentHash(), "digester", T2)
              .withProvenance("digest"));
    }

    var result = sessions.forgetTurn(SESSION, turns.get(0), SESSION.agentId(), T3);

    assertThat(result.reinstated()).isEmpty();
    assertThat(result.retired()).doesNotContain("digest");
    assertThat(result.flagged()).contains("digest");
  }

  /**
   * The un-fold writes the reinstated versions as new records: a policy that lets consolidation
   * retire but not admit refuses the un-fold whole, so the summary is flagged and nothing is
   * reinstated.
   */
  @Test
  void theWritePolicyIsAskedForTheReinstatedVersionsToo() {
    var summary = folded(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    longTerm.writePolicies(
        WritePolicies.of(WritePolicy.of("HUMAN,AGENT,PIPELINE", "ALL"), Map.of()));

    var result = sessions.forgetTurn(SESSION, turns.get(0), SESSION.agentId(), T3);

    assertThat(result.retired()).doesNotContain(summary.id());
    assertThat(result.reinstated()).isEmpty();
    assertThat(result.flagged()).contains(summary.id());
    assertThat(isCurrent(longTerm.get(SESSION, summary.id()).orElseThrow())).isTrue();
  }
}
