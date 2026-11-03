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
package com.integrallis.memory.server.api;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.ProposedGeneration;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dreaming over REST (#30): the manual trigger, and the proposals runs kept.
 *
 * <p>{@code POST /run} dreams over the caller's segment now, whatever the triggers say, which is
 * how a test or a benchmark arm runs the job between ingest and questions. {@code GET
 * /proposals/{id}} returns a kept proposal in its serialised form ({@code docs/dreaming.md}), for
 * the segment it was made for only. Neither applies anything; acceptance is #29.
 */
@RestController
@RequestMapping("/api/v1/dreaming")
public class DreamingController {

  private static final String DEFAULT_NAMESPACE = "default";

  private final Memory memory;

  public DreamingController(Memory memory) {
    this.memory = memory;
  }

  /** Runs the dreaming job over the segment now and answers with what it proposed. */
  @PostMapping("/run")
  public ResponseEntity<ApiResponse<Map<String, Object>>> run(
      @RequestParam String userId, @RequestParam(required = false) String namespace) {
    var tenant = namespaceOf(namespace);
    var proposal = memory.dream(Principal.user(userId, tenant), segmentOf(userId, tenant));
    return ResponseEntity.ok(ApiResponse.success(summaryOf(proposal)));
  }

  /** A kept proposal by id, as its one-line JSON; 404 when this segment has none under the id. */
  @GetMapping("/proposals/{id}")
  public ResponseEntity<ApiResponse<Map<String, Object>>> proposal(
      @PathVariable String id,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace) {
    var tenant = namespaceOf(namespace);
    return memory
        .proposal(Principal.user(userId, tenant), segmentOf(userId, tenant), id)
        .map(
            proposal -> {
              var body = summaryOf(proposal);
              body.put("json", proposal.toJson());
              return ResponseEntity.ok(ApiResponse.success(body));
            })
        .orElseGet(
            () ->
                ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiResponse.error("No proposal " + id + " for " + userId)));
  }

  private static Map<String, Object> summaryOf(ProposedGeneration proposal) {
    var body = new LinkedHashMap<String, Object>();
    body.put("id", proposal.id());
    body.put("proposedAt", proposal.proposedAt().toString());
    body.put("basis", proposal.basis().hash());
    body.put("records", proposal.basis().records());
    body.put("transcripts", proposal.transcripts().size());
    body.put("stages", proposal.stages());
    body.put("changes", proposal.changes().size());
    body.put("identity", proposal.isIdentity());
    return body;
  }

  private static MemoryScope segmentOf(String userId, String tenant) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    return MemoryScope.of(tenant, userId);
  }

  private static String namespaceOf(String namespace) {
    return namespace == null || namespace.isBlank() ? DEFAULT_NAMESPACE : namespace;
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }
}
