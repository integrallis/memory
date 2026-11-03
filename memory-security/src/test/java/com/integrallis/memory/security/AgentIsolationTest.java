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
package com.integrallis.memory.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.AgentGrant;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #83: the agent as a principal. A policy may require the agent component on every write; under
 * agent isolation, agent B reads agent A's memories only through an explicit grant, at most the
 * grant's cap per recall, and every grant use and denial is a journal line.
 */
class AgentIsolationTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Principal REVIEWER = Principal.agent("reviewer", "acme", "jordan");
  private static final Principal JORDAN_SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private MemoryStore engine;
  private SecuredMemoryStore store;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  @BeforeEach
  void setUp() {
    engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    engine.admissionJournal(AdmissionJournal.inMemory(lines));
    store = SecuredMemoryStore.withDefaults(engine);
  }

  @AfterEach
  void tearDown() {
    engine.close();
  }

  private static MemoryRecord owned(String agent, String id, String content) {
    var scope = agent == null ? JORDAN : JORDAN.withAgent(agent);
    return MemoryRecord.create(
        id, scope, MemoryType.SEMANTIC, content, Map.of("authority", "AGENT"), T0);
  }

  private void seed() {
    engine.remember(owned("planner", "p1", "Ship on Friday."), new float[] {1, 0, 0});
    engine.remember(
        owned("planner", "p2", "Freeze the API on Thursday."), new float[] {0.9f, 0.1f, 0});
    engine.remember(owned(null, "s1", "Jordan prefers email."), new float[] {0.8f, 0.2f, 0});
  }

  private List<String> recallAs(Principal who) {
    return store.recall(who, JORDAN, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1).stream()
        .map(MemoryRecord::id)
        .sorted()
        .toList();
  }

  @Test
  void aPolicyRequiringTheAgentComponentRefusesAWriteWithoutOneAtTheStore() {
    store.isolation(new IsolationPolicy(true, false, false, List.of()));

    assertThatExceptionOfType(SecuredMemoryStore.MissingScopeComponentException.class)
        .isThrownBy(
            () ->
                store.admit(
                    PLANNER,
                    owned(null, "x", "No agent named."),
                    t -> new float[] {1, 0, 0},
                    AdmissionSettings.defaults(),
                    MemoryGovernor.none(),
                    T1))
        .withMessageContaining("agent");
    assertThat(engine.get(JORDAN, "x")).isEmpty();
    store.admit(
        PLANNER,
        owned("planner", "y", "Named."),
        t -> new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1);
    assertThat(engine.get(JORDAN.withAgent("planner"), "y")).isPresent();
  }

  @Test
  void withoutAGrantAnotherAgentsMemoriesAreNotReturnedAndTheDenialIsJournalled() {
    seed();
    store.isolation(new IsolationPolicy(false, false, true, List.of()));
    lines.clear();

    assertThat(recallAs(CODER)).containsExactly("s1");
    assertThat(lines)
        .anySatisfy(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.ACCESS_DENIED);
              assertThat(line.detail()).contains("coder").contains("planner");
              assertThat(line.authority())
                  .contains(com.integrallis.memory.api.provenance.WriteAuthority.AGENT);
            });
  }

  @Test
  void aGrantLetsAnotherAgentReadUpToItsCapAndTheUseIsJournalled() {
    seed();
    store.isolation(
        new IsolationPolicy(false, false, true, List.of(new AgentGrant("coder", "planner", 1))));
    lines.clear();

    var seen = recallAs(CODER);

    assertThat(seen).contains("s1").hasSize(2);
    assertThat(seen.stream().filter(id -> id.startsWith("p"))).hasSize(1);
    assertThat(lines)
        .anySatisfy(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.GRANT_USED);
              assertThat(line.detail())
                  .contains("coder")
                  .contains("planner")
                  .contains("1 of cap 1");
            });
  }

  static Stream<Arguments> conformance() {
    // (who reads, whose memory, isolation on?, grant coder->planner?, expected visible)
    return Stream.of(
        Arguments.of("owner agent reads its own", PLANNER, "planner", true, false, true),
        Arguments.of("other agent, isolation off", CODER, "planner", false, false, true),
        Arguments.of("other agent, isolation on, no grant", CODER, "planner", true, false, false),
        Arguments.of("other agent, isolation on, granted", CODER, "planner", true, true, true),
        Arguments.of(
            "third agent, isolation on, grant names another",
            REVIEWER,
            "planner",
            true,
            true,
            false),
        Arguments.of("the user the agents act for", JORDAN_SELF, "planner", true, false, true),
        Arguments.of("any agent, a memory no agent owns", CODER, null, true, false, true));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("conformance")
  void conformanceCell(
      String cell,
      Principal reader,
      String ownerAgent,
      boolean isolated,
      boolean granted,
      boolean visible) {
    engine.remember(
        owned(ownerAgent, "m", "The deploy key rotates monthly."), new float[] {1, 0, 0});
    store.isolation(
        new IsolationPolicy(
            false,
            false,
            isolated,
            granted ? List.of(new AgentGrant("coder", "planner", 5)) : List.of()));

    var ids = recallAs(reader);

    assertThat(ids.contains("m")).as(cell).isEqualTo(visible);
  }

  @Test
  void thePolicyDescribesItself() {
    var policy =
        new IsolationPolicy(true, false, true, List.of(new AgentGrant("coder", "planner", 2)));
    assertThat(policy.describe())
        .isEqualTo(
            "requireAgent=true requireSession=false agentPrivate=true grants=coder>planner:2");
    assertThat(IsolationPolicy.parse(true, false, true, "coder>planner:2")).isEqualTo(policy);
  }
}
