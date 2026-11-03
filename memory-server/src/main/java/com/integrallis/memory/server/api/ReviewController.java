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
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The review queue over REST (#84). {@code GET /api/v1/review?userId=&status=OPEN} lists a
 * segment's items; {@code POST /api/v1/review/{id}/resolve} with {@code userId}, {@code action}
 * (KEEP_INCUMBENT, ACCEPT_CANDIDATE, KEEP_BOTH, DISMISS), {@code authority} and {@code reason}
 * settles one as a journalled admission. An unknown or already-settled item is 404.
 */
@RestController
@RequestMapping("/api/v1/review")
public class ReviewController {

  private static final String DEFAULT_NAMESPACE = "default";

  private final Memory memory;

  public ReviewController(Memory memory) {
    this.memory = memory;
  }

  @GetMapping
  public ResponseEntity<ApiResponse<List<ReviewItem>>> list(
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(defaultValue = "OPEN") String status) {
    var tenant = namespace == null || namespace.isBlank() ? DEFAULT_NAMESPACE : namespace;
    var items =
        memory.reviewItems(
            Principal.user(userId, tenant),
            MemoryScope.of(tenant, userId),
            ReviewItem.Status.valueOf(status.toUpperCase(Locale.ROOT)));
    return ResponseEntity.ok(
        ApiResponse.success(items, items.size() + " " + status.toLowerCase(Locale.ROOT)));
  }

  @PostMapping("/{id}/resolve")
  public ResponseEntity<ApiResponse<ReviewItem>> resolve(
      @PathVariable String id, @RequestBody Map<String, String> request) {
    var userId = require(request, "userId");
    var tenant = request.getOrDefault("namespace", DEFAULT_NAMESPACE);
    if (tenant == null || tenant.isBlank()) {
      tenant = DEFAULT_NAMESPACE;
    }
    var resolved =
        memory.resolve(
            Principal.user(userId, tenant),
            MemoryScope.of(tenant, userId),
            id,
            ReviewResolution.Action.valueOf(require(request, "action").toUpperCase(Locale.ROOT)),
            WriteAuthority.parse(require(request, "authority")),
            request.getOrDefault("reason", ""));
    return ResponseEntity.ok(ApiResponse.success(resolved, "resolved"));
  }

  private static String require(Map<String, String> request, String key) {
    var value = request.get(key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(key + " is required");
    }
    return value;
  }

  @ExceptionHandler(NoSuchElementException.class)
  public ResponseEntity<ApiResponse<Void>> notFound(NoSuchElementException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler({
    SecuredMemoryStore.AccessDeniedException.class,
    SecuredMemoryStore.ReadOnlyAttachmentException.class
  })
  public ResponseEntity<ApiResponse<Void>> denied(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }
}
