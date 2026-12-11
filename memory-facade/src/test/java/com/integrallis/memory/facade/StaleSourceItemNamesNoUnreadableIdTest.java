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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #685: a review item never names a record its reader may not read. A {@code STALE_SOURCE} item
 * named the retired source in its evidence and the derived record's sources in {@code derivedFrom},
 * and the queue checked only that the item's candidate was in a scope the reader acts for. So a
 * caller citing a record it could not read (through {@code sourceId} or {@code derivedFrom}) was
 * told when that record was retired, and by which id; and a reader of a fact who may not read its
 * source read the source's id in the item.
 */
class StaleSourceItemNamesNoUnreadableIdTest {

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[16];
          v[Math.floorMod(text.hashCode(), 16)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build();

  @AfterEach
  void close() {
    memory.close();
  }

  private static MemoryRecord record(
      String id, MemoryScope scope, String content, WriteAuthority authority, String... meta) {
    var metadata = new java.util.HashMap<String, String>();
    metadata.put(WriteAuthority.KEY, authority.name());
    for (var i = 0; i < meta.length; i += 2) {
      metadata.put(meta[i], meta[i + 1]);
    }
    return MemoryRecord.create(id, scope, "semantic", content, Map.copyOf(metadata), T0);
  }

  private List<ReviewItem> everyItem(Principal who, MemoryScope scope) {
    var items = new ArrayList<ReviewItem>();
    for (var status : ReviewItem.Status.values()) {
      items.addAll(memory.reviewItems(who, scope, status));
    }
    return items;
  }

  private static String named(ReviewItem item) {
    return String.join(
        "|",
        item.candidateId(),
        item.incumbentId().orElse(""),
        String.join(",", item.derivedFrom()),
        item.evidence());
  }

  private static final MemoryScope TEAM = MemoryScope.of("acme", "team");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "team");
  private static final Principal WORKER = Principal.agent("worker", "acme", "team");
  private static final MemoryScope PLANNER_SCOPE = TEAM.withAgent("planner");
  private static final MemoryScope WORKER_SCOPE = TEAM.withAgent("worker");

  /** Agent privacy on, the planner's memory written, under {@code policy}. */
  private void plannerKeepsAPrivateMemory(DerivedSourcePolicy policy) {
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
    memory.engine().derivedSourcePolicy(policy);
    memory.remember(
        PLANNER,
        record(
            "plan-private", PLANNER_SCOPE, "The launch moves to Thursday.", WriteAuthority.AGENT));
  }

  private com.integrallis.memory.api.admission.AdmissionDecision workerCites(
      String id, String content, String sources) {
    return memory.remember(
        WORKER,
        record(
            id, WORKER_SCOPE, content, WriteAuthority.AGENT, SourceLayer.SOURCE_ID_KEY, sources));
  }

  /**
   * The owner's decision on #693 (2026-12-08): a citation of a record the writer may not read is
   * stored as written, admitted exactly as a citation of an id nothing holds, and inert: retiring
   * the hidden record raises no item, flags nothing and names nothing to the writer.
   */
  @Test
  void anIsolatedAgentCitingAPlannerPrivateIdLearnsNothingWhenItIsRetired() {
    plannerKeepsAPrivateMemory(DerivedSourcePolicy.FLAG);
    var hidden = workerCites("worker-fact", "The worker noted a schedule change.", "plan-private");
    var missing = workerCites("worker-other", "The worker noted a holiday.", "never-stored");
    assertThat(memory.get(WORKER, WORKER_SCOPE, "plan-private")).isEmpty();
    assertThat(hidden.getClass())
        .as("admitted exactly as a citation of a missing id")
        .isEqualTo(missing.getClass())
        .isEqualTo(com.integrallis.memory.api.admission.AdmissionDecision.Admitted.class);

    assertThat(
            memory.invalidate(PLANNER, PLANNER_SCOPE, "plan-private", InvalidationReason.RETRACTED))
        .isTrue();

    assertThat(everyItem(WORKER, WORKER_SCOPE))
        .as("no item the worker sees names the planner's id")
        .noneMatch(item -> named(item).contains("plan-private"))
        .as("and none was raised for its citation of a record it could not read")
        .noneMatch(item -> item.candidateId().equals("worker-fact"));
    assertThat(memory.engine().reviewItems(TEAM, ReviewItem.Status.OPEN))
        .as("no item is raised at all for that citation")
        .noneMatch(item -> item.candidateId().equals("worker-fact"));
    var stored = memory.engine().get(WORKER_SCOPE, "worker-fact").orElseThrow();
    assertThat(stored.metadata())
        .as("stored exactly as written, and not marked stale by a source it never read")
        .containsEntry(SourceLayer.SOURCE_ID_KEY, "plan-private")
        .doesNotContainKey(Derivation.STALE_SOURCE_KEY);
    assertThat(stored.validity().isOpenValidity()).isTrue();
  }

  /**
   * Under retire-exclusive, a derived record whose every live source is retired is retired. A
   * hidden citation must count as a missing one there too, or whether the record survives its
   * readable source's retirement would tell the writer the hidden record is still current.
   */
  @Test
  void aHiddenCitationKeepsNothingCurrentThatAMissingOneWouldNot() {
    plannerKeepsAPrivateMemory(DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    memory.remember(WORKER, record("own-a", WORKER_SCOPE, "Note A.", WriteAuthority.AGENT));
    memory.remember(WORKER, record("own-b", WORKER_SCOPE, "Note B.", WriteAuthority.AGENT));
    workerCites("cites-hidden", "Derived from A.", "own-a,plan-private");
    workerCites("cites-missing", "Derived from B.", "own-b,never-stored");

    memory.invalidate(WORKER, WORKER_SCOPE, "own-a", InvalidationReason.RETRACTED);
    memory.invalidate(WORKER, WORKER_SCOPE, "own-b", InvalidationReason.RETRACTED);

    var hidden = memory.engine().get(WORKER_SCOPE, "cites-hidden").orElseThrow();
    var missing = memory.engine().get(WORKER_SCOPE, "cites-missing").orElseThrow();
    assertThat(hidden.validity().isOpenValidity())
        .as("the hidden, still-current source keeps the record no more current than a missing one")
        .isEqualTo(missing.validity().isOpenValidity())
        .isFalse();
  }

  /**
   * Review of #693: the writer reads its citations back exactly as it wrote them, a hidden id and a
   * missing one alike, so read-back cannot tell them apart; any other reader who may not read the
   * hidden record is shown the citation without it.
   */
  @Test
  void theWriterReadsItsCitationsAsWrittenAndOthersReadThemRedacted() {
    plannerKeepsAPrivateMemory(DerivedSourcePolicy.FLAG);
    memory
        .secured()
        .isolation(
            new IsolationPolicy(
                false,
                false,
                true,
                List.of(
                    new com.integrallis.memory.api.security.AgentGrant("auditor", "worker", 10))));
    workerCites("worker-fact", "The worker noted a schedule change.", "plan-private,never-stored");

    assertThat(memory.get(WORKER, WORKER_SCOPE, "worker-fact").orElseThrow().metadata())
        .as("the writer is shown its citation as written")
        .containsEntry(SourceLayer.SOURCE_ID_KEY, "plan-private,never-stored")
        .doesNotContainKey(com.integrallis.memory.api.provenance.EngineProvenance.CITED_AS);
    assertThat(
            memory
                .get(Principal.agent("auditor", "acme", "team"), WORKER_SCOPE, "worker-fact")
                .orElseThrow()
                .metadata())
        .as("another reader who may not read the planner's record is shown only the missing id")
        .containsEntry(SourceLayer.SOURCE_ID_KEY, "never-stored");
    assertThat(
            memory
                .get(Principal.user("team", "acme"), WORKER_SCOPE, "worker-fact")
                .orElseThrow()
                .metadata())
        .as("a reader of both records reads the citation as written")
        .containsEntry(SourceLayer.SOURCE_ID_KEY, "plan-private,never-stored")
        .doesNotContainKey(com.integrallis.memory.api.provenance.EngineProvenance.CITED_AS);
  }

  /**
   * Review of #693: an id nothing holds when the writer cites it, and that a record the writer may
   * not read takes later, is judged against the writer when that record is retired; otherwise a
   * writer could cite guessed ids ahead and learn when a hidden record took one.
   */
  @Test
  void anIdCitedBeforeAHiddenRecordTakesItStaysInert() {
    plannerKeepsAPrivateMemory(DerivedSourcePolicy.FLAG);
    workerCites("worker-fact", "The worker noted a schedule change.", "plan-later");
    memory.remember(
        PLANNER,
        record("plan-later", PLANNER_SCOPE, "The launch moves to Friday.", WriteAuthority.AGENT));

    memory.invalidate(PLANNER, PLANNER_SCOPE, "plan-later", InvalidationReason.RETRACTED);

    assertThat(memory.engine().get(WORKER_SCOPE, "worker-fact").orElseThrow().metadata())
        .doesNotContainKey(Derivation.STALE_SOURCE_KEY);
    assertThat(everyItem(WORKER, WORKER_SCOPE))
        .noneMatch(item -> item.candidateId().equals("worker-fact"))
        .noneMatch(item -> named(item).contains("plan-later"));
  }

  /** A citation a replace adds is held to the same rule as one an admission carries. */
  @Test
  void aCitationAddedByAReplaceIsInertToo() {
    plannerKeepsAPrivateMemory(DerivedSourcePolicy.FLAG);
    memory.remember(
        WORKER,
        record("worker-fact", WORKER_SCOPE, "The worker noted a change.", WriteAuthority.AGENT));
    memory.supersede(
        WORKER,
        WORKER_SCOPE,
        "worker-fact",
        null,
        record(
            "worker-fact-2",
            WORKER_SCOPE,
            "The worker noted a schedule change.",
            WriteAuthority.AGENT,
            SourceLayer.SOURCE_ID_KEY,
            "plan-private"));

    memory.invalidate(PLANNER, PLANNER_SCOPE, "plan-private", InvalidationReason.RETRACTED);

    assertThat(memory.engine().get(WORKER_SCOPE, "worker-fact-2").orElseThrow().metadata())
        .containsEntry(SourceLayer.SOURCE_ID_KEY, "plan-private")
        .doesNotContainKey(Derivation.STALE_SOURCE_KEY);
    assertThat(memory.engine().reviewItems(TEAM, ReviewItem.Status.OPEN))
        .noneMatch(item -> item.candidateId().equals("worker-fact-2"));
  }

  /**
   * Review of #693: the source-span validator re-read a cited source's text, so a fact citing a
   * hidden record came back confirmed or unresolvable by what the hidden record says. Looked up as
   * the fact cites it, an inert citation resolves as a missing source, whatever the text.
   */
  @Test
  void theSourceSpanValidatorResolvesAnInertCitationAsAMissingSource() {
    plannerKeepsAPrivateMemory(DerivedSourcePolicy.FLAG);
    workerCites("says-thursday", "The launch moves to Thursday.", "plan-private");
    workerCites("says-friday", "The launch moves to Friday.", "plan-private");
    workerCites("cites-missing", "The launch moves to Thursday!", "never-stored");
    var validator =
        com.integrallis.memory.core.validation.SourceSpanValidator.citing(memory.engine()::cited);

    var outcomes =
        java.util.stream.Stream.of("says-thursday", "says-friday", "cites-missing")
            .map(id -> memory.engine().get(WORKER_SCOPE, id).orElseThrow())
            .map(record -> validator.validate(record, T0).outcome())
            .toList();

    assertThat(outcomes)
        .containsExactly(
            com.integrallis.memory.api.provenance.Validation.Outcome.UNRESOLVABLE,
            com.integrallis.memory.api.provenance.Validation.Outcome.UNRESOLVABLE,
            com.integrallis.memory.api.provenance.Validation.Outcome.UNRESOLVABLE);
  }

  /** Once the writer may read the cited record, the citation is live. */
  @Test
  void theCitationBecomesLiveOnceTheWriterMayReadTheRecord() {
    plannerKeepsAPrivateMemory(DerivedSourcePolicy.FLAG);
    workerCites("worker-fact", "The worker noted a schedule change.", "plan-private");
    memory
        .secured()
        .isolation(
            new IsolationPolicy(
                false,
                false,
                true,
                List.of(
                    new com.integrallis.memory.api.security.AgentGrant("worker", "planner", 10))));
    assertThat(memory.get(WORKER, PLANNER_SCOPE, "plan-private")).isPresent();

    memory.invalidate(PLANNER, PLANNER_SCOPE, "plan-private", InvalidationReason.RETRACTED);

    assertThat(memory.engine().get(WORKER_SCOPE, "worker-fact").orElseThrow().metadata())
        .containsEntry(Derivation.STALE_SOURCE_KEY, "plan-private");
    assertThat(everyItem(WORKER, WORKER_SCOPE))
        .anyMatch(
            item ->
                item.kind() == ReviewItem.Kind.STALE_SOURCE
                    && item.candidateId().equals("worker-fact")
                    && item.evidence().contains("plan-private"));
  }

  @Test
  void aReaderOfTheFactButNotOfItsSourceIsNotShownTheSourcesId() {
    var scope = MemoryScope.of("acme", "dana");
    var user = Principal.user("dana", "acme");
    var service = Principal.service("svc", "acme", "dana");
    memory.engine().derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    memory.remember(
        user,
        record("src-pii", scope, "Page the night desk at 415-555-0171.", WriteAuthority.HUMAN));
    memory.remember(
        user,
        record(
            "fact-1",
            scope,
            "The night desk takes pages.",
            WriteAuthority.HUMAN,
            SourceLayer.SOURCE_ID_KEY,
            "src-pii"));
    // Derived in turn from the fact: its item names the retired source only in its evidence.
    memory.remember(
        user,
        record(
            "fact-2",
            scope,
            "Pages reach the night desk.",
            WriteAuthority.HUMAN,
            SourceLayer.SOURCE_ID_KEY,
            "fact-1"));
    assertThat(memory.get(service, scope, "src-pii")).as("above its clearance").isEmpty();
    assertThat(memory.get(service, scope, "fact-1")).isPresent();

    memory.invalidate(user, scope, "src-pii", InvalidationReason.RETRACTED);

    var userItems = memory.reviewItems(user, scope, ReviewItem.Status.OPEN);
    assertThat(userItems)
        .as("the user, who read the source, sees the item naming it")
        .anyMatch(
            item ->
                item.kind() == ReviewItem.Kind.STALE_SOURCE
                    && item.candidateId().equals("fact-1")
                    && item.derivedFrom().contains("src-pii")
                    && item.evidence().contains("src-pii"));
    var serviceItems = memory.reviewItems(service, scope, ReviewItem.Status.OPEN);
    assertThat(serviceItems)
        .as("the service sees the items about the facts it reads")
        .anyMatch(item -> item.candidateId().equals("fact-1"))
        .anyMatch(item -> item.candidateId().equals("fact-2"));
    assertThat(serviceItems)
        .as("but not the source's id, in derivedFrom or in the evidence")
        .allMatch(
            item ->
                !named(item).contains("src-pii")
                    && (item.candidateId().startsWith("fact-")
                        == item.evidence().equals(Memory.WITHHELD_EVIDENCE)));
  }

  @Test
  void anItemAboutARecordAboveTheReadersClearanceIsNotShown() {
    var scope = MemoryScope.of("acme", "dana");
    var user = Principal.user("dana", "acme");
    var service = Principal.service("svc", "acme", "dana");
    memory.engine().derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    memory.remember(user, record("src-2", scope, "The desk moved.", WriteAuthority.HUMAN));
    memory.remember(
        user,
        record(
            "fact-pii",
            scope,
            "The desk number is 415-555-0172.",
            WriteAuthority.HUMAN,
            SourceLayer.SOURCE_ID_KEY,
            "src-2"));
    assertThat(memory.get(service, scope, "fact-pii")).isEmpty();

    memory.invalidate(user, scope, "src-2", InvalidationReason.RETRACTED);

    assertThat(memory.reviewItems(user, scope, ReviewItem.Status.OPEN))
        .anyMatch(item -> item.candidateId().equals("fact-pii"));
    assertThat(everyItem(service, scope))
        .as("the queue checks the reader may read the candidate, not only its scope")
        .noneMatch(item -> named(item).contains("fact-pii"));
  }

  @Test
  void aRestatementCannotBorrowTheHeldFactsCitationPermissions() {
    var scope = MemoryScope.of("acme", "dana");
    var user = Principal.user("dana", "acme");
    var service = Principal.service("svc", "acme", "dana");
    memory.engine().derivedSourcePolicy(DerivedSourcePolicy.FLAG);
    memory.remember(
        user, record("src-public", scope, "The night desk takes pages.", WriteAuthority.HUMAN));
    memory.remember(
        user,
        record("src-pii", scope, "Page the night desk at 415-555-0171.", WriteAuthority.HUMAN));
    assertThat(memory.get(service, scope, "src-pii")).isEmpty();
    memory.remember(
        user,
        record(
            "user-fact",
            scope,
            "The night desk takes pages.",
            WriteAuthority.HUMAN,
            "subject",
            "desk",
            "predicate",
            "takes",
            "object",
            "pages",
            SourceLayer.SOURCE_ID_KEY,
            "src-public"));
    memory.remember(
        service,
        record(
            "service-fact",
            scope,
            "The night desk takes pages.",
            WriteAuthority.HUMAN,
            "subject",
            "desk",
            "predicate",
            "takes",
            "object",
            "pages",
            SourceLayer.SOURCE_ID_KEY,
            "src-pii"));
    assertThat(memory.engine().get(scope, "service-fact").orElseThrow().metadata())
        .as("the restatement retains its own citation instead of losing it during deduplication")
        .containsEntry(SourceLayer.SOURCE_ID_KEY, "src-pii");
    assertThat(memory.engine().get(scope, "user-fact").orElseThrow().metadata())
        .containsEntry(SourceLayer.SOURCE_ID_KEY, "src-public");
    memory.invalidate(user, scope, "src-pii", InvalidationReason.RETRACTED);
    assertThat(memory.engine().get(scope, "user-fact").orElseThrow().metadata())
        .as("a lower-clearance restatement must not activate its citation under the earlier writer")
        .doesNotContainKey(Derivation.STALE_SOURCE_KEY);
    assertThat(memory.engine().reviewItems(scope, ReviewItem.Status.OPEN))
        .noneMatch(
            item ->
                item.candidateId().equals("user-fact")
                    || item.candidateId().equals("service-fact"));
  }

  @Test
  void theSameWriterStillCombinesDocumentCitations() {
    var scope = MemoryScope.of("acme", "dana");
    var user = Principal.user("dana", "acme");
    for (var id : List.of("first", "second")) {
      memory.remember(
          user, record("source-" + id, scope, "Desk source " + id, WriteAuthority.HUMAN));
      memory.remember(
          user,
          record(
              "fact-" + id,
              scope,
              "The night desk takes pages.",
              WriteAuthority.HUMAN,
              "subject",
              "desk",
              "predicate",
              "takes",
              "object",
              "pages",
              SourceLayer.SOURCE_ID_KEY,
              "source-" + id));
    }
    assertThat(memory.engine().get(scope, "fact-first").orElseThrow().metadata())
        .containsEntry(SourceLayer.SOURCE_ID_KEY, "source-first,source-second");
    assertThat(memory.engine().get(scope, "fact-second")).isEmpty();
  }
}
