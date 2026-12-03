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

import com.integrallis.memory.api.admission.AdmissionJournal;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * PR #451 final check (head f0e91ed8). A claim read through a grant by the claim walk is admitted
 * against the grant's cap (RecallAccess.admit), and served. With narrate-expansion on (the default)
 * it reaches the caller inside the unowned "walk:" record, so isolate() never sees the planner's
 * record and writes no GRANT_USED line. With narrate-expansion off the same claim is served as
 * itself and is journalled. Same read, two audit trails.
 */
class WalkGrantUseIsJournalledTest {

  static final MemoryScope CREW = MemoryScope.of("acme", "crew");
  static final Principal CODER = Principal.agent("coder", "acme", "crew");
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  static MemoryRecord claim(String agent, String id, String text, String s, String p, String o) {
    return MemoryRecord.create(
        id,
        CREW.withAgent(agent),
        MemoryType.SEMANTIC,
        text,
        Map.of("authority", "AGENT", "subject", s, "predicate", p, "object", o),
        T0);
  }

  @ParameterizedTest(name = "narrate={0}")
  @ValueSource(booleans = {false, true})
  void aGrantSpentByTheWalkIsJournalledAsGrantUse(boolean narrate) {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    var engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults()
                .semanticOnly()
                .withGraphHops(1)
                .withNarratedExpansion(narrate));
    try (engine) {
      engine.admissionJournal(AdmissionJournal.inMemory(lines));
      var store = SecuredMemoryStore.withDefaults(engine);
      engine.remember(
          claim("coder", "c1", "Ada founded Acme.", "Ada", "founded", "Acme"),
          new float[] {1, 0, 0});
      engine.remember(
          claim("planner", "p1", "Acme is based in Leeds.", "Acme", "based-in", "Leeds"),
          new float[] {0, 1, 0});
      store.isolation(
          new IsolationPolicy(false, false, true, List.of(new AgentGrant("coder", "planner", 1))));
      lines.clear();

      var served =
          store.recall(
              CODER,
              CREW,
              "Who founded Acme?",
              new float[] {1, 0, 0},
              1,
              MemoryFilter.any(),
              T1,
              false);

      // The planner's claim reaches the coder (within the cap of 1) in both modes.
      assertThat(served).extracting(MemoryRecord::content).anyMatch(t -> t.contains("Leeds"));
      // Fails for narrate=true: no GRANT_USED line, although a granted claim was served.
      assertThat(lines)
          .anySatisfy(
              line -> {
                assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.GRANT_USED);
                assertThat(line.detail()).contains("planner");
              });
    }
  }
}
