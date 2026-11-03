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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * What a scoped forget did (#85): which dry run it applied, under which selector and authority, who
 * issued it, and exactly which memories were deleted. The bound delete's receipt, as {@link
 * ErasureCertificate} is a segment erasure's.
 */
public record ForgetCertificate(
    String previewId,
    MemoryScope segment,
    String selector,
    WriteAuthority authority,
    String issuedBy,
    List<String> forgotten,
    Instant at) {

  public ForgetCertificate {
    Objects.requireNonNull(previewId, "previewId");
    Objects.requireNonNull(segment, "segment");
    Objects.requireNonNull(selector, "selector");
    Objects.requireNonNull(authority, "authority");
    Objects.requireNonNull(issuedBy, "issuedBy");
    forgotten = List.copyOf(Objects.requireNonNull(forgotten, "forgotten"));
    Objects.requireNonNull(at, "at");
  }
}
