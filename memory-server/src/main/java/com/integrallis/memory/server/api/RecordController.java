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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import com.integrallis.memory.server.api.dto.MemoryResponse;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Memories by id, every version of one, the segment's memories and its journal, each read as the
 * principal the request names (#128): the reads the {@code memory} command line needs that the
 * reference-shaped {@code /api/v1/memories} does not offer.
 *
 * <p>Every read goes through the facade as that principal ({@code userId}, in {@code namespace}, as
 * {@code agentId} when given), in that principal's own segment, so access control, attachments and
 * agent isolation (#83) apply exactly as they do on the facade: another agent's private memory is a
 * 403, and a version or a journal line the caller may not read is left out.
 */
@RestController
@RequestMapping("/api/v1")
public class RecordController {

  private static final String DEFAULT_NAMESPACE = "default";

  private final Memory memory;

  public RecordController(Memory memory) {
    this.memory = memory;
  }

  /** One memory by id, any version, with no type needed; its content hash is the ETag. */
  @GetMapping("/records/{id}")
  public ResponseEntity<ApiResponse<MemoryResponse>> record(
      @PathVariable String id,
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId) {
    var request = Request.of(userId, namespace, agentId);
    return memory
        .get(request.who(), request.scope(), id)
        .map(
            record ->
                ResponseEntity.ok()
                    .eTag("\"" + record.contentHash() + "\"")
                    .body(ApiResponse.success(MemoryResponse.of(record))))
        .orElseGet(
            () ->
                ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiResponse.error("Memory not found")));
  }

  /** Every version of the memory {@code id} belongs to, oldest first; 404 when there is none. */
  @GetMapping("/records/{id}/versions")
  public ResponseEntity<ApiResponse<List<MemoryResponse>>> versions(
      @PathVariable String id,
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId) {
    var request = Request.of(userId, namespace, agentId);
    var versions = memory.versions(request.who(), request.scope(), id);
    if (versions.isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("Memory not found"));
    }
    return ResponseEntity.ok(
        ApiResponse.success(versions.stream().map(MemoryResponse::of).toList()));
  }

  /**
   * The segment's memories the caller may read, every version, oldest first: all of them, or with
   * {@code since} those whose transaction time moved at or after it (recorded, superseded or
   * invalidated then).
   */
  @GetMapping("/records")
  public ResponseEntity<ApiResponse<List<MemoryResponse>>> records(
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId,
      @RequestParam(value = "since", required = false) String since) {
    var request = Request.of(userId, namespace, agentId);
    Instant from;
    try {
      from = since == null || since.isBlank() ? Instant.MIN : Instant.parse(since.trim());
    } catch (java.time.format.DateTimeParseException malformed) {
      throw new IllegalArgumentException(
          "since must be an ISO-8601 instant, got '" + since + "'", malformed);
    }
    var records = memory.since(request.who(), request.scope(), from);
    return ResponseEntity.ok(
        ApiResponse.success(records.stream().map(MemoryResponse::of).toList()));
  }

  /**
   * The segment's journal as the caller may read it, one v1 line per decision in sequence order;
   * 409 when this server keeps no readable journal ({@code memory.server.audit.journal}), which is
   * not the same answer as "no decisions".
   */
  @GetMapping("/journal")
  public ResponseEntity<ApiResponse<List<String>>> journal(
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId) {
    var request = Request.of(userId, namespace, agentId);
    var entries = memory.journal(request.who(), request.scope());
    if (entries.isEmpty()) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(
              ApiResponse.error(
                  "no readable journal on this server (memory.server.audit.journal)"));
    }
    return ResponseEntity.ok(
        ApiResponse.success(
            entries.get().stream().map(AdmissionJournal.Entry::toJsonLine).toList()));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(SecuredMemoryStore.AccessDeniedException.class)
  public ResponseEntity<ApiResponse<Void>> denied(SecuredMemoryStore.AccessDeniedException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }

  /** The principal and segment a request names; a missing user is a 400. */
  private record Request(Principal who, MemoryScope scope) {
    static Request of(String userId, String namespace, String agentId) {
      if (userId == null || userId.isBlank()) {
        throw new IllegalArgumentException("userId is required");
      }
      var tenant = namespace == null || namespace.isBlank() ? DEFAULT_NAMESPACE : namespace;
      var who =
          agentId == null || agentId.isBlank()
              ? Principal.user(userId, tenant)
              : Principal.agent(agentId, tenant, userId);
      return new Request(who, MemoryScope.of(tenant, userId));
    }
  }
}
