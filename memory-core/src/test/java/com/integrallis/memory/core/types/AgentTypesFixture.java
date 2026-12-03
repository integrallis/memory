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
package com.integrallis.memory.core.types;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

/** Shared set-up for the agent-type tests (#40): one embedded store, admissions at fixed times. */
final class AgentTypesFixture {

  static final MemoryScope SCOPE = MemoryScope.of("acme", "dev");

  /** The shipped declaration file, the one a deployment points MEMORY_TYPE_VERTICALS at. */
  static final Path DECLARATIONS =
      Path.of("..", "memory-server", "src", "main", "resources", "examples", "agent-types.tsv");

  private AgentTypesFixture() {}

  static MemoryStore store() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(3),
        null,
        RetrievalSettings.defaults().semanticOnly());
  }

  /** Admits one record through the store's own admission path and returns what it stored. */
  static MemoryRecord admit(
      MemoryStore store,
      String id,
      String typeId,
      String content,
      Map<String, String> metadata,
      Instant at) {
    var record = MemoryRecord.create(id, SCOPE, typeId, content, metadata, at);
    store.admit(
        record,
        vector(id),
        AdmissionSettings.defaults(),
        decision -> {},
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    return store.get(SCOPE, id).orElseThrow();
  }

  static float[] vector(String id) {
    var h = Math.abs(id.hashCode() % 1000);
    return new float[] {1, 1 + h % 7, 1 + h % 11};
  }
}
