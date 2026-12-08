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

import com.integrallis.memory.api.model.AuthoredStatus;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.provenance.ProvenanceKind;
import com.integrallis.memory.api.temporal.StaleAfter;
import com.integrallis.memory.core.LifecycleMaintenance;
import java.time.Instant;
import java.util.LinkedHashMap;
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
 *
 * <p>The fields after {@code attestation} are this server's own (#128), added for the {@code
 * memory} command line, which shows a memory's whole validity: {@code agentId} the agent the memory
 * is scoped to, {@code contentHash} what {@code If-Match} names, {@code validTo} and {@code
 * expiredAt} the ends of the two timelines (null while open), and {@code invalidations} the claims
 * that closed the valid-time window, each with when it applies, why, who recorded it and when.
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
    AttestationBody attestation,
    String agentId,
    String contentHash,
    Instant validTo,
    Instant expiredAt,
    List<Map<String, Object>> invalidations,
    // #58 read time: under memory.server.retrieval.exclude-stale, whether the record's authored
    // staleAfter has come (recall leaves such a record out; read by id it is served, marked).
    // Absent from the body while the setting is off, so the default response is unchanged.
    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean stale,
    // What each signal contributed to this result's rank (#71), only on a search that asked for it
    // (`explain: true`); otherwise absent from the JSON, so existing readers see no new field.
    @com.fasterxml.jackson.annotation.JsonInclude(
            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Map<String, Object> explain) {

  /**
   * The partition, under the name requests now give it (#457): the same value as {@code userId},
   * which responses keep for the clients that read it.
   */
  @com.fasterxml.jackson.annotation.JsonProperty("scope")
  public String scope() {
    return userId;
  }

  /**
   * This response with {@code explanation} attached as {@code explain}.
   *
   * @param explanation the per-signal contributions
   * @return a copy carrying it
   */
  public MemoryResponse withExplain(Map<String, Object> explanation) {
    return new MemoryResponse(
        id,
        text,
        memoryType,
        userId,
        sessionId,
        namespace,
        createdAt,
        updatedAt,
        occurredAt,
        lastAccessedAt,
        accessCount,
        pinned,
        topics,
        entities,
        metadata,
        status,
        staleAfter,
        provenance,
        attestation,
        agentId,
        contentHash,
        validTo,
        expiredAt,
        invalidations,
        stale,
        java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(explanation)));
  }

  /**
   * The response for a stored memory.
   *
   * @param record the memory
   * @return its response
   */
  public static MemoryResponse of(MemoryRecord record) {
    return of(record, null);
  }

  /**
   * The response for a stored memory, marked {@code stale} as of {@code staleCheckedAt} (#58): true
   * when its authored {@code staleAfter} has come by then. A null instant leaves it unmarked, which
   * is what every surface passes while {@code memory.server.retrieval.exclude-stale} is off.
   *
   * @param record the memory
   * @param staleCheckedAt the instant staleness is judged at, or null for no mark
   * @return its response
   */
  public static MemoryResponse of(MemoryRecord record, Instant staleCheckedAt) {
    var validity = record.validity();
    var invalidations =
        validity.invalidations().stream()
            .sorted(
                java.util.Comparator.comparing(
                        (com.integrallis.memory.api.temporal.InvalidationClaim c) -> c.at())
                    .thenComparing(c -> c.recordedAt()))
            .map(
                claim -> {
                  var row = new LinkedHashMap<String, Object>();
                  row.put("at", claim.at().toString());
                  row.put("reason", claim.reason().name());
                  row.put("writerId", claim.writerId());
                  row.put("recordedAt", claim.recordedAt().toString());
                  return (Map<String, Object>) row;
                })
            .toList();
    return new MemoryResponse(
        record.id(),
        record.content(),
        record.typeId(),
        record.scope().scopeId(),
        record.metadata().get("sessionId"),
        record.scope().tenantId(),
        validity.recordedAt(),
        validity.recordedAt(),
        // Event time, as the caller stored it (occurredAt), distinct from when it was recorded:
        // a reader that orders memories by when things happened needs it on every hit (#77).
        validity.validFrom(),
        record.lastAccessedAt(),
        record.accessCount(),
        "true".equals(record.metadata().get(LifecycleMaintenance.PINNED_KEY)),
        csvList(record.metadata().get("topics")),
        csvList(record.metadata().get("entities")),
        record.metadata(),
        AuthoredStatus.of(record.metadata()).map(AuthoredStatus::declared).orElse(null),
        StaleAfter.declared(record.metadata()).orElse(null),
        ProvenanceKind.of(record.metadata()).declared(),
        Attestation.of(record.metadata()).map(AttestationBody::of).orElse(null),
        record.scope().agentId().orElse(null),
        record.contentHash(),
        validity.isOpenValidity() ? null : validity.validTo(),
        validity.isCurrentRecord() ? null : validity.expiredAt(),
        invalidations,
        staleCheckedAt == null ? null : StaleAfter.isStaleAt(record.metadata(), staleCheckedAt),
        null);
  }

  /**
   * How a surface renders records under the server's read-time staleness setting (#58): marked as
   * of now when {@code excludeStale} is on, unmarked otherwise.
   *
   * @param excludeStale whether {@code memory.server.retrieval.exclude-stale} is on
   * @return the renderer
   */
  public static java.util.function.Function<MemoryRecord, MemoryResponse> rendering(
      boolean excludeStale) {
    return rendering(excludeStale, Instant.now());
  }

  /**
   * As {@link #rendering(boolean)}, marked as of {@code believedAt} (#612): a search renders its
   * results as of the valid-time instant it read at, so a search as of before a memory's {@code
   * staleAfter}, which serves the memory, does not mark it stale.
   *
   * @param excludeStale whether {@code memory.server.retrieval.exclude-stale} is on
   * @param believedAt the instant staleness is judged at when it is on
   * @return the renderer
   */
  public static java.util.function.Function<MemoryRecord, MemoryResponse> rendering(
      boolean excludeStale, Instant believedAt) {
    java.util.Objects.requireNonNull(believedAt, "believedAt");
    var at = excludeStale ? believedAt : null;
    return record -> of(record, at);
  }

  private static List<String> csvList(String csv) {
    return csv == null || csv.isBlank() ? List.of() : List.of(csv.split(","));
  }
}
