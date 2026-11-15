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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryScope;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** #328: per-segment AES-256-GCM encryption key store. */
class JceSegmentKeyStoreTest {

  private static final MemoryScope SCOPE = MemoryScope.of("tenant", "segment");

  @Test
  void roundTripEncryptDecrypt() {
    try (var ks = JceSegmentKeyStore.open()) {
      ks.ensureKey(SCOPE);
      var plain = "hello crypto".getBytes(StandardCharsets.UTF_8);
      var cipher = ks.encrypt(SCOPE, plain);
      var got = ks.decrypt(SCOPE, cipher);
      assertThat(got).isPresent();
      assertThat(got.get()).isEqualTo(plain);
    }
  }

  @Test
  void differentCallsProduceDifferentCiphertexts() {
    try (var ks = JceSegmentKeyStore.open()) {
      ks.ensureKey(SCOPE);
      var plain = "hello".getBytes(StandardCharsets.UTF_8);
      var c1 = ks.encrypt(SCOPE, plain);
      var c2 = ks.encrypt(SCOPE, plain);
      assertThat(c1).isNotEqualTo(c2); // different IVs
    }
  }

  @Test
  void decryptWithoutKeyReturnsEmpty() {
    try (var ks = JceSegmentKeyStore.open()) {
      var got = ks.decrypt(SCOPE, new byte[28]); // 12 IV + 16 minimum GCM ciphertext
      assertThat(got).isEmpty();
    }
  }

  @Test
  void destroyKeyMakesDecryptionReturnEmpty() {
    try (var ks = JceSegmentKeyStore.open()) {
      ks.ensureKey(SCOPE);
      var plain = "secret".getBytes(StandardCharsets.UTF_8);
      var cipher = ks.encrypt(SCOPE, plain);
      ks.destroyKey(SCOPE);
      var got = ks.decrypt(SCOPE, cipher);
      assertThat(got).isEmpty();
    }
  }

  @Test
  void hasKeyAfterEnsure() {
    try (var ks = JceSegmentKeyStore.open()) {
      assertThat(ks.hasKey(SCOPE)).isFalse();
      ks.ensureKey(SCOPE);
      assertThat(ks.hasKey(SCOPE)).isTrue();
    }
  }

  @Test
  void hasKeyAfterDestroy() {
    try (var ks = JceSegmentKeyStore.open()) {
      ks.ensureKey(SCOPE);
      assertThat(ks.hasKey(SCOPE)).isTrue();
      ks.destroyKey(SCOPE);
      assertThat(ks.hasKey(SCOPE)).isFalse();
    }
  }

  @Test
  void ensureKeyIsIdempotent() {
    try (var ks = JceSegmentKeyStore.open()) {
      ks.ensureKey(SCOPE);
      var plain = "x".getBytes(StandardCharsets.UTF_8);
      var cipher = ks.encrypt(SCOPE, plain);
      ks.ensureKey(SCOPE); // idempotent
      var got = ks.decrypt(SCOPE, cipher);
      assertThat(got).isPresent();
      assertThat(got.get()).isEqualTo(plain);
    }
  }

  @Test
  void encryptWithoutKeyThrows() {
    try (var ks = JceSegmentKeyStore.open()) {
      assertThatThrownBy(() -> ks.encrypt(SCOPE, new byte[0]))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("no data key");
    }
  }

  @Test
  void closedStoreRejectsOperations() {
    var ks = JceSegmentKeyStore.open();
    ks.close();
    assertThatThrownBy(() -> ks.ensureKey(SCOPE))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("closed");
  }

  @Test
  void multipleScopesHaveIndependentKeys() {
    try (var ks = JceSegmentKeyStore.open()) {
      var s1 = MemoryScope.of("t1", "a");
      var s2 = MemoryScope.of("t1", "b");
      ks.ensureKey(s1);
      ks.ensureKey(s2);
      var plain = "p".getBytes(StandardCharsets.UTF_8);
      var c1 = ks.encrypt(s1, plain);
      var c2 = ks.encrypt(s2, plain);
      // Cross-decrypt should fail because each scope has its own key
      assertThat(ks.decrypt(s2, c1)).isEmpty();
      assertThat(ks.decrypt(s1, c2)).isEmpty();
    }
  }

  @Test
  void destroyOneScopeDoesNotAffectAnother() {
    try (var ks = JceSegmentKeyStore.open()) {
      var s1 = MemoryScope.of("t1", "a");
      var s2 = MemoryScope.of("t1", "b");
      ks.ensureKey(s1);
      ks.ensureKey(s2);
      var plain = "p".getBytes(StandardCharsets.UTF_8);
      var c1 = ks.encrypt(s1, plain);
      var c2 = ks.encrypt(s2, plain);
      ks.destroyKey(s1);
      assertThat(ks.decrypt(s1, c1)).isEmpty(); // s1 destroyed
      assertThat(ks.decrypt(s2, c2)).isPresent(); // s2 alive
    }
  }
}
