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
package com.integrallis.memory.api.admission;

import java.util.Objects;
import java.util.Optional;

/**
 * A conditional write named a content hash that is no longer current (#24); nothing was written.
 *
 * <p>Optimistic concurrency for many writers on one store: a writer reads a memory, keeps its
 * {@code contentHash()}, and names that hash when it replaces or retires the memory. If another
 * writer got there first, this is what the loser receives — with the current head's hash and id,
 * followed along the supersession links, so it can re-read and decide rather than overwrite a
 * change it never saw. REST answers it with 412 and the current hash.
 */
public final class StaleWriteException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final String recordId;
  private final String expectedHash;
  private final String currentHash;
  private final String currentId;

  /**
   * @param recordId the memory the write named
   * @param expectedHash the hash the writer expected
   * @param currentHash the current head's hash, or null when the memory was retired with nothing
   *     replacing it
   * @param currentId the current head's id, or null likewise
   */
  public StaleWriteException(
      String recordId, String expectedHash, String currentHash, String currentId) {
    super(
        "memory "
            + recordId
            + " is not at the expected content hash "
            + expectedHash
            + (currentHash == null
                ? "; it has been retired"
                : "; the current version is " + currentId + " at " + currentHash));
    this.recordId = Objects.requireNonNull(recordId, "recordId");
    this.expectedHash = Objects.requireNonNull(expectedHash, "expectedHash");
    this.currentHash = currentHash;
    this.currentId = currentId;
  }

  public String recordId() {
    return recordId;
  }

  public String expectedHash() {
    return expectedHash;
  }

  /** The current head's hash; empty when the memory was retired and nothing replaced it. */
  public Optional<String> currentHash() {
    return Optional.ofNullable(currentHash);
  }

  /** The current head's id; empty likewise. */
  public Optional<String> currentId() {
    return Optional.ofNullable(currentId);
  }
}
