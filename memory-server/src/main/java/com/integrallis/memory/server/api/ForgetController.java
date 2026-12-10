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

import com.integrallis.memory.api.erasure.ForgetCertificate;
import com.integrallis.memory.api.erasure.ForgetPreview;
import com.integrallis.memory.api.erasure.ForgetRefusedException;
import com.integrallis.memory.api.erasure.ForgetSelector;
import com.integrallis.memory.api.erasure.StaleForgetException;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Scoped, previewable forget over REST (#85), always two steps. {@code POST
 * /api/v1/memories/forget/preview} with {@code userId}, {@code namespace} and any of {@code type},
 * {@code predicate}, {@code from}, {@code to}, {@code author} (#460: the author the engine stamped
 * on the record), {@code query} (with an optional {@code limit}, 1 to 100, default 10: what recall
 * answers for the query) lists what would be forgotten (at most 100 ids) with the segment state
 * hash the preview is bound to, and retires nothing. {@code POST /api/v1/memories/forget/apply}
 * with {@code previewId}, {@code authority}, an optional {@code reason} and optional {@code ids}
 * (absent: every listed id) retires exactly those memories and answers with a certificate. A forget
 * retires by claim and never deletes; erasure removes bytes.
 *
 * <p>Status codes: 409 for an apply without a dry run, or whose segment moved since it (with the
 * current state hash as the ETag; nothing is retired and the caller previews again); 400 for ids
 * outside the dry run, a missing or unknown authority, or a malformed window; 403 for a read-only
 * attachment, a write policy that does not let the authority supersede, or an agent naming another
 * agent's memory.
 */
@RestController
@RequestMapping("/api/v1/memories/forget")
public class ForgetController {

  /**
   * The fields each route reads. Anything else is refused (#231): a dropped narrowing field widens
   * what is previewed, and a misnamed {@code ids} on apply retires the whole preview.
   */
  private static final java.util.Set<String> PREVIEW_FIELDS =
      java.util.Set.of(
          "userId", "namespace", "type", "predicate", "from", "to", "query", "limit", "author");

  private static final java.util.Set<String> APPLY_FIELDS =
      java.util.Set.of("userId", "namespace", "previewId", "authority", "ids", "reason");

  private final Memory memory;

  public ForgetController(Memory memory) {
    this.memory = memory;
  }

  @PostMapping("/preview")
  public ResponseEntity<ApiResponse<ForgetPreview>> preview(
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "ForgetController.requireKnown: PREVIEW_FIELDS",
              partition = true)
          @RequestBody
          Map<String, Object> request) {
    requireKnown(request, PREVIEW_FIELDS, "preview");
    var userId =
        text(request, "userId")
            .orElseThrow(() -> new IllegalArgumentException("userId is required"));
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    var tenant = identity.tenant(text(request, "namespace").orElse(null));
    var query = text(request, "query");
    var limit = text(request, "limit");
    if (limit.isPresent() && query.isEmpty()) {
      throw new IllegalArgumentException("limit is given with query");
    }
    var selector =
        new ForgetSelector(
            text(request, "type"),
            text(request, "predicate"),
            text(request, "from").map(Instant::parse),
            text(request, "to").map(Instant::parse),
            query,
            limit.map(ForgetController::limitOf).orElse(ForgetSelector.DEFAULT_QUERY_LIMIT),
            text(request, "author"));
    var preview =
        memory.forgetPreview(
            identity.principal(tenant, userId, null), MemoryScope.of(tenant, userId), selector);
    return ResponseEntity.ok(
        ApiResponse.success(preview, preview.total() + " matched; nothing retired"));
  }

  @PostMapping("/apply")
  public ResponseEntity<ApiResponse<ForgetCertificate>> apply(
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "ForgetController.requireKnown: APPLY_FIELDS",
              partition = true)
          @RequestBody
          Map<String, Object> request) {
    requireKnown(request, APPLY_FIELDS, "apply");
    var userId =
        text(request, "userId")
            .orElseThrow(() -> new IllegalArgumentException("userId is required"));
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    var tenant = identity.tenant(text(request, "namespace").orElse(null));
    var previewId =
        text(request, "previewId")
            .orElseThrow(
                () -> new IllegalStateException("previewId is required: preview the forget first"));
    var authority =
        identity.authority(
            WriteAuthority.parse(
                text(request, "authority")
                    .orElseThrow(
                        () -> new SecuredMemoryStore.MissingWriteAuthorityException("(forget)"))));
    var ids =
        request.get("ids") instanceof List<?> list
            ? list.stream().map(String::valueOf).toList()
            : null;
    var certificate =
        memory.forgetApply(
            identity.principal(tenant, userId, null),
            MemoryScope.of(tenant, userId),
            previewId,
            ids,
            authority,
            text(request, "reason").orElse(null));
    return ResponseEntity.ok(
        ApiResponse.success(
            certificate, "retired " + certificate.forgotten().size() + " memories"));
  }

  private static void requireKnown(
      Map<String, Object> request, java.util.Set<String> fields, String route) {
    var unknown = new java.util.TreeSet<>(request.keySet());
    unknown.removeAll(fields);
    if (!unknown.isEmpty()) {
      throw new IllegalArgumentException(
          "forget "
              + route
              + " does not take "
              + unknown
              + "; it takes "
              + new java.util.TreeSet<>(fields)
              + (unknown.contains("memoryType") ? " (the type is named type here)" : ""));
    }
  }

  private static int limitOf(String value) {
    try {
      return Integer.parseInt(value.strip());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("limit must be a whole number: " + value, e);
    }
  }

  /**
   * The selectors a dry run takes, as {@code /api/v1/config} reports them ({@code
   * forgetSelectors}): one string a harness can assert whole.
   */
  public static String describeSelectors() {
    return "type predicate from to author query=recall(limit default "
        + ForgetSelector.DEFAULT_QUERY_LIMIT
        + " max "
        + ForgetSelector.CAP
        + ",touch=false) dryRun=mandatory apply=ids-from-dry-run";
  }

  private static Optional<String> text(Map<String, Object> request, String key) {
    var value = request.get(key);
    return value == null || String.valueOf(value).isBlank()
        ? Optional.empty()
        : Optional.of(String.valueOf(value));
  }

  /** The segment moved since the dry run: 409 with the current state hash as the ETag. */
  @ExceptionHandler(StaleForgetException.class)
  public ResponseEntity<ApiResponse<Void>> stale(StaleForgetException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .eTag("\"" + e.currentState() + "\"")
        .body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(IllegalStateException.class)
  public ResponseEntity<ApiResponse<Void>> noDryRun(IllegalStateException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler({IllegalArgumentException.class, java.time.format.DateTimeParseException.class})
  public ResponseEntity<ApiResponse<Void>> badRequest(RuntimeException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler({
    SecuredMemoryStore.AccessDeniedException.class,
    SecuredMemoryStore.ReadOnlyAttachmentException.class,
    ForgetRefusedException.class
  })
  public ResponseEntity<ApiResponse<Void>> denied(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }
}
