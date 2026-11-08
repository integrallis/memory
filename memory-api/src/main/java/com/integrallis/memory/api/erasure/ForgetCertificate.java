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
 * issued it and why, the segment state it applied at, and exactly which memories were retired.
 *
 * <p>A forget retires, it does not delete: each listed memory's validity is closed by a {@code
 * FORGOTTEN} claim naming the issuer as writer and the preview id as provenance, so it stops being
 * recalled while its history stays answerable. Removing bytes is erasure, which has its own
 * certificate ({@link ErasureCertificate}).
 *
 * @param reason why the issuer asked, as given; empty when none was
 * @param state the segment's state hash the apply was checked against, the preview's
 * @param derived the derived memories the apply flagged or retired because they cite a forgotten
 *     memory (#267); empty under the {@code off} policy
 */
public record ForgetCertificate(
    String previewId,
    MemoryScope segment,
    String selector,
    WriteAuthority authority,
    String issuedBy,
    String reason,
    String state,
    List<String> forgotten,
    Instant at,
    List<String> derived) {

  public ForgetCertificate {
    Objects.requireNonNull(previewId, "previewId");
    Objects.requireNonNull(segment, "segment");
    Objects.requireNonNull(selector, "selector");
    Objects.requireNonNull(authority, "authority");
    Objects.requireNonNull(issuedBy, "issuedBy");
    Objects.requireNonNull(reason, "reason");
    Objects.requireNonNull(state, "state");
    forgotten = List.copyOf(Objects.requireNonNull(forgotten, "forgotten"));
    Objects.requireNonNull(at, "at");
    derived = List.copyOf(Objects.requireNonNull(derived, "derived"));
  }

  /** A certificate whose apply touched no derived memory. */
  public ForgetCertificate(
      String previewId,
      MemoryScope segment,
      String selector,
      WriteAuthority authority,
      String issuedBy,
      String reason,
      String state,
      List<String> forgotten,
      Instant at) {
    this(
        previewId, segment, selector, authority, issuedBy, reason, state, forgotten, at, List.of());
  }
}
