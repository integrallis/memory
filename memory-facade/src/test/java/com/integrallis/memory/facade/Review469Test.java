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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.security.Visibility;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Adversarial review of #469: write paths that admit outside SecuredMemoryStore.admit. */
class Review469Test {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[4];
          v[Math.floorMod(text.hashCode(), 4)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build();

  @AfterEach
  void close() {
    memory.close();
  }

  private void agentPrivate() {
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
  }

  private static MemoryRecord claim(String id, String agent, String text) {
    return MemoryRecord.create(
        id,
        JORDAN.withAgent(agent),
        "semantic",
        text,
        Map.of("authority", "AGENT", "subject", "release", "predicate", "date"),
        T0);
  }

  private boolean open(String id) {
    return memory.engine().get(JORDAN, id).orElseThrow().validity().isOpenValidity();
  }

  /**
   * SecuredMemoryStore.supersede calls store.supersede without admittingAs: the replacement is
   * admitted against the whole segment, so a coder replacing its own memory with a claim closes the
   * planner's private claim.
   */
  @Test
  void aSupersedeReplacementDoesNotCloseAnotherAgentsPrivateClaim() {
    agentPrivate();
    memory.remember(PLANNER, claim("p1", "planner", "Release is Friday."));
    memory.remember(
        CODER,
        MemoryRecord.create(
            "c1",
            JORDAN.withAgent("coder"),
            "semantic",
            "Coder scratch.",
            Map.of("authority", "AGENT"),
            T0));
    var decision =
        memory.supersede(
            CODER,
            JORDAN.withAgent("coder"),
            "c1",
            null,
            claim("c2", "coder", "Release is Monday."));
    assertThat(open("p1")).as("planner's claim after coder's supersede: " + decision).isTrue();
    assertThat(decision.toString()).doesNotContain("p1");
  }

  /**
   * Review of #469 (F3), inverted to pin the decision: with isolation off, admission still compares
   * a candidate only with what the writer may WRITE, and WRITE includes clearance and visibility.
   * An agent's claim no longer closes a CONFIDENTIAL incumbent it cannot write: closing a record
   * you cannot write was a privilege escalation. Before #469 it did.
   */
  @Test
  void withIsolationOffAClaimDoesNotCloseAConfidentialIncumbentTheWriterCannotWrite() {
    memory.remember(Principal.user("jordan", "acme"), confidential("u1", "Release is Friday."));
    memory.remember(CODER, claim("c1", "coder", "Release is Monday."));
    assertThat(open("u1")).as("a confidential incumbent the coder cannot write").isTrue();
    assertThat(open("c1")).isTrue();
  }

  /**
   * The same rule's consequence for deduplication (F3): a record the writer cannot write is not
   * compared with, so the same text from that writer is stored again rather than reported as a
   * duplicate of it (which would also tell the writer the record exists).
   */
  @Test
  void aDuplicateOfARecordTheWriterCannotWriteIsStoredAgain() {
    memory.remember(Principal.user("jordan", "acme"), confidential("u1", "Release is Friday."));
    var decision =
        memory.remember(
            CODER,
            MemoryRecord.create(
                "c1",
                JORDAN,
                "semantic",
                "Release is Friday.",
                Map.of("authority", "AGENT", "subject", "release", "predicate", "date"),
                T0));
    assertThat(decision)
        .isInstanceOf(com.integrallis.memory.api.admission.AdmissionDecision.Admitted.class);
    assertThat(decision.toString()).doesNotContain("u1");
    assertThat(memory.engine().get(JORDAN, "c1")).isPresent();
    assertThat(open("u1")).isTrue();
  }

  private static MemoryRecord confidential(String id, String text) {
    return MemoryRecord.create(
            id,
            JORDAN,
            "semantic",
            text,
            Map.of("authority", "HUMAN", "subject", "release", "predicate", "date"),
            T0)
        .withAccess(
            new AccessPolicy(
                Visibility.SEGMENT, Sensitivity.CONFIDENTIAL, Optional.empty(), List.of()));
  }

  /**
   * A task note keeps a claim's subject and predicate (TaskScope.note(MemoryRecord)); a successful
   * task promotes it through WorkingMemorySessions.promote, which calls the engine's admit with no
   * admittingAs view: the coder's task closes the planner's private claim.
   */
  @Test
  void aTaskNotePromotedOnSuccessDoesNotCloseAnotherAgentsPrivateClaim() {
    agentPrivate();
    memory.remember(PLANNER, claim("p1", "planner", "Release is Friday."));
    try (var task = memory.openTask(CODER, JORDAN.withAgent("coder"), TaskOptions.defaults())) {
      task.note(claim("c1", "coder", "Release is Monday."));
      task.succeed();
    }
    assertThat(open("p1")).as("planner's claim after the coder's task promoted").isTrue();
  }
}
