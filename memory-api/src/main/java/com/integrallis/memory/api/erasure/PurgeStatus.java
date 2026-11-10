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
package com.integrallis.memory.api.erasure;

/**
 * Where an erasure stands on primary storage (#317).
 *
 * <p>An erasure is two steps. The first, synchronous, makes the segment unreadable and unrecallable
 * at once and records the erasure in the {@link ErasureLedger}. The second, a background pass,
 * rewrites every file-backed store so the segment's bytes are gone from the disk, and must finish
 * by the certificate's {@link ErasureCertificate#purgeDeadline() purgeDeadline}.
 */
public enum PurgeStatus {

  /**
   * Written ahead, before the immediate step: the epoch is open and the obligation recorded, but
   * not every deletion is known to have succeeded. A pass never snapshots it. It becomes {@link
   * #PENDING} when the immediate step completes, or when a retry of the request or the next start
   * rolls it forward by redoing the deletions by epoch. A caller whose erasure threw sees this.
   */
  BEGUN,

  /** Hidden from every read; its bytes may still be in the store files until the purge pass. */
  PENDING,

  /** The purge pass has rewritten every file-backed store without the segment's bytes. */
  PURGED
}
