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
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Per-principal scope attachments over REST (#23): {@code POST /api/v1/attachments} with {@code
 * userId} (the principal, as every REST write names it), {@code namespace}, {@code scope} (the
 * attached scope's owner) and {@code mode} ({@code READ_ONLY} or {@code READ_WRITE}). A read-only
 * attachment refuses that principal's writes to the scope with 403; asking to widen one is 409.
 */
@RestController
@RequestMapping("/api/v1/attachments")
public class AttachmentController {

  private final Memory memory;

  public AttachmentController(Memory memory) {
    this.memory = memory;
  }

  @PostMapping
  public ResponseEntity<ApiResponse<String>> attach(
      @com.integrallis.memory.server.api.RequestKeys({"userId", "scope", "mode", "namespace"})
          @RequestBody
          Map<String, String> request) {
    var userId = require(request, "userId");
    var scopeOwner = require(request, "scope");
    var mode = AccessMode.valueOf(require(request, "mode").toUpperCase(Locale.ROOT));
    // Under a credential the attached principal is the credential's own, so an attachment still
    // only narrows the caller itself (#458 S1); naming who else to attach is slice S2.
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    var tenant = identity.tenant(request.get("namespace"));
    identity.requirePartition(tenant, scopeOwner);
    var who = identity.principal(tenant, userId, null);
    memory.attach(who, MemoryScope.of(tenant, scopeOwner), mode);
    // The caller's attachments only (#489 review): never every tenant's.
    return ResponseEntity.ok(ApiResponse.success(memory.attachments(who), "attached " + mode));
  }

  /**
   * The attachments that concern the caller: its own, and those onto its segment. Before the #489
   * review this listed every tenant's attachments to any caller.
   */
  @GetMapping
  public ResponseEntity<ApiResponse<String>> list(
      // The principal whose attachments are listed, not a partition: scope and actingFor are not
      // its aliases here (review of #673; on POST, scope is the partition).
      @NamesAPrincipal @org.springframework.web.bind.annotation.RequestParam(required = false)
          String userId,
      @org.springframework.web.bind.annotation.RequestParam(required = false) String namespace) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    var tenant = identity.tenant(namespace);
    return ResponseEntity.ok(
        ApiResponse.success(memory.attachments(identity.principal(tenant, userId, null))));
  }

  private static String require(Map<String, String> request, String key) {
    var value = request.get(key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(key + " is required");
    }
    return value;
  }

  @ExceptionHandler(SecuredMemoryStore.AttachmentWideningException.class)
  public ResponseEntity<ApiResponse<Void>> widening(
      SecuredMemoryStore.AttachmentWideningException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }
}
