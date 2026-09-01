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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.integrallis.memory.api.store.DocumentStore;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The behaviour every {@link DocumentStore} implementation must exhibit.
 *
 * <p>Subclass it, supply a store and a way to move its clock, and the implementation is verified
 * against the contract. This is the seed of the published contract-test kit: a third-party store
 * (or a vertical's own) proves conformance by extending this class, with no Docker or external
 * service.
 */
abstract class DocumentStoreContract {

  private DocumentStore store;

  /** A fresh, empty store for one test. */
  protected abstract DocumentStore createStore();

  /** Moves the store's clock forward, so expiry is exercised deterministically. */
  protected abstract void advanceTime(Duration amount);

  @BeforeEach
  void setUpStore() {
    store = createStore();
  }

  @AfterEach
  void closeStore() {
    store.close();
  }

  protected DocumentStore store() {
    return store;
  }

  // --- basic key/value ------------------------------------------------------

  @Test
  void get_returnsWhatWasPut() {
    store.put("a", "1");

    assertThat(store.get("a")).contains("1");
    assertThat(store.contains("a")).isTrue();
    assertThat(store.size()).isEqualTo(1);
  }

  @Test
  void get_isEmptyForAnUnknownKey() {
    assertThat(store.get("missing")).isEmpty();
    assertThat(store.contains("missing")).isFalse();
  }

  @Test
  void put_replacesAnExistingValue() {
    store.put("a", "1");
    store.put("a", "2");

    assertThat(store.get("a")).contains("2");
    assertThat(store.size()).isEqualTo(1);
  }

  @Test
  void delete_removesOnlyTheNamedKey() {
    store.put("a", "1");
    store.put("b", "2");

    assertThat(store.delete("a")).isTrue();
    assertThat(store.get("a")).isEmpty();
    assertThat(store.get("b")).contains("2");
  }

  @Test
  void delete_reportsFalseWhenNothingWasRemoved() {
    assertThat(store.delete("missing")).isFalse();
  }

  @Test
  void clear_removesEverything() {
    store.put("a", "1");
    store.put("b", "2");

    store.clear();

    assertThat(store.size()).isZero();
    assertThat(store.get("a")).isEmpty();
  }

  // --- compare-and-set (the exact-duplicate claim) --------------------------

  @Test
  void putIfAbsent_storesWhenTheKeyIsFree() {
    assertThat(store.putIfAbsent("a", "1")).isTrue();
    assertThat(store.get("a")).contains("1");
  }

  @Test
  void putIfAbsent_doesNotOverwriteAnExistingEntry() {
    store.put("a", "1");

    assertThat(store.putIfAbsent("a", "2")).isFalse();
    assertThat(store.get("a")).contains("1");
  }

  @Test
  void putIfAbsent_succeedsOnceTheEntryHasExpired() {
    store.put("a", "1", Duration.ofMinutes(5));
    advanceTime(Duration.ofMinutes(6));

    assertThat(store.putIfAbsent("a", "2")).isTrue();
    assertThat(store.get("a")).contains("2");
  }

  // --- expiry ---------------------------------------------------------------

  @Test
  void entryWithTtl_isVisibleBeforeItExpires() {
    store.put("a", "1", Duration.ofMinutes(5));

    advanceTime(Duration.ofMinutes(4));

    assertThat(store.get("a")).contains("1");
  }

  @Test
  void entryWithTtl_disappearsAfterItExpires() {
    store.put("a", "1", Duration.ofMinutes(5));

    advanceTime(Duration.ofMinutes(6));

    assertThat(store.get("a")).isEmpty();
    assertThat(store.contains("a")).isFalse();
  }

  @Test
  void expiredEntries_countTowardsNeitherSizeNorKeys() {
    store.put("keep", "1");
    store.put("expiring", "2", Duration.ofMinutes(5));

    advanceTime(Duration.ofMinutes(6));

    assertThat(store.size()).isEqualTo(1);
    assertThat(store.keysWithPrefix("")).containsExactly("keep");
  }

  @Test
  void rewritingAnExpiredKeyWithoutTtl_makesItPermanentAgain() {
    store.put("a", "1", Duration.ofMinutes(5));
    advanceTime(Duration.ofMinutes(6));

    store.put("a", "2");
    advanceTime(Duration.ofDays(365));

    assertThat(store.get("a")).contains("2");
  }

  @Test
  void put_rejectsANonPositiveTtl() {
    assertThatIllegalArgumentException().isThrownBy(() -> store.put("a", "1", Duration.ZERO));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> store.put("a", "1", Duration.ofSeconds(-1)));
  }

  // --- scanning -------------------------------------------------------------

  @Test
  void keysWithPrefix_returnsMatchingKeysInAscendingOrder() {
    store.put("memory:b", "2");
    store.put("memory:a", "1");
    store.put("session:c", "3");

    assertThat(store.keysWithPrefix("memory:")).containsExactly("memory:a", "memory:b");
  }

  @Test
  void keysWithPrefix_isEmptyWhenNothingMatches() {
    store.put("a", "1");

    assertThat(store.keysWithPrefix("nope")).isEmpty();
  }

  @Test
  void keysWithPrefix_withAnEmptyPrefixReturnsEveryKey() {
    store.put("a", "1");
    store.put("b", "2");

    assertThat(store.keysWithPrefix("")).containsExactly("a", "b");
  }

  @Test
  void keysWithPrefix_returnsAnIndependentList() {
    store.put("a", "1");
    var keys = store.keysWithPrefix("");

    store.put("b", "2");

    assertThat(keys).containsExactly("a");
  }

  // --- null rejection -------------------------------------------------------

  @Test
  void operations_rejectNullKeysAndValues() {
    assertThatNullPointerException().isThrownBy(() -> store.put(null, "1"));
    assertThatNullPointerException().isThrownBy(() -> store.put("a", null));
    assertThatNullPointerException().isThrownBy(() -> store.get(null));
    assertThatNullPointerException().isThrownBy(() -> store.delete(null));
    assertThatNullPointerException().isThrownBy(() -> store.keysWithPrefix(null));
  }
}
