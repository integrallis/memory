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
package com.integrallis.memory.server.cantor;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.GuardedMemorySession;
import java.util.Map;

/** Semantic proposal boundary; the caller validates every result before applying it. */
@FunctionalInterface
public interface CantorModel {
  Map<String, Object> complete(String stage, Map<String, Object> request);

  /**
   * Completes a request made on behalf of one guarded session. The admission and answering paths
   * call this form, so an implementation that keeps what it sent and received can attribute it to
   * the session's segment and give it up when that segment is erased ({@link #erase}, #331). By
   * default the session is not needed and the request is completed as {@link #complete(String,
   * Map)} would.
   */
  default Map<String, Object> complete(
      GuardedMemorySession session, String stage, Map<String, Object> request) {
    return complete(stage, request);
  }

  /**
   * Deletes whatever this model keeps for one segment. The erasure route calls it inside the
   * segment's exclusive section, after the segment's guarded session is erased (#331). A model that
   * keeps nothing has nothing to delete.
   *
   * @return the number of recorded calls deleted
   */
  default int erase(MemoryScope scope) {
    return 0;
  }

  /**
   * Erases as {@link #erase(MemoryScope)} does, and records that the segment is erased up to {@code
   * epoch}, the erasure epoch the erasure opened, for the restore guard (#317).
   *
   * @return the number of recorded calls deleted
   */
  default int erase(MemoryScope scope, long epoch) {
    return erase(scope);
  }

  /**
   * The restore guard (#317): erases again whatever this model keeps for the segment when what it
   * keeps was restored from before the erasure at {@code epoch}. A model that keeps nothing has
   * nothing to erase.
   *
   * @return the number of recorded calls erased again
   */
  default int eraseRestored(MemoryScope scope, long epoch) {
    return 0;
  }
}
