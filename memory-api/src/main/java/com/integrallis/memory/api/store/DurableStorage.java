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

import com.integrallis.memory.api.erasure.ErasureLedger;
import com.integrallis.memory.api.inference.Embedder;
import java.util.Map;
import java.util.Optional;

/**
 * Every store a memory persists, opened together over one durable medium (#61).
 *
 * <p>The facade's {@code persistentIn(Path)} opens its stores as files in one directory. This is
 * the same idea with the medium left open: an implementation hands out the record store, the
 * session store, the attachment store and the erasure ledger, and optionally a vector index, all
 * kept in one place it controls, and the facade wires them in. memory-store-vectors' {@code
 * ObjectStoreFloor} is the implementation over an object store (S3, MinIO, a local directory
 * standing in for one).
 *
 * <p><b>Ownership.</b> The memory that receives the stores closes each of them, then closes this,
 * last: an implementation that ships its stores somewhere does its final shipment in {@link
 * #close()}, after every store has flushed.
 *
 * <p><b>Erasure.</b> {@link #purgeHistory()} is run by every erasure purge pass, after the stores
 * have been compacted. An implementation that keeps older copies of the stores (generations,
 * snapshots, backups it wrote) removes the ones that still hold what was erased, or throws: the
 * pass then certifies nothing purged and retries.
 */
public interface DurableStorage extends AutoCloseable {

  /** The record store. */
  DocumentStore documentStore();

  /** The working-memory session store. */
  DocumentStore sessionStore();

  /** The attachment store. */
  DocumentStore attachmentStore();

  /** The erasure ledger, kept with the stores it describes. */
  ErasureLedger erasureLedger();

  /**
   * A vector index kept in this storage for {@code embedder}'s space, or empty to leave the vector
   * index to the caller. Called at most once per memory.
   */
  Optional<VectorIndex> vectorIndex(Embedder embedder);

  /**
   * Removes every copy this storage keeps of state older than the stores' current state, so that
   * what the stores' own compaction removed is in no copy either (#317). Throws if it cannot.
   */
  void purgeHistory();

  /**
   * What this storage is, flat and string-keyed, for a configuration report. Never a credential.
   */
  Map<String, String> describe();

  /** Makes the stores' final state durable and releases the medium. Called after the stores. */
  @Override
  void close();
}
