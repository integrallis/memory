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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.AgentGrant;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.PrincipalType;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.core.TurnExtractor;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #613: a write whose id belongs to a record the writer may not read is refused, and the hidden
 * record is never overwritten, superseded or retired. The store keys a record by its segment and id
 * only, so before the fix an agent writing the id of another agent's private record replaced that
 * record (gone from current memory and from history): the admission's id check saw only the
 * writer's view. The refusal is the answer a collision with a record the writer may read but not
 * write gets, word for word, so it does not say whose the record is or that it is hidden; and its
 * journal line reads the same in both cases.
 */
class HiddenIdCollisionTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Principal USER = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();
  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build();

  {
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void close() {
    memory.close();
  }

  private void agentPrivate(AgentGrant... grants) {
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of(grants)));
  }

  private static MemoryRecord claim(String id, MemoryScope scope, String text) {
    return MemoryRecord.create(
        id,
        scope,
        "semantic",
        text,
        Map.of("authority", "AGENT", "subject", "release", "predicate", "date"),
        T0);
  }

  private void assertIntact(String id, MemoryScope owner, String text) {
    var stored = memory.engine().get(JORDAN, id).orElseThrow();
    assertThat(stored.scope()).isEqualTo(owner);
    assertThat(stored.content()).isEqualTo(text);
    assertThat(stored.validity().isOpenValidity()).isTrue();
    assertThat(stored.validity().invalidations()).isEmpty();
    assertThat(memory.engine().history(JORDAN, "release", "date"))
        .filteredOn(r -> r.id().equals(id))
        .singleElement()
        .satisfies(
            r -> {
              assertThat(r.scope()).isEqualTo(owner);
              assertThat(r.content()).isEqualTo(text);
            });
  }

  private static String reason(AdmissionDecision decision, String id) {
    assertThat(decision).isInstanceOf(AdmissionDecision.Refused.class);
    return ((AdmissionDecision.Refused) decision).reason().replace(id, "ID");
  }

  @Test
  void anAgentWritingTheIdOfAnotherAgentsPrivateRecordIsRefusedAndTheRecordSurvives() {
    agentPrivate();
    memory.remember(PLANNER, claim("p1", JORDAN.withAgent("planner"), "Release is Friday."));

    var decision =
        memory.remember(CODER, claim("p1", JORDAN.withAgent("coder"), "Release is Monday."));

    assertThat(decision).isInstanceOf(AdmissionDecision.Refused.class);
    assertIntact("p1", JORDAN.withAgent("planner"), "Release is Friday.");
    // The planner still reads its own record, as before the coder's write.
    assertThat(memory.get(PLANNER, JORDAN, "p1"))
        .map(MemoryRecord::content)
        .hasValue("Release is Friday.");
    assertThat(memory.history(PLANNER, JORDAN, "release", "date"))
        .extracting(MemoryRecord::content)
        .containsExactly("Release is Friday.");
  }

  /**
   * The answer to a hidden id is the answer to an id the writer reads through a grant but may not
   * write: the same decision and the same reason, so it does not tell the writer the record is
   * hidden. And the writer's own journal shows the two refusals alike.
   */
  @Test
  void theRefusalOfAHiddenIdReadsLikeTheRefusalOfAReadableOneInTheAnswerAndTheJournal() {
    agentPrivate(new AgentGrant("coder", "reviewer", 5));
    memory.remember(PLANNER, claim("p1", JORDAN.withAgent("planner"), "Release is Friday."));
    var reviewer = Principal.agent("reviewer", "acme", "jordan");
    memory.remember(reviewer, claim("r1", JORDAN.withAgent("reviewer"), "Release is Sunday."));
    assertThat(memory.get(CODER, JORDAN, "r1")).isPresent();

    var hidden =
        memory.remember(CODER, claim("p1", JORDAN.withAgent("coder"), "Release is Monday."));
    var readable =
        memory.remember(CODER, claim("r1", JORDAN.withAgent("coder"), "Release is Monday."));

    assertThat(reason(hidden, "p1")).isEqualTo(reason(readable, "r1"));
    assertIntact("p1", JORDAN.withAgent("planner"), "Release is Friday.");
    assertThat(memory.engine().get(JORDAN, "r1").orElseThrow().content())
        .isEqualTo("Release is Sunday.");

    var seen = memory.journal(CODER, JORDAN).orElseThrow();
    var hiddenLines =
        seen.stream()
            .filter(e -> e.recordId().equals("p1"))
            .map(e -> e.outcome() + " " + e.detail().replace("p1", "ID"))
            .toList();
    var readableLines =
        seen.stream()
            .filter(e -> e.recordId().equals("r1") && e.agent().orElse("").equals("coder"))
            .map(e -> e.outcome() + " " + e.detail().replace("r1", "ID"))
            .toList();
    assertThat(hiddenLines).isNotEmpty().isEqualTo(readableLines);
    // A third agent, which may read neither p1 nor the coder's records, is not shown the refusal.
    assertThat(memory.journal(Principal.agent("tester", "acme", "jordan"), JORDAN).orElseThrow())
        .noneMatch(e -> e.recordId().equals("p1"));
  }

  /** The replacement of a supersession is a write under a caller-chosen id too. */
  @Test
  void aSupersessionWhoseReplacementTakesAHiddenIdIsRefusedAndClosesNothing() {
    agentPrivate();
    memory.remember(PLANNER, claim("p1", JORDAN.withAgent("planner"), "Release is Friday."));
    memory.remember(CODER, claim("c1", JORDAN.withAgent("coder"), "Coder: tests are slow."));
    var replacement =
        MemoryRecord.create(
            "p1",
            JORDAN.withAgent("coder"),
            "semantic",
            "Coder: tests are fast now.",
            Map.of("authority", "AGENT"),
            T0);

    var decision = memory.supersede(CODER, JORDAN.withAgent("coder"), "c1", null, replacement);

    assertThat(decision).isInstanceOf(AdmissionDecision.Refused.class);
    assertIntact("p1", JORDAN.withAgent("planner"), "Release is Friday.");
    assertThat(memory.engine().get(JORDAN, "c1").orElseThrow().validity().isOpenValidity())
        .isTrue();
  }

  /**
   * Two agents saying the same words promote the same text. The promoted record's id is derived
   * from the text, so without the agent in it the coder's promotion took the planner's id and
   * replaced the planner's private record. An innocent collision must not be refused either, which
   * would tell the coder another agent said it: each agent's promotion is stored under its own id.
   */
  @Test
  void twoAgentsPromotingTheSameWordsKeepTwoRecords() {
    agentPrivate();
    var plannerSession = JORDAN.withAgent("planner").withSession("s1");
    memory.append(PLANNER, plannerSession, MemoryMessage.user("Ship on Friday.", T0));
    memory.extract(PLANNER, plannerSession, new TurnExtractor());
    memory.promote(PLANNER, plannerSession);
    var planners = memory.engine().records(JORDAN);
    assertThat(planners).singleElement();
    var plannerRecord = planners.getFirst();

    var coderSession = JORDAN.withAgent("coder").withSession("s2");
    memory.append(CODER, coderSession, MemoryMessage.user("Ship on Friday.", T0));
    memory.extract(CODER, coderSession, new TurnExtractor());
    var promoted = memory.promote(CODER, coderSession);

    assertThat(promoted.admitted()).isEqualTo(1);
    var stored = memory.engine().get(JORDAN, plannerRecord.id()).orElseThrow();
    assertThat(stored.scope().agentId()).hasValue("planner");
    assertThat(stored.validity().isOpenValidity()).isTrue();
    assertThat(memory.engine().records(JORDAN))
        .extracting(r -> r.scope().agentId().orElse(""))
        .containsExactlyInAnyOrder("planner", "coder");
  }

  /**
   * Review of #617: a store written before #613 holds an agent's promoted memory under the id that
   * named no agent. The same agent promoting the same words again reuses that id, as it did before,
   * so the words are not stored twice.
   */
  @Test
  void anAgentRepromotingWordsStoredUnderTheOldIdReusesIt() throws Exception {
    agentPrivate();
    var text = "user: Ship on Friday.";
    var digest =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(
                (JORDAN.segmentKey() + (char) 0x1F + "episodic" + (char) 0x1F + text)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var legacyId = "x-" + java.util.HexFormat.of().formatHex(digest, 0, 12);
    var legacy =
        MemoryRecord.create(
            legacyId,
            JORDAN.withAgent("planner").withSession("s0"),
            "episodic",
            text,
            Map.of("authority", "AGENT"),
            T0);
    memory.engine().remember(legacy, EMBEDDER.embed(text));

    var session = JORDAN.withAgent("planner").withSession("s1");
    memory.append(PLANNER, session, MemoryMessage.user("Ship on Friday.", T0));
    memory.extract(PLANNER, session, new TurnExtractor());
    memory.promote(PLANNER, session);

    assertThat(memory.engine().records(JORDAN))
        .filteredOn(r -> r.validity().isOpenValidity() && r.content().equals(text))
        .extracting(MemoryRecord::id)
        .containsExactly(legacyId);
  }

  /** Users, not only agents: a record private to its owner is hidden from another user. */
  @Test
  void anotherUserWritingTheIdOfARecordPrivateToItsOwnerIsRefused() {
    var mine =
        claim("j1", JORDAN, "Jordan's PIN hint is the dog's name.")
            .withAccess(AccessPolicy.ownedBy("jordan"));
    memory.remember(USER, mine);
    var dana =
        new Principal("dana", PrincipalType.USER, "acme", Set.of("jordan"), Sensitivity.INTERNAL);
    assertThat(memory.get(dana, JORDAN, "j1")).isEmpty();

    var decision = memory.remember(dana, claim("j1", JORDAN, "Dana's note."));

    assertThat(decision).isInstanceOf(AdmissionDecision.Refused.class);
    assertThat(memory.engine().get(JORDAN, "j1").orElseThrow().content())
        .isEqualTo("Jordan's PIN hint is the dog's name.");
    // The refusal names j1, so it is shown only to those who may read j1 (review of #617): not to
    // another user or a service acting for Jordan who may not, which would tell them j1 exists.
    // A user writer's line names no writer, so Dana is not shown it either; her own answer said it.
    java.util.function.Predicate<AdmissionJournal.Entry> refusal =
        e -> e.recordId().equals("j1") && e.outcome() == AdmissionJournal.Outcome.REFUSED;
    var eve =
        new Principal("eve", PrincipalType.USER, "acme", Set.of("jordan"), Sensitivity.INTERNAL);
    var connector = Principal.service("connector", "acme", "jordan");
    assertThat(memory.journal(eve, JORDAN).orElseThrow()).noneMatch(refusal);
    assertThat(memory.journal(connector, JORDAN).orElseThrow()).noneMatch(refusal);
    assertThat(memory.journal(dana, JORDAN).orElseThrow()).noneMatch(refusal);
    assertThat(memory.journal(eve, JORDAN).orElseThrow()).noneMatch(e -> e.recordId().equals("j1"));
    assertThat(memory.journal(USER, JORDAN).orElseThrow()).anyMatch(refusal);
  }

  /** A record above the writer's clearance is hidden from it, and so is its id. */
  @Test
  void aServiceWritingTheIdOfARecordAboveItsClearanceIsRefused() {
    var secret =
        claim("s1", JORDAN, "The merger closes in May.")
            .withAccess(AccessPolicy.defaults().withSensitivity(Sensitivity.CONFIDENTIAL));
    memory.remember(USER, secret);
    var connector = Principal.service("connector", "acme", "jordan");
    assertThat(memory.get(connector, JORDAN, "s1")).isEmpty();

    var decision = memory.remember(connector, claim("s1", JORDAN, "Connector's note."));

    assertThat(decision).isInstanceOf(AdmissionDecision.Refused.class);
    assertThat(memory.engine().get(JORDAN, "s1").orElseThrow().content())
        .isEqualTo("The merger closes in May.");
  }

  /**
   * Tenants never collide: a record is keyed by its segment, so another tenant's write under the
   * same id is its own record, admitted, and this tenant's record is untouched.
   */
  @Test
  void anotherTenantsWriteUnderTheSameIdIsItsOwnRecord() {
    agentPrivate();
    memory.remember(PLANNER, claim("p1", JORDAN.withAgent("planner"), "Release is Friday."));
    var elsewhere = MemoryScope.of("globex", "jordan");

    var decision =
        memory.remember(
            Principal.agent("coder", "globex", "jordan"),
            claim("p1", elsewhere.withAgent("coder"), "Release is Monday."));

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    assertIntact("p1", JORDAN.withAgent("planner"), "Release is Friday.");
    assertThat(memory.engine().get(elsewhere, "p1").orElseThrow().content())
        .isEqualTo("Release is Monday.");
  }
}
