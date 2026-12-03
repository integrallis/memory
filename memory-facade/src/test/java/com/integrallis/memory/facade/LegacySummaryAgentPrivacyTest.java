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
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.core.consolidation.Consolidation;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #480: a segment consolidated while agent privacy was off holds segment-scope summaries (sections,
 * arcs, the global) that restate several agents' records and name no agent. Once agent privacy is
 * switched on, no agent may read such a summary when it restates another agent's records, through
 * any read: recall, a direct get, or the change feed. The segment's user, who may read every one of
 * its agents' records, still reads them; and a summary of only unowned records stays readable.
 */
class LegacySummaryAgentPrivacyTest {

  private static final MemoryScope TEAM = MemoryScope.of("acme", "team");
  private static final Principal ALPHA = Principal.agent("alpha", "acme", "team");
  private static final Principal BETA = Principal.agent("beta", "acme", "team");
  private static final Principal USER = Principal.user("team", "acme");
  private static final Principal TIER =
      Principal.agent("consolidation", "acme", "team").withClearance(Sensitivity.RESTRICTED);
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

  @AfterEach
  void tearDown() {
    memory.close();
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
    var tier = memory.consolidation(TIER, TEAM, VERBATIM, 2, 2);
    store(tier, ALPHA, "a1", "ALPHA merger codename is Bluebird.", 1);
    store(tier, BETA, "b1", "BETA audit starts in May.", 2);
    store(tier, ALPHA, "a2", "ALPHA board vote is on Friday.", 3);
    store(tier, BETA, "b2", "BETA auditor is Dana.", 4);
    store(tier, USER, "u1", "USER house is in Leeds.", 5);
    store(tier, USER, "u2", "USER car is blue.", 6);
    tier.flush(T0.plusSeconds(7));
  }

  private List<MemoryRecord> summaries() {
    return memory.engine().records(TEAM).stream()
        .filter(record -> record.typeId().startsWith("summary."))
        .filter(record -> record.validity().isOpenValidity())
        .toList();
  }

  private List<String> everythingReadBy(Principal who) {
    var seen = new ArrayList<String>();
    memory
        .recall(who, TEAM.withAgent(who.id()), "merger audit board auditor house car", 50)
        .forEach(record -> seen.add(record.content()));
    memory.since(who, TEAM, Instant.MIN).forEach(record -> seen.add(record.content()));
    for (var summary : summaries()) {
      memory.get(who, TEAM, summary.id()).ifPresent(record -> seen.add(record.content()));
    }
    return seen;
  }

  @Test
  void noAgentReadsAnOlderSummaryRestatingAnotherAgentsRecords() {
    consolidateWithPrivacyOff();
    assertThat(summaries())
        .as("the privacy-off tier wrote segment-scope summaries mixing both agents")
        .anyMatch(s -> s.content().contains("ALPHA") && s.content().contains("BETA"))
        .allMatch(s -> s.scope().agentId().isEmpty());

    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));

    assertThat(everythingReadBy(BETA)).as("beta's reads").noneMatch(t -> t.contains("ALPHA"));
    assertThat(everythingReadBy(ALPHA)).as("alpha's reads").noneMatch(t -> t.contains("BETA"));
  }

  @Test
  void theUserStillReadsThemAndAnUnownedSummaryStaysReadable() {
    consolidateWithPrivacyOff();
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));

    var mixed =
        summaries().stream()
            .filter(s -> s.content().contains("ALPHA") && s.content().contains("BETA"))
            .findFirst()
            .orElseThrow();
    assertThat(memory.get(USER, TEAM, mixed.id())).isPresent();

    var unowned =
        summaries().stream()
            .filter(s -> s.content().contains("USER") && !s.content().contains("ALPHA"))
            .filter(s -> !s.content().contains("BETA"))
            .findFirst()
            .orElseThrow();
    assertThat(memory.get(ALPHA, TEAM, unowned.id())).isPresent();
  }

  private MemoryRecord citing(String id, String source, boolean agentAuthored) {
    return MemoryRecord.create(
        id,
        TEAM,
        "semantic",
        "A note citing " + source + ".",
        Map.of(
            WriteAuthority.KEY,
            (agentAuthored ? WriteAuthority.AGENT : WriteAuthority.HUMAN).name(),
            com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY,
            source),
        LATER);
  }

  /**
   * Review of #487: derivedFrom is caller-settable, so walking it let beta test which ids exist and
   * belong to another agent: a note citing alpha's private id vanished for beta, one citing a
   * missing id stayed. Only the engine's own derivations (CONSOLIDATION authority) are walked.
   */
  @Test
  void aCallerStatedDerivedFromIsNotAnExistenceOracle() {
    consolidateWithPrivacyOff();
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));

    memory.remember(BETA, citing("probe-real", "a1", true));
    memory.remember(BETA, citing("probe-missing", "no-such-id", true));

    assertThat(memory.get(BETA, TEAM, "probe-real")).isPresent();
    assertThat(memory.get(BETA, TEAM, "probe-missing")).isPresent();
  }

  /** Review of #487: a user's own note citing an agent's record is not hidden from other agents. */
  @Test
  void aUserNoteCitingAnAgentsRecordStaysReadable() {
    consolidateWithPrivacyOff();
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));

    memory.remember(USER, citing("user-note", "a1", false));

    assertThat(memory.get(BETA, TEAM, "user-note")).isPresent();
  }
}
