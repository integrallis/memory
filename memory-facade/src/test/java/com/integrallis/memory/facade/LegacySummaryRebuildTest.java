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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.core.LifecycleMaintenance;
import com.integrallis.memory.core.consolidation.Consolidation;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #488: with agent privacy switched on, the segment-scope summaries a privacy-off tier wrote over
 * several agents' records are retired (journalled, kept in history) and re-derived per owner, so
 * each agent recalls a summary of its own records only. Idempotent; pins, the write policy and the
 * trust gate apply to the retirements.
 */
class LegacySummaryRebuildTest {

  private static final MemoryScope TEAM = MemoryScope.of("acme", "team");
  private static final Principal ALPHA = Principal.agent("alpha", "acme", "team");
  private static final Principal BETA = Principal.agent("beta", "acme", "team");
  private static final Principal USER = Principal.user("team", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant LATER = T0.plusSeconds(86_400);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[256];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              vector[Math.floorMod(word.hashCode(), 256)] += 1;
            }
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 256;
        }
      };

  private static final Summarizer VERBATIM = (texts, instruction) -> String.join("\n", texts);

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(LATER, ZoneOffset.UTC)).build();

  private final Map<Optional<String>, Consolidation> tiers = new HashMap<>();
  private final List<AdmissionJournal.Entry> lines = new java.util.ArrayList<>();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  /** The tier the server builds for an owner under agent privacy (ConsolidationService.tier). */
  private Consolidation tier(Optional<String> agent) {
    return tiers.computeIfAbsent(
        agent,
        owner ->
            memory.consolidation(
                owner
                    .map(id -> Principal.agent(id, "acme", "team"))
                    .orElseGet(() -> Principal.agent("consolidation", "acme", "team"))
                    .withClearance(Sensitivity.RESTRICTED),
                owner.map(TEAM::withAgent).orElse(TEAM),
                VERBATIM,
                2,
                2));
  }

  private void store(Consolidation tier, Principal who, String id, String text, int second) {
    var at = T0.plusSeconds(second);
    var scope =
        who.type() == com.integrallis.memory.api.security.PrincipalType.AGENT
            ? TEAM.withAgent(who.id())
            : TEAM;
    var decision =
        memory.remember(
            who,
            MemoryRecord.create(
                id,
                scope,
                "episodic",
                text,
                Map.of(
                    WriteAuthority.KEY,
                    (scope.agentId().isPresent() ? WriteAuthority.AGENT : WriteAuthority.HUMAN)
                        .name()),
                at));
    tier.onAdmission(decision, at);
  }

  /** Consolidates the segment as the server's one segment tier did while privacy was off. */
  private void consolidateWithPrivacyOff() {
    var tier =
        memory.consolidation(
            Principal.agent("consolidation", "acme", "team").withClearance(Sensitivity.RESTRICTED),
            TEAM,
            VERBATIM,
            2,
            2);
    store(tier, ALPHA, "a1", "ALPHA merger codename is Bluebird.", 1);
    store(tier, BETA, "b1", "BETA audit starts in May.", 2);
    store(tier, ALPHA, "a2", "ALPHA board vote is on Friday.", 3);
    store(tier, BETA, "b2", "BETA auditor is Dana.", 4);
    store(tier, USER, "u1", "USER house is in Leeds.", 5);
    store(tier, USER, "u2", "USER car is blue.", 6);
    tier.flush(T0.plusSeconds(7));
  }

  private void privacyOn() {
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
  }

  private List<MemoryRecord> currentSummaries() {
    return memory.engine().records(TEAM).stream()
        .filter(record -> record.typeId().startsWith("summary."))
        .filter(record -> record.validity().isOpenValidity())
        .toList();
  }

  private List<MemoryRecord> mixed() {
    return currentSummaries().stream()
        .filter(s -> s.scope().agentId().isEmpty())
        .filter(s -> s.content().contains("ALPHA") || s.content().contains("BETA"))
        .toList();
  }

  /** The summaries {@code who} recalls, as text. */
  private List<String> summariesRecalledBy(Principal who) {
    return memory
        .recall(who, TEAM.withAgent(who.id()), "merger audit board auditor house car", 50)
        .stream()
        .filter(record -> record.typeId().startsWith("summary."))
        .map(MemoryRecord::content)
        .toList();
  }

  @Test
  void eachAgentRecallsASummaryOfItsOwnRecordsAndTheMixedOnesAreRetiredNotDeleted() {
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    consolidateWithPrivacyOff();
    var legacy = mixed();
    assertThat(legacy)
        .as("the privacy-off tier wrote segment-scope summaries mixing both agents")
        .anyMatch(s -> s.content().contains("ALPHA") && s.content().contains("BETA"));
    privacyOn();

    var outcome = memory.rebuildLegacySummaries(USER, TEAM, this::tier);

    assertThat(outcome.retired())
        .as("every segment-scope summary restating an agent's records is retired")
        .containsExactlyInAnyOrderElementsOf(legacy.stream().map(MemoryRecord::id).toList());
    assertThat(mixed()).as("no segment-scope summary restates an agent any more").isEmpty();
    for (var id : outcome.retired()) {
      var kept = memory.engine().get(TEAM, id).orElseThrow();
      assertThat(kept.validity().isOpenValidity()).as("retired, not deleted: " + id).isFalse();
      assertThat(memory.get(USER, TEAM, id)).as("history keeps it for the user").isPresent();
    }
    assertThat(summariesRecalledBy(ALPHA))
        .as("alpha recalls a summary of its own records")
        .anyMatch(t -> t.contains("ALPHA merger"))
        .noneMatch(t -> t.contains("BETA"));
    assertThat(summariesRecalledBy(BETA))
        .as("beta recalls a summary of its own records")
        .anyMatch(t -> t.contains("BETA audit"))
        .noneMatch(t -> t.contains("ALPHA"));
    assertThat(currentSummaries())
        .as("the user's own records are summarised again in the segment's scope")
        .anyMatch(
            s ->
                s.scope().agentId().isEmpty()
                    && s.content().contains("USER house")
                    && !s.content().contains("ALPHA"));
    assertThat(lines)
        .as("each retirement is journalled with its reason")
        .filteredOn(line -> line.outcome() == AdmissionJournal.Outcome.RETIRED)
        .extracting(AdmissionJournal.Entry::recordId)
        .containsAll(outcome.retired());
    assertThat(lines)
        .filteredOn(line -> line.outcome() == AdmissionJournal.Outcome.RETIRED)
        .filteredOn(line -> outcome.retired().contains(line.recordId()))
        .allMatch(line -> line.detail().contains("agent privacy"));
  }

  @Test
  void aSecondRunRetiresAndWritesNothing() {
    consolidateWithPrivacyOff();
    privacyOn();
    memory.rebuildLegacySummaries(USER, TEAM, this::tier);
    var before = memory.engine().records(TEAM).size();

    var again = memory.rebuildLegacySummaries(USER, TEAM, this::tier);

    assertThat(again.retired()).isEmpty();
    assertThat(again.derived()).isEmpty();
    assertThat(memory.engine().records(TEAM)).hasSize(before);
  }

  @Test
  void aPinnedOrMoreTrustedMixedSummaryIsKept() {
    consolidateWithPrivacyOff();
    var legacy = mixed();
    var pinned = legacy.getFirst();
    var trusted = legacy.get(1);
    memory
        .engine()
        .remember(
            pinned.withMetadata(LifecycleMaintenance.PINNED_KEY, "true"),
            EMBEDDER.embed(pinned.content()));
    memory
        .engine()
        .remember(
            trusted.withMetadata(Trust.TRUST_KEY, Trust.AUTHORITATIVE.declared()),
            EMBEDDER.embed(trusted.content()));
    privacyOn();

    var outcome = memory.rebuildLegacySummaries(USER, TEAM, this::tier);

    assertThat(outcome.kept()).containsExactlyInAnyOrder(pinned.id(), trusted.id());
    assertThat(outcome.retired()).doesNotContain(pinned.id(), trusted.id());
    assertThat(memory.engine().get(TEAM, pinned.id()).orElseThrow().validity().isOpenValidity())
        .isTrue();
    assertThat(memory.engine().get(TEAM, trusted.id()).orElseThrow().validity().isOpenValidity())
        .isTrue();
  }

  @Test
  void aKeptSummaryIsJournalledOnceNotOnEveryRun() {
    consolidateWithPrivacyOff();
    var pinned = mixed().getFirst();
    memory
        .engine()
        .remember(
            pinned.withMetadata(LifecycleMaintenance.PINNED_KEY, "true"),
            EMBEDDER.embed(pinned.content()));
    privacyOn();
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));

    var first = memory.rebuildLegacySummaries(USER, TEAM, this::tier);
    var second = memory.rebuildLegacySummaries(USER, TEAM, this::tier);
    var third = memory.rebuildLegacySummaries(USER, TEAM, this::tier);

    assertThat(first.kept()).contains(pinned.id());
    assertThat(second.kept()).as("a later run still reports it kept").contains(pinned.id());
    assertThat(third.kept()).contains(pinned.id());
    assertThat(lines)
        .as("one REFUSED line for the kept summary, not one per run (#551)")
        .filteredOn(line -> line.outcome() == AdmissionJournal.Outcome.REFUSED)
        .filteredOn(line -> line.recordId().equals(pinned.id()))
        .hasSize(1);
  }

  @Test
  void aRebuildThatFindsNothingNewWritesNoJournalLine() {
    // #581 item 2: each run re-derived per owner as each agent's tier, and that read journalled
    // ACCESS_DENIED (read) lines ("agent alpha withheld 2 of beta (no grant)") on every run.
    consolidateWithPrivacyOff();
    var pinned = mixed().getFirst();
    memory
        .engine()
        .remember(
            pinned.withMetadata(LifecycleMaintenance.PINNED_KEY, "true"),
            EMBEDDER.embed(pinned.content()));
    privacyOn();
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    memory.rebuildLegacySummaries(USER, TEAM, this::tier);
    var afterFirst = List.copyOf(lines);

    var second = memory.rebuildLegacySummaries(USER, TEAM, this::tier);
    var third = memory.rebuildLegacySummaries(USER, TEAM, this::tier);

    assertThat(second.kept())
        .as("the later runs still find the kept summary")
        .contains(pinned.id());
    assertThat(third.kept()).contains(pinned.id());
    assertThat(second.derived()).isEmpty();
    assertThat(third.derived()).isEmpty();
    assertThat(lines.subList(afterFirst.size(), lines.size()))
        .as("runs that find nothing new write no journal line, read lines included")
        .extracting(line -> line.outcome() + " " + line.detail())
        .isEmpty();
  }

  /** The journal, counting how often it is read back (#581). */
  private static final class CountingJournal implements AdmissionJournal {
    private final AdmissionJournal delegate;
    private final java.util.concurrent.atomic.AtomicInteger reads =
        new java.util.concurrent.atomic.AtomicInteger();

    CountingJournal(AdmissionJournal delegate) {
      this.delegate = delegate;
    }

    @Override
    public void record(Entry entry) {
      delegate.record(entry);
    }

    @Override
    public Optional<List<Entry>> read() {
      reads.incrementAndGet();
      return delegate.read();
    }

    @Override
    public java.util.OptionalInt redactBelow(String segment, long epoch) {
      return delegate.redactBelow(segment, epoch);
    }

    @Override
    public boolean canRedact() {
      return delegate.canRedact();
    }
  }

  private int journalReadsOfASecondRebuild(int pins) {
    var fresh = new LegacySummaryRebuildTest();
    fresh.consolidateWithPrivacyOff();
    var summaries = fresh.mixed();
    assertThat(summaries).as("the fixture has summaries to keep").hasSizeGreaterThanOrEqualTo(pins);
    for (var summary : summaries.subList(0, pins)) {
      fresh
          .memory
          .engine()
          .remember(
              summary.withMetadata(LifecycleMaintenance.PINNED_KEY, "true"),
              EMBEDDER.embed(summary.content()));
    }
    fresh.privacyOn();
    var journal = new CountingJournal(AdmissionJournal.inMemory(fresh.lines));
    fresh.memory.engine().admissionJournal(journal);
    var first = fresh.memory.rebuildLegacySummaries(USER, TEAM, fresh::tier);
    assertThat(first.kept()).hasSize(pins);
    journal.reads.set(0);
    fresh.memory.rebuildLegacySummaries(USER, TEAM, fresh::tier);
    var reads = journal.reads.get();
    fresh.memory.close();
    return reads;
  }

  @Test
  void aRebuildReadsTheJournalOnceHoweverManySummariesItKeeps() {
    // #581: the refusal check read the whole journal once per kept summary, under the write lock.
    // A rebuild that keeps two summaries must read it no more often than one that keeps one.
    assertThat(journalReadsOfASecondRebuild(2)).isEqualTo(journalReadsOfASecondRebuild(1));
  }

  @Test
  void aKeptSummaryWhoseReDerivedSectionsChangeIsJournalledAgain() {
    // #581: the refusal names the re-derived sections; a run that re-derives other sections than
    // the
    // last refusal named says something new, so its line is written.
    consolidateWithPrivacyOff();
    var pinned = mixed().getFirst();
    memory
        .engine()
        .remember(
            pinned.withMetadata(LifecycleMaintenance.PINNED_KEY, "true"),
            EMBEDDER.embed(pinned.content()));
    privacyOn();
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    // The same refusal, naming sections this run will not re-derive.
    lines.add(
        new AdmissionJournal.Entry(
            1_000_000L,
            LATER,
            TEAM.segmentKey(),
            pinned.id(),
            AdmissionJournal.Outcome.REFUSED,
            Optional.empty(),
            Optional.empty(),
            Optional.of("some-other-section"),
            "compaction kept this memory: pinned",
            Optional.of(com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION),
            Optional.empty(),
            0L));
    var rebuilt = memory.rebuildLegacySummaries(USER, TEAM, this::tier);
    assertThat(rebuilt.derived()).as("this run re-derives sections").isNotEmpty();
    assertThat(lines)
        .filteredOn(line -> line.outcome() == AdmissionJournal.Outcome.REFUSED)
        .filteredOn(line -> line.recordId().equals(pinned.id()))
        .hasSize(2);
  }

  @Test
  void aWriteTheBatchItselfMakesReArmsALaterSummarysRefusal() {
    // Review of #622: retiring one summary in the batch can write a later summary of the same batch
    // (a STALE_SOURCE cascade under the FLAG policy). That write re-arms the later summary's
    // refusal in the same run, as it did when the journal was read per summary.
    memory.engine().derivedSourcePolicy(com.integrallis.memory.api.model.DerivedSourcePolicy.FLAG);
    consolidateWithPrivacyOff();
    var legacy = mixed();
    var order = memory.engine().records(TEAM).stream().map(MemoryRecord::id).toList();
    MemoryRecord source = null;
    MemoryRecord derived = null;
    for (var r : legacy) {
      for (var s : legacy) {
        if (com.integrallis.memory.api.model.Derivation.sourceIdsOf(r).contains(s.id())
            && order.indexOf(s.id()) < order.indexOf(r.id())) {
          source = s;
          derived = r;
        }
      }
    }
    assertThat(derived).as("a legacy summary derived from an earlier legacy summary").isNotNull();
    for (var r : List.of(source, derived)) {
      memory
          .engine()
          .remember(
              r.withMetadata(LifecycleMaintenance.PINNED_KEY, "true"), EMBEDDER.embed(r.content()));
    }
    privacyOn();
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    memory.rebuildLegacySummaries(USER, TEAM, this::tier);
    memory.rebuildLegacySummaries(USER, TEAM, this::tier);
    var unpinned = memory.engine().get(TEAM, source.id()).orElseThrow();
    memory
        .engine()
        .remember(
            unpinned.withMetadata(LifecycleMaintenance.PINNED_KEY, "false"),
            EMBEDDER.embed(unpinned.content()));
    memory.rebuildLegacySummaries(USER, TEAM, this::tier);
    var derivedId = derived.id();
    assertThat(lines)
        .filteredOn(line -> line.recordId().equals(derivedId))
        .filteredOn(line -> line.outcome() == AdmissionJournal.Outcome.REFUSED)
        .as("the refusal is re-armed by the STALE_SOURCE write the same rebuild made")
        .hasSize(3);
  }

  @Test
  void aKeptSummaryThatChangesIsJournalledAgain() {
    consolidateWithPrivacyOff();
    var pinned = mixed().getFirst();
    memory
        .engine()
        .remember(
            pinned.withMetadata(LifecycleMaintenance.PINNED_KEY, "true"),
            EMBEDDER.embed(pinned.content()));
    privacyOn();
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    memory.rebuildLegacySummaries(USER, TEAM, this::tier);

    // The reason changes: the pin goes, the trust gate now keeps it instead.
    var current = memory.engine().get(TEAM, pinned.id()).orElseThrow();
    memory
        .engine()
        .remember(
            current
                .withoutMetadata(LifecycleMaintenance.PINNED_KEY)
                .withMetadata(Trust.TRUST_KEY, Trust.AUTHORITATIVE.declared()),
            EMBEDDER.embed(current.content()));
    memory.rebuildLegacySummaries(USER, TEAM, this::tier);

    assertThat(lines)
        .as("a new reason is journalled once more")
        .filteredOn(line -> line.outcome() == AdmissionJournal.Outcome.REFUSED)
        .filteredOn(line -> line.recordId().equals(pinned.id()))
        .hasSize(2);
  }

  @Test
  void aKeptSummaryChangedInPlaceForTheSameReasonIsJournalledAgain() {
    consolidateWithPrivacyOff();
    var pinned = mixed().getFirst();
    memory
        .engine()
        .remember(
            pinned.withMetadata(LifecycleMaintenance.PINNED_KEY, "true"),
            EMBEDDER.embed(pinned.content()));
    privacyOn();
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    memory.rebuildLegacySummaries(USER, TEAM, this::tier);

    // Same id, same recordedAt, still pinned: only its metadata changes (#568 review).
    var current = memory.engine().get(TEAM, pinned.id()).orElseThrow();
    memory
        .engine()
        .remember(current.withMetadata("note", "edited"), EMBEDDER.embed(current.content()));
    memory.rebuildLegacySummaries(USER, TEAM, this::tier);

    assertThat(lines)
        .as("a change since the last refusal re-arms it, whatever the clocks say")
        .filteredOn(line -> line.outcome() == AdmissionJournal.Outcome.REFUSED)
        .filteredOn(line -> line.recordId().equals(pinned.id()))
        .hasSize(2);
  }

  @Test
  void withAgentPrivacyOffThereIsNothingToRebuildAndAnAgentMayNotAsk() {
    consolidateWithPrivacyOff();
    assertThatThrownBy(() -> memory.rebuildLegacySummaries(USER, TEAM, this::tier))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("agent privacy is off");
    assertThat(mixed()).isNotEmpty();

    privacyOn();
    assertThatThrownBy(() -> memory.rebuildLegacySummaries(ALPHA, TEAM, this::tier))
        .isInstanceOf(
            com.integrallis.memory.security.SecuredMemoryStore.AccessDeniedException.class);
    assertThat(mixed()).isNotEmpty();
  }

  @Test
  void aWritePolicyThatDoesNotLetConsolidationRetireRefusesTheRebuildAndChangesNothing() {
    consolidateWithPrivacyOff();
    privacyOn();
    var legacy = mixed();
    var before = memory.engine().records(TEAM).size();
    memory
        .engine()
        .writePolicies(
            com.integrallis.memory.api.admission.WritePolicies.of(
                com.integrallis.memory.api.admission.WritePolicy.of("ALL", "HUMAN,AGENT"),
                Map.of()));

    var outcome = memory.rebuildLegacySummaries(USER, TEAM, this::tier);

    assertThat(outcome.refused()).isPresent();
    assertThat(outcome.retired()).isEmpty();
    assertThat(outcome.derived()).isEmpty();
    assertThat(mixed()).hasSameSizeAs(legacy);
    assertThat(memory.engine().records(TEAM)).hasSize(before);
  }
}
