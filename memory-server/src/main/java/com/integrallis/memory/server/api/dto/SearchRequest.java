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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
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
 * silently does nothing poisons any measurement made through it. Unknown properties (the adapter
 * also sends {@code enableMacroAttention}, which even the reference's DTO lacked) are ignored, as
 * the reference's Jackson defaults did.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
// Bound for the reference harnesses and not applied (#244): a body naming any of these, or an
// unknown field, is answered with them in the Memory-Ignored-Fields header and the message.
@com.integrallis.memory.server.api.BodyFields(
    strict = false,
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
    // was taken under; false makes the search a pure read.
    Boolean touch,
    // The name the valid-time parameter had before #193. Bound only so that a request still sending
    // it is refused with the new names: unknown fields are otherwise ignored for the harness
    // adapters, and this one was a working switch, so ignoring it would silently answer "now".
    String asOf) {

  public int effectiveLimit() {
    return limit == null || limit <= 0 ? 10 : limit;
  }

  public int effectiveOffset() {
    return offset == null || offset < 0 ? 0 : offset;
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
