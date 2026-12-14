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

import jakarta.validation.constraints.NotBlank;
import java.util.List;

/**
 * Request body for searching memories, ported field-for-field from the reference's {@code
 * controller/dto/SearchRequest.java:15-121} so every payload the MemoryAgentBench adapter sends
 * ({@code methods/*_memory_server.py:242-269}, PORTING.md) binds without error.
 *
 * <p>Not every field steers this engine. The retrieval profile is fixed per server run (RRF fusion,
 * no per-channel weights) and the RAPTOR/reranking subsystems do not exist here yet — the
 * controller warn-logs each such field the first time a request sets it, because a switch that
 * silently does nothing poisons any measurement made through it. A field this record has no
 * component for is refused with a 400 naming it (#471): the reference ignored unknown properties,
 * and once answered a search naming {@code scopes} from {@code userId} alone. Explicit ordered
 * {@code scopes} are now supported by the search route (#476).
 */
// Bound for the reference harnesses and not applied (#244): a body naming any of these is answered
// with them in the Memory-Ignored-Fields header and the message.
@com.integrallis.memory.server.api.BodyFields(
    ignored = {
      "mode",
      "textWeight",
      "vectorWeight",
      "includeHierarchicalContext",
      "includeRaptorLeaves",
      "includeRaptorSummaries",
      "raptorWeight",
      "globalContextMode",
      "globalContextMaxLeaves",
      "enableReranking"
    })
public record SearchRequest(
    @NotBlank(message = "Query is required") String query,
    @NotBlank(message = "User ID is required") String userId,
    String namespace,
    String memoryType,
    List<String> topics,
    List<String> entities,
    Integer limit,
    Integer offset,
    SearchMode mode,
    Double textWeight,
    Double vectorWeight,
    Boolean includeHierarchicalContext,
    Boolean includeRaptorLeaves,
    Boolean includeRaptorSummaries,
    Double raptorWeight,
    Boolean globalContextMode,
    Integer globalContextMaxLeaves,
    Boolean enableReranking,
    // The agent reading, when an agent is the principal (#83); agent isolation applies to it.
    String agentId,
    // Bi-temporal reads (#128), ISO-8601 instants, named as MemoryFilter names its two axes and as
    // every other read route names them (#193): validAt asks what was true in the world then (valid
    // time; absent means now), knownAt what the store held as current then (transaction time;
    // absent means unconstrained).
    String validAt,
    String knownAt,
    // Whether recall records each read (#128). Absent means true, the behaviour every measurement
    // was taken under; false suppresses access write-back, not validation or isolation journals.
    Boolean touch,
    // The name the valid-time parameter had before #193. Bound only so that a request still sending
    // it is refused with the new names, rather than as an unknown field: this one was a working
    // switch, so the refusal says what replaced it.
    String asOf,
    // Per-signal explanation (#71): when true, each result carries `explain`, every channel's rank
    // and score for it and its place in the fused order. Absent means false, and the response is
    // exactly what it was without the field.
    Boolean explain,
    // Explicit ordered partitions (#476), starting with userId. Null keeps single-scope behavior.
    List<String> scopes) {

  /** Source-compatible single-partition constructor. */
  public SearchRequest(
      String query,
      String userId,
      String namespace,
      String memoryType,
      List<String> topics,
      List<String> entities,
      Integer limit,
      Integer offset,
      SearchMode mode,
      Double textWeight,
      Double vectorWeight,
      Boolean includeHierarchicalContext,
      Boolean includeRaptorLeaves,
      Boolean includeRaptorSummaries,
      Double raptorWeight,
      Boolean globalContextMode,
      Integer globalContextMaxLeaves,
      Boolean enableReranking,
      String agentId,
      String validAt,
      String knownAt,
      Boolean touch,
      String asOf,
      Boolean explain) {
    this(
        query,
        userId,
        namespace,
        memoryType,
        topics,
        entities,
        limit,
        offset,
        mode,
        textWeight,
        vectorWeight,
        includeHierarchicalContext,
        includeRaptorLeaves,
        includeRaptorSummaries,
        raptorWeight,
        globalContextMode,
        globalContextMaxLeaves,
        enableReranking,
        agentId,
        validAt,
        knownAt,
        touch,
        asOf,
        explain,
        null);
  }

  public SearchRequest {
    if (scopes != null) scopes = List.copyOf(scopes);
  }

  public int effectiveLimit() {
    return limit == null || limit <= 0 ? 10 : limit;
  }

  public int effectiveOffset() {
    return offset == null || offset < 0 ? 0 : offset;
  }

  /** Whether each result reports what each signal contributed; false unless asked. */
  public boolean effectiveExplain() {
    return Boolean.TRUE.equals(explain);
  }

  /** Whether this search writes access times back; true unless the request says otherwise. */
  public boolean effectiveTouch() {
    return touch == null || touch;
  }

  public SearchMode effectiveMode() {
    return mode == null ? SearchMode.HYBRID : mode;
  }

  /** The reference's search modes, {@code SearchRequest.java:115-120}. */
  public enum SearchMode {
    TEXT,
    VECTOR,
    HYBRID,
    FILTER_ONLY
  }
}
