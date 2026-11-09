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
package com.integrallis.memory.server;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import java.nio.file.Path;
import java.util.Objects;

/**
 * The erasure epoch each segment has been erased up to <em>in one store</em> (#317), kept beside
 * that store and backed up and restored with it.
 *
 * <p>A store that cannot stamp its own entries with an epoch (the structured journal, the CANTOR
 * receipts) records here, at each erasure, the epoch the erasure opened. On start the restore guard
 * compares it with the erasure ledger, which a restore does not roll back: a watermark below the
 * ledger's epoch means the store was restored from before that erasure, so everything it holds for
 * the segment predates it and is erased again. Restore a data directory as a whole, so a store and
 * its watermark roll back together.
 */
public final class ErasureWatermarks implements AutoCloseable {

  private final FileDocumentStore store;

  /** Opens (creating if absent) the watermarks at {@code log}; every write forced to the device. */
  public ErasureWatermarks(Path log) {
    this.store = new FileDocumentStore(Objects.requireNonNull(log, "log"));
    store.syncEveryWrite(true);
  }

  /** The epoch the segment was last erased up to in this store; 0 when never. */
  public long of(MemoryScope scope) {
    return store.get(scope.segment().segmentKey()).map(Long::parseLong).orElse(0L);
  }

  /**
   * Records that the segment is erased up to {@code epoch} in this store; never moves backwards.
   */
  public synchronized void raise(MemoryScope scope, long epoch) {
    if (of(scope) < epoch) {
      store.put(scope.segment().segmentKey(), Long.toString(epoch));
    }
  }

  @Override
  public void close() {
    store.close();
  }
}
