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
package com.integrallis.memory.api.store;

import com.integrallis.memory.api.model.MemoryScope;
import java.util.Optional;

/**
 * Per-segment encryption keys: a data key per segment, wrapped by a store key. Erasure destroys the
 * data key, making every encrypted copy unreadable (#328).
 *
 * <p>What stays plaintext: segment identifiers, record ids, the EXCISED journal line. What is
 * encrypted: content text, vector embeddings, BM25 index entries.
 */
public interface SegmentKeyStore extends AutoCloseable {

  /**
   * Encrypts plain bytes for a segment. Generating an IV internally.
   *
   * @return the ciphertext, prepended with the IV (format: IV || ciphertext)
   */
  byte[] encrypt(MemoryScope scope, byte[] plaintext);

  /**
   * Decrypts bytes for a segment. Expects the IV prepended (format: IV || ciphertext).
   *
   * @return the plaintext, or empty if the segment key has been destroyed
   */
  Optional<byte[]> decrypt(MemoryScope scope, byte[] ciphertext);

  /** Generates a data key for this segment if none exists; idempotent. */
  void ensureKey(MemoryScope scope);

  /** Destroys the data key for this segment. After this, decrypt returns empty. */
  void destroyKey(MemoryScope scope);

  /** Whether a data key exists for the segment. */
  boolean hasKey(MemoryScope scope);

  /** Closes the key store, wiping sensitive material from memory. */
  @Override
  void close();
}
