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
package com.integrallis.memory.guardfixture;

import com.integrallis.memory.api.model.MemoryRecord;
import java.time.Instant;
import java.util.HashMap;

/**
 * Negative-control shapes for {@code TrustWritePathConformanceTest}: each method writes trust or a
 * verification onto a record without {@code TrustCredentials}, the way PUT did before the #515
 * review. Never called.
 */
@SuppressWarnings("unused")
public final class TrustWriteFixture {

  /** The old record's metadata, reserved keys stripped, onto new text: trust and verified ride. */
  MemoryRecord copiesThroughWithoutReserved(MemoryRecord old, String text) {
    var metadata =
        com.integrallis.memory.api.provenance.EngineProvenance.withoutReserved(old.metadata());
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, metadata, Instant.EPOCH);
  }

  /** The same by a plain copy. */
  MemoryRecord copiesThroughAHashMap(MemoryRecord old, String text) {
    var metadata = new HashMap<String, String>(old.metadata());
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, metadata, Instant.EPOCH);
  }

  /** A trust level from the request, not from a credential. */
  MemoryRecord setsTrust(MemoryRecord old, String level) {
    return old.withMetadata(com.integrallis.memory.api.provenance.Trust.TRUST_KEY, level);
  }

  /** A verification written as metadata, not recorded by a credentialed verifier. */
  MemoryRecord setsVerified(MemoryRecord old, String events) {
    return old.withMetadata(
        com.integrallis.memory.api.provenance.Verification.VERIFIED_KEY, events);
  }
}
