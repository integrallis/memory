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
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Review of #454, widened: while agent memories are private, nothing one agent writes may close,
 * verify or name another agent's memory, through admission or through an OKF import. Admission
 * compared a candidate with every record of the segment (exact duplicate, near duplicate, the
 * claim's incumbent), so a plain {@code remember} closed another agent's claim and its decision
 * named the closed record; the import read a concept's history segment-wide and superseded or
 * re-verified what it found.
 */
class AgentPrivateAdmissionTest {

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

  @Test
  void anotherAgentsClaimDoesNotCloseThePlannersPrivateClaimNorNameIt() {
    agentPrivate();
    memory.remember(PLANNER, claim("p1", "planner", "Release is Friday."));

    var decision = memory.remember(CODER, claim("c1", "coder", "Release is Monday."));

    assertThat(open("p1")).isTrue();
    assertThat(decision.toString()).doesNotContain("p1");
    assertThat(open("c1")).isTrue();
  }

  /**
   * Review of #475 (round c): a decision log citing only sources that are absent is refused. A
   * source another agent keeps private counts as absent, so citing it is refused exactly as citing
   * an id that was never stored: the refusal does not reveal that the private memory exists.
   */
  @Test
  void aDecisionCitingAnotherAgentsPrivateMemoryIsRefusedAsIfTheSourceWereMissing() {
    agentPrivate();
    memory.remember(PLANNER, claim("p1", "planner", "Release is Friday."));
    java.util.function.Function<String, String> refusal =
        source -> {
          try {
            memory.remember(
                CODER,
                MemoryRecord.create(
                    "d-" + source,
                    JORDAN.withAgent("coder"),
                    "semantic",
                    "Decided to ship.",
                    Map.of(
                        "authority",
                        "AGENT",
                        com.integrallis.memory.core.types.DecisionLog.RATIONALE_KEY,
                        "because",
                        com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY,
                        source),
                    T0));
            return "admitted";
          } catch (IllegalArgumentException refused) {
            return refused.getMessage().replace(source, "SOURCE");
          }
        };

    assertThat(refusal.apply("p1"))
        .isEqualTo(refusal.apply("never-stored"))
        .isNotEqualTo("admitted");
  }

  /**
   * Review of #469: a caller's derived write citing an id that exists in another segment is treated
   * exactly as one citing an id that exists nowhere, so the answer does not reveal that another
   * tenant or user holds the id.
   */
  @Test
  void aDerivedWriteCitingAnotherSegmentsIdIsTreatedAsCitingAMissingOne() {
    // Each citation is written into its own store holding the same records, so the second write
    // is not answered as a duplicate of the first.
    java.util.function.Function<String, String> outcome =
        source -> {
          try (var fresh =
              Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build()) {
            fresh.remember(
                Principal.user("riley", "acme"),
                MemoryRecord.create(
                    "theirs",
                    MemoryScope.of("acme", "riley"),
                    "semantic",
                    "Riley's private note.",
                    Map.of("authority", "HUMAN"),
                    T0));
            return fresh
                .remember(
                    Principal.user("jordan", "acme"),
                    MemoryRecord.create(
                        "summary",
                        JORDAN,
                        "semantic",
                        "A summary.",
                        Map.of(
                            "authority",
                            "HUMAN",
                            com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY,
                            source),
                        T0))
                .getClass()
                .getSimpleName();
          } catch (IllegalArgumentException refused) {
            return "refused: " + refused.getMessage().replace(source, "SOURCE");
          }
        };

    assertThat(outcome.apply("theirs")).isEqualTo(outcome.apply("nowhere-at-all"));
  }

  @Test
  void withIsolationOffAClaimStillSupersedesAcrossAgentsAsBefore() {
    memory.remember(PLANNER, claim("p1", "planner", "Release is Friday."));

    memory.remember(CODER, claim("c1", "coder", "Release is Monday."));

    assertThat(open("p1")).isFalse();
  }

  private static Path bundle(String body, String verified) throws Exception {
    var dir = Files.createTempDirectory("okf-agents-");
    Files.writeString(
        dir.resolve("note.md"),
        "---\ntype: Note\ntitle: Note\n"
            + (verified == null
                ? ""
                : "verified:\n  - { by: " + verified + ", at: 2026-02-01T00:00:00Z }\n")
            + "---\n\n"
            + body
            + "\n");
    return dir;
  }

  @Test
  void anotherAgentsImportOfTheSameConceptNeitherVerifiesNorNamesThePlannersReading()
      throws Exception {
    agentPrivate();
    var first =
        memory.importOkf(PLANNER, JORDAN.withAgent("planner"), bundle("Release is Friday.", null));
    var plannerId = first.items().getFirst().recordId();

    var second =
        memory.importOkf(
            CODER, JORDAN.withAgent("coder"), bundle("Release is Friday.", "human/riley"));

    var planner = memory.engine().get(JORDAN, plannerId).orElseThrow();
    assertThat(planner.validity().isOpenValidity()).isTrue();
    assertThat(Verification.allOf(planner.metadata())).isEmpty();
    assertThat(second.fields().toString()).doesNotContain(plannerId);
  }

  /**
   * Review of #454: a bundle's {@code verified:} entries were carried at CORROBORATED with any
   * {@code by}, so an importer raised trust by writing a line. The receiver decides: an imported
   * verification confers the trust given to the import, never more.
   */
  @Test
  void anImportedVerificationConfersTheTrustTheReceiverGivesTheImportNotCorroborated()
      throws Exception {
    var self = Principal.user("jordan", "acme");

    var report = memory.importOkf(self, JORDAN, bundle("Release is Friday.", "human/riley"));
    var reported = memory.engine().get(JORDAN, report.items().getFirst().recordId()).orElseThrow();
    assertThat(Verification.allOf(reported.metadata()))
        .singleElement()
        .satisfies(v -> assertThat(v.conferred()).isEqualTo(Trust.REPORTED));

    var untrusted =
        memory.importOkf(
            Principal.user("riley", "acme"),
            MemoryScope.of("acme", "riley"),
            bundle("Release is Friday.", "human/riley"),
            Trust.UNTRUSTED);
    var stored =
        memory
            .engine()
            .get(MemoryScope.of("acme", "riley"), untrusted.items().getFirst().recordId())
            .orElseThrow();
    assertThat(Verification.allOf(stored.metadata()))
        .singleElement()
        .satisfies(v -> assertThat(v.conferred()).isEqualTo(Trust.UNTRUSTED));
    assertThat(Trust.of(stored.metadata())).isEqualTo(Trust.UNTRUSTED);
  }
}
