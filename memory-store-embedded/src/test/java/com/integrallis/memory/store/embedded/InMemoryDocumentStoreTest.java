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
package com.integrallis.memory.store.embedded;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.store.DocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Verifies {@link InMemoryDocumentStore} against the shared {@link DocumentStoreContract}. */
class InMemoryDocumentStoreTest extends DocumentStoreContract {

  private final AtomicReference<Instant> clock =
      new AtomicReference<>(Instant.parse("2026-09-01T00:00:00Z"));

  @Override
  protected DocumentStore createStore() {
    return new InMemoryDocumentStore(clock::get);
  }

  @Override
  protected void advanceTime(Duration amount) {
    clock.updateAndGet(now -> now.plus(amount));
  }

  @Test
  void defaultConstructor_usesTheSystemClock() {
    try (var store = new InMemoryDocumentStore()) {
      store.put("a", "1");

      assertThat(store.get("a")).contains("1");
    }
  }

  /**
   * {@link DocumentStore#compact} removes what expiry left behind (#448): before, it was a no-op
   * and nothing called the bulk purge, so a long-lived store held every expired entry forever.
   */
  @Test
  void compactReclaimsExpiredEntries_andKeepsLiveOnes() {
    var store = (InMemoryDocumentStore) store();
    store.put("expires-1", "1", Duration.ofMinutes(5));
    store.put("expires-2", "2", Duration.ofMinutes(5));
    store.put("outlives", "3", Duration.ofMinutes(30));
    store.put("permanent", "4");
    advanceTime(Duration.ofMinutes(6));

    assertThat(store.entryCount()).isEqualTo(4); // expired entries are hidden, still held
    store.compact();

    assertThat(store.entryCount()).isEqualTo(2);
    assertThat(store.keysWithPrefix("")).containsExactly("outlives", "permanent");
    assertThat(store.get("outlives")).contains("3");
    assertThat(store.get("permanent")).contains("4");
  }
}
