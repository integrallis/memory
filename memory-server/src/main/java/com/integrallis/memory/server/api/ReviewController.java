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
import com.integrallis.memory.api.review.ResolutionRefusedException;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.StaleProposalException;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.facade.ProposalReview;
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
 * The review queue over REST (#84). {@code GET /api/v1/review?userId=&status=OPEN&olderThan=PT1H}
 * lists a segment's items, optionally only those that have waited at least an ISO-8601 duration;
 * {@code POST /api/v1/review/{id}/resolve} with {@code userId}, an optional {@code agentId} (an
 * agent acting for that user, as on the memory endpoints), {@code action} (KEEP_INCUMBENT,
 * ACCEPT_CANDIDATE, KEEP_BOTH, DISMISS), {@code authority} and {@code reason} settles one as a
 * journalled admission naming the resolver. Listing is a read; resolving is a write, so a caller
 * that does not act for the segment, a read-only attachment, or an authority the segment's write
 * policy refuses is 403. An unknown or already-settled item is 404; a malformed parameter is 400.
 *
 * <p>Accepting a conflict's candidate over an incumbent more trusted than the candidate needs a
 * reviewer (#518): an {@code X-Trust-Credential} with the verifier or operator role whose own trust
 * ({@code memory.server.trust.*} for its id) reaches the incumbent's. The resolution then names the
 * reviewer in asserted mode. Under credential identity the authenticated principal remains the
 * resolver, retaining its access restrictions and role rank; the supplemental credential only
 * supplies trust. Without one, or with a credential below the incumbent, it is 403, journalled
 * REFUSED, and the item stays open; an unrecognised credential or one without either role is 403
 * too.
 *
 * <p>The list includes dreamed proposals (#29) as items of kind {@code PROPOSAL}, whose {@code
 * candidateId} is the proposal id that {@code /api/v1/dreaming/proposals/{id}/diff} renders.
 * Resolving one decides the proposal: ACCEPT_CANDIDATE accepts it, KEEP_INCUMBENT or DISMISS
 * rejects it, KEEP_BOTH is 400. Acceptance answers as {@code /api/v1/dreaming} does: a segment that
 * moved since the proposal is 409 with the current state hash as the ETag, a proposal refused
 * before any write is 409 and stays open. An incomplete commit is also 409, with completed changes
 * in the response; it consumes the proposal and closes the item.
 *
 * <p>A predicate consolidation plan queued for review (#54, {@code POST
 * /api/v1/memories/predicates/consolidation/review}) is an item of kind {@code
 * PREDICATE_CONSOLIDATION} whose {@code candidateId} is the plan id. ACCEPT_CANDIDATE applies it as
 * a compare-and-set: a segment that moved since the plan is 409 and the item stays open, an
 * authority the scope may not re-key with is 403. KEEP_INCUMBENT and DISMISS discard it, KEEP_BOTH
 * is 400, and a plan no longer held (the server restarted) is 404 on acceptance.
 */
@RestController
@RequestMapping("/api/v1/review")
public class ReviewController {

  private final Memory memory;
  private final com.integrallis.memory.api.provenance.TrustPolicy trustPolicy;
  private final com.integrallis.memory.server.access.TrustCredentials trustCredentials;

  public ReviewController(
      Memory memory,
      com.integrallis.memory.api.provenance.TrustPolicy trustPolicy,
      com.integrallis.memory.server.access.TrustCredentials trustCredentials) {
    this.memory = memory;
    this.trustPolicy = trustPolicy;
    this.trustCredentials = trustCredentials;
  }

  @GetMapping
  public ResponseEntity<ApiResponse<List<ReviewItem>>> list(
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId,
      @RequestParam(defaultValue = "OPEN") String status,
      @RequestParam(required = false) String olderThan) {
    var tenant = com.integrallis.memory.server.access.RequestIdentity.current().tenant(namespace);
    var who = principalFor(userId, tenant, agentId);
    var scope = MemoryScope.of(tenant, userId);
    var state = ReviewItem.Status.valueOf(status.toUpperCase(Locale.ROOT));
    var items =
        olderThan == null || olderThan.isBlank()
            ? memory.reviewItems(who, scope, state)
            : memory.reviewItems(who, scope, state, durationOf(olderThan));
    return ResponseEntity.ok(
        ApiResponse.success(items, items.size() + " " + status.toLowerCase(Locale.ROOT)));
  }

  @PostMapping("/{id}/resolve")
  public ResponseEntity<ApiResponse<ReviewItem>> resolve(
      @PathVariable String id,
      @org.springframework.web.bind.annotation.RequestHeader(
              value = com.integrallis.memory.server.access.TrustCredentials.HEADER,
              required = false)
          String trustCredential,
      @com.integrallis.memory.server.api.RequestKeys({
            "userId",
            "namespace",
            "agentId",
            "action",
            "authority",
            "reason"
          })
          @RequestBody
          Map<String, String> request) {
    var userId = require(request, "userId");
    // Narrowed against the credential (#458 S1): its tenant, and a partition it reaches.
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    var tenant = identity.tenant(request.get("namespace"));
    identity.requirePartition(tenant, userId);
    // A supplemental reviewer credential supplies trust (#518), not a replacement for the
    // authenticated principal's roles or record access (#464). Asserted mode retains the legacy
    // reviewer attribution. Neither trust nor rank comes from a request field.
    var reviewer = trustCredentials.reviewer(trustPolicy, tenant, trustCredential);
    var caller = principalFor(userId, tenant, request.get("agentId"));
    var who =
        caller.credentialed()
            ? caller
            : reviewer.map(r -> Principal.service(r.binding().id(), tenant, userId)).orElse(caller);
    // A predicate consolidation plan is decided by the user or an operator (owner decision
    // 2026-12-06): a reviewer credential carrying only the verifier role does not decide one.
    if (reviewer.isPresent()
        && !reviewer
            .get()
            .binding()
            .roles()
            .contains(com.integrallis.memory.server.access.TrustCredentials.Role.OPERATOR)
        && isPredicateConsolidation(who, MemoryScope.of(tenant, userId), id)) {
      throw new SecuredMemoryStore.AccessDeniedException(
          who, "decide predicate consolidation " + id + " (an operator's or the user's decision)");
    }
    var vouched =
        reviewer
            .map(com.integrallis.memory.server.access.TrustCredentials.Reviewer::trust)
            .orElse(com.integrallis.memory.api.provenance.Trust.REPORTED);
    var resolved =
        memory.resolve(
            who,
            MemoryScope.of(tenant, userId),
            id,
            ReviewResolution.Action.valueOf(require(request, "action").toUpperCase(Locale.ROOT)),
            identity.authority(WriteAuthority.parse(require(request, "authority"))),
            vouched,
            request.getOrDefault("reason", ""));
    return ResponseEntity.ok(ApiResponse.success(resolved, "resolved"));
  }

  /** Whether the open item {@code id} in the segment is a predicate consolidation plan (#54). */
  private boolean isPredicateConsolidation(Principal who, MemoryScope scope, String id) {
    return memory.reviewItems(who, scope, ReviewItem.Status.OPEN).stream()
        .anyMatch(
            item -> item.id().equals(id) && item.kind() == ReviewItem.Kind.PREDICATE_CONSOLIDATION);
  }

  /** The user, or an agent acting for them: the same rule the memory endpoints apply. */
  private static Principal principalFor(String userId, String tenant, String agentId) {
    // Under a credential, the credential's principal, the fields narrowed against it (#458 S1).
    return com.integrallis.memory.server.access.RequestIdentity.current()
        .principal(tenant, userId, agentId);
  }

  private static java.time.Duration durationOf(String text) {
    try {
      return java.time.Duration.parse(text);
    } catch (java.time.format.DateTimeParseException e) {
      throw new IllegalArgumentException(
          "olderThan must be an ISO-8601 duration such as PT1H: " + text, e);
    }
  }

  private static String require(Map<String, String> request, String key) {
    var value = request.get(key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(key + " is required");
    }
    return value;
  }

  /** A proposal whose segment moved since its basis: nothing applied, the item stays open. */
  @ExceptionHandler(StaleProposalException.class)
  public ResponseEntity<ApiResponse<Void>> stale(StaleProposalException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .eTag("\"" + e.currentState() + "\"")
        .body(ApiResponse.error(e.getMessage()));
  }

  /**
   * A predicate consolidation plan (#54) whose segment moved since it was computed: nothing
   * applied, the item stays open, and the current fingerprint is the ETag.
   */
  @ExceptionHandler(com.integrallis.memory.api.admission.StaleWriteException.class)
  public ResponseEntity<ApiResponse<Void>> stalePlan(
      com.integrallis.memory.api.admission.StaleWriteException e) {
    var response = ResponseEntity.status(HttpStatus.CONFLICT);
    e.currentHash().ifPresent(hash -> response.eTag("\"" + hash + "\""));
    return response.body(ApiResponse.error(e.getMessage()));
  }

  /** A proposal refused before any write stays open, as on the dreaming paths. */
  @ExceptionHandler(ProposalReview.ProposalRefusedException.class)
  public ResponseEntity<ApiResponse<Void>> refused(ProposalReview.ProposalRefusedException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
  }

  /** The proposal is consumed; report completed changes without implying a rollback. */
  @ExceptionHandler(ProposalReview.AcceptanceIncompleteException.class)
  public ResponseEntity<ApiResponse<Map<String, Object>>> incomplete(
      ProposalReview.AcceptanceIncompleteException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ProposalResponses.incomplete(e));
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
    SecuredMemoryStore.ReadOnlyAttachmentException.class,
    ResolutionRefusedException.class
  })
  public ResponseEntity<ApiResponse<Void>> denied(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }
}
