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
package com.integrallis.memory.core.graph;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class IndexedClaimRecallTest {
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "team");
  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

  private static MemoryStore open(DocumentStore documents) {
    return new MemoryStore(
        documents,
        new BruteForceVectorIndex(1),
        null,
        RetrievalSettings.defaults().semanticOnly().withGraphHops(2).withNarratedExpansion(false));
  }

  private static void add(MemoryStore store, String id, String from, String to) {
    store.remember(
        MemoryRecord.create(
            id,
            SCOPE,
            MemoryType.SEMANTIC,
            id,
            Map.of("subject", from, "predicate", "connects", "object", to),
            NOW),
        new float[] {1});
  }

  private static List<MemoryRecord> recall(MemoryStore store) {
    return store.recall(SCOPE, "anchor", new float[] {1}, 1, MemoryFilter.any(), NOW, false);
  }

  @Test
  void warmRecallDoesNotDecodeUnrelatedClaimsAndRestartErasureStayCorrect() {
    var reads = new AtomicInteger();
    try (var backing = new InMemoryDocumentStore()) {
      var documents =
          (DocumentStore)
              Proxy.newProxyInstance(
                  DocumentStore.class.getClassLoader(),
                  new Class<?>[] {DocumentStore.class},
                  (proxy, method, args) -> {
                    if (method.getName().equals("close"))
                      return null; // durable-store lifetime across reopen
                    if (method.getName().equals("get") && ((String) args[0]).startsWith("memory:"))
                      reads.incrementAndGet();
                    try {
                      return method.invoke(backing, args);
                    } catch (InvocationTargetException failure) {
                      throw failure.getCause();
                    }
                  });
      List<MemoryRecord> before;
      try (var store = open(documents)) {
        add(store, "c1", "anchor", "bridge");
        add(store, "c2", "bridge", "answer");
        for (int i = 0; i < 300; i++) add(store, "noise-" + i, "unrelated-" + i, "elsewhere-" + i);
        recall(store); // initialize a store opened without startup reindex
        reads.set(0);
        before = recall(store);
        assertThat(before).extracting(MemoryRecord::id).contains("c2");
        assertThat(reads.get())
            .as("warm recall must not decode 300 unrelated records")
            .isLessThan(50);
      }
      try (var reopened = open(documents)) {
        reopened.reindex(List.of(SCOPE), text -> new float[] {1});
        reads.set(0);
        assertThat(recall(reopened))
            .extracting(MemoryRecord::id)
            .containsExactlyElementsOf(before.stream().map(MemoryRecord::id).toList());
        assertThat(reads.get()).isLessThan(50);
        reopened.erase(SCOPE, "erase-team", NOW.plusSeconds(1), "operator", true);
        assertThat(recall(reopened)).isEmpty();
        add(reopened, "new", "anchor", "fresh");
        assertThat(recall(reopened)).extracting(MemoryRecord::id).containsExactly("new");
      }
    }
  }
}
