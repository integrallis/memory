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
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Re-review of #489: the relations offered to an agent's fact extraction are computed without
 * reading the whole segment on every write. Measured as record reads against the document store,
 * not as time: with a few thousand claims another agent owns, the call reads a bounded number of
 * records, and still offers the caller its own relations.
 */
class KnownPredicatesWorkTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final int OTHERS = 3000;

  /** Bound on the records one call may read: independent of the segment's size. */
  static final int BOUND = 600;

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  /** Counts every read of a value. */
  static final class CountingStore implements DocumentStore {
    final InMemoryDocumentStore inner = new InMemoryDocumentStore();
    final AtomicLong reads = new AtomicLong();

    @Override
    public void put(String key, String value) {
      inner.put(key, value);
    }

    @Override
    public void put(String key, String value, Duration ttl) {
      inner.put(key, value, ttl);
    }

    @Override
    public boolean putIfAbsent(String key, String value) {
      return inner.putIfAbsent(key, value);
    }

    @Override
    public Optional<String> get(String key) {
      reads.incrementAndGet();
      return inner.get(key);
    }

    @Override
    public boolean contains(String key) {
      return inner.contains(key);
    }

    @Override
    public boolean delete(String key) {
      return inner.delete(key);
    }

    @Override
    public List<String> keysWithPrefix(String prefix) {
      return inner.keysWithPrefix(prefix);
    }

    @Override
    public int size() {
      return inner.size();
    }

    @Override
    public void clear() {
      inner.clear();
    }

    @Override
    public void compact() {
      inner.compact();
    }

    @Override
    public void close() {
      inner.close();
    }
  }

  private static MemoryRecord claim(String id, Principal owner, String predicate) {
    return MemoryRecord.create(
        id,
        JORDAN.withAgent(owner.id()),
        MemoryType.SEMANTIC.id(),
        owner.id() + " fact " + id,
        Map.of("subject", "s-" + id, "predicate", predicate, WriteAuthority.KEY, "AGENT"),
        T0);
  }

  @Test
  void anAgentsVocabularyDoesNotReadTheWholeSegment() {
    var documents = new CountingStore();
    try (var memory = Memory.builder().embedder(EMBEDDER).documentStore(documents).build()) {
      memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      for (int i = 0; i < OTHERS; i++) {
        memory.remember(PLANNER, claim("p" + i, PLANNER, "planner-relation-" + i));
      }
      memory.remember(CODER, claim("c1", CODER, "coder-relation"));

      var before = documents.reads.get();
      var offered = memory.knownPredicates(CODER, JORDAN, 80);
      var read = documents.reads.get() - before;

      assertThat(offered).contains("coder-relation").noneMatch(p -> p.startsWith("planner-"));
      assertThat(read)
          .as("records read for one call over %d others' claims", OTHERS)
          .isLessThan(BOUND);
    }
  }
}
