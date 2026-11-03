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
package com.integrallis.memory.server.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Response body for memory operations, ported from the reference's {@code
 * controller/dto/MemoryResponse.java:16-33}. Harness adapters read {@code id} after store and
 * {@code text} after search, so those two fields are the load-bearing part of the contract.
 *
 * <p>Mapping from our record: {@code createdAt} is the bi-temporal {@code recordedAt}; {@code
 * updatedAt} equals it because records are immutable here — an update supersedes rather than
 * mutates.
 */
public record MemoryResponse(
    String id,
    String text,
    String memoryType,
    String userId,
    String sessionId,
    String namespace,
    Instant createdAt,
    Instant updatedAt,
    Instant occurredAt,
    Instant lastAccessedAt,
    long accessCount,
    boolean pinned,
    List<String> topics,
    List<String> entities,
    Map<String, String> metadata,
    // The authored lifecycle (#58), read through its typed accessors; null when not authored.
    String status,
    String staleAfter,
    // How the value came about (#59): "attested" (it carries an attestation) or "asserted". The
    // declaration only; whether a re-run confirmed it is metadata.validation, when a validator ran.
    String provenance,
    // The attestation itself when attested; null when asserted.
    AttestationBody attestation) {}
