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
import com.integrallis.memory.core.consolidation.PredicateConsolidationPlan;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * The predicate consolidation dry run (#54) over REST, read-only: {@code GET
 * /api/v1/memories/predicates/consolidation} answers what folding differently-named relations under
 * the installed equivalence (the declared vocabulary, {@code memory.server.facts.vocabulary}) would
 * do to a segment: the merges with their evidence, every claim that would move key, and the
 * supersessions that would start or stop firing. It writes nothing, touches no access time and
 * journals nothing; with no vocabulary the plan is empty.
 *
 * <p>{@code signal=domain-agreement&threshold=t} computes the plan under #53's object-domain signal
 * instead ({@code PredicateEquivalence.fromDomainAgreement} over the segment's own claim objects).
 * The threshold has no default: #53's labelled sweep has not run, so none is endorsed. Without
 * {@code signal} the plan is the installed equivalence's, as before.
 *
 * <p>Applying goes through a person (#54): {@code POST .../consolidation/review} queues the plan as
 * a {@code PREDICATE_CONSOLIDATION} review item, and resolving that item with ACCEPT_CANDIDATE on
 * {@code /api/v1/review/{id}/resolve} applies it as a compare-and-set. {@code POST
 * .../consolidation/{planId}/revert} undoes an applied plan by writing more history.
 */
@RestController
@RequestMapping("/api/v1/memories/predicates")
public class PredicateConsolidationController {

  /** The one named signal besides the installed equivalence: #53's object-domain agreement. */
  static final String DOMAIN_AGREEMENT = "domain-agreement";

  private final Memory memory;

  public PredicateConsolidationController(Memory memory) {
    this.memory = memory;
  }

  /** The dry-run plan for the caller's segment; 400 without a user, 403 for an isolated agent. */
  @GetMapping("/consolidation")
  public ResponseEntity<ApiResponse<Map<String, Object>>> preview(
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId,
      @RequestParam(value = "signal", required = false) String signal,
      @RequestParam(value = "threshold", required = false) String threshold) {
    var who = principal(userId, namespace, agentId);
    var plan = plan(who, MemoryScope.of(who.tenantId(), userId), signal, threshold);
    return ResponseEntity.ok(ApiResponse.success(toBody(plan)));
  }

  /**
   * Computes the dry-run plan, as {@code GET /consolidation} does, and queues it for review (#54):
   * 201 with the open item and the plan. A plan that proposes nothing is a 400; queueing it is
   * refused (403) as curating the segment is.
   */
  @PostMapping("/consolidation/review")
  public ResponseEntity<ApiResponse<Map<String, Object>>> queue(
      @com.integrallis.memory.server.api.RequestKeys({
            "userId",
            "namespace",
            "agentId",
            "signal",
            "threshold"
          })
          @RequestBody
          Map<String, String> request) {
    var userId = request.get("userId");
    var who = principal(userId, request.get("namespace"), request.get("agentId"));
    var scope = MemoryScope.of(who.tenantId(), userId);
    var plan = plan(who, scope, request.get("signal"), request.get("threshold"));
    var item = memory.queuePredicateConsolidation(who, scope, plan);
    var body = new LinkedHashMap<String, Object>();
    body.put("item", item);
    body.put("plan", toBody(plan));
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(ApiResponse.success(body, "queued for review as " + item.id()));
  }

  /**
   * Reverts an applied plan (#54): the versions written, plan version id to restored id. Only a
   * user reverts (403 for an agent, owner decision 2026-12-06), under the user's own authority; a
   * plan id no record in the segment carries is 404.
   */
  @PostMapping("/consolidation/{planId}/revert")
  public ResponseEntity<ApiResponse<Map<String, Object>>> revert(
      @PathVariable String planId,
      @com.integrallis.memory.server.api.RequestKeys({"userId", "namespace", "agentId"})
          @RequestBody
          Map<String, String> request) {
    var userId = request.get("userId");
    var who = principal(userId, request.get("namespace"), request.get("agentId"));
    // A revert writes under the user's own authority, HUMAN: a credential that may not write with
    // it may not revert (#458 S1); under asserted identity this checks nothing.
    com.integrallis.memory.server.access.RequestIdentity.current()
        .authority(com.integrallis.memory.api.provenance.WriteAuthority.HUMAN);
    var outcome =
        memory.revertPredicateConsolidation(who, MemoryScope.of(who.tenantId(), userId), planId);
    var body = new LinkedHashMap<String, Object>();
    body.put("planId", outcome.planId());
    body.put("versions", outcome.versions());
    body.put("supersessionsFired", outcome.supersessionsFired());
    return ResponseEntity.ok(ApiResponse.success(body));
  }

  /**
   * The user, or an agent acting for them, narrowed against the request's credential (#458 S1); 400
   * without a user.
   */
  private static Principal principal(String userId, String namespace, String agentId) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    // Narrowed against the credential (#458 S1).
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    return identity.principal(identity.tenant(namespace), userId, agentId);
  }

  /**
   * The plan under the named signal: absent, the installed equivalence; {@code domain-agreement},
   * #53's object-domain signal at the given threshold, which is required. Anything else is a 400.
   */
  private com.integrallis.memory.core.consolidation.PredicateConsolidationPlan plan(
      Principal who, MemoryScope scope, String signal, String threshold) {
    if (signal == null || signal.isBlank()) {
      if (threshold != null && !threshold.isBlank()) {
        throw new IllegalArgumentException("threshold applies only with signal=domain-agreement");
      }
      return memory.previewPredicateConsolidation(who, scope);
    }
    if (!DOMAIN_AGREEMENT.equals(signal)) {
      throw new IllegalArgumentException(
          "unknown signal '"
              + signal
              + "'; known: "
              + DOMAIN_AGREEMENT
              + " (or none, for the installed equivalence)");
    }
    if (threshold == null || threshold.isBlank()) {
      throw new IllegalArgumentException(
          "signal=domain-agreement needs a threshold in [0, 1]; none is endorsed (#53)");
    }
    double value;
    try {
      value = Double.parseDouble(threshold.strip());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("threshold must be a number in [0, 1]: " + threshold, e);
    }
    return memory.previewPredicateConsolidationByDomainAgreement(who, scope, value);
  }

  /** The plan as plain JSON: every field, and its {@code render()} for a person. */
  static Map<String, Object> toBody(PredicateConsolidationPlan plan) {
    var body = new LinkedHashMap<String, Object>();
    body.put("id", plan.id());
    body.put("scope", plan.scope().segmentKey());
    body.put("signal", plan.signal());
    body.put("fingerprint", plan.fingerprint());
    body.put("empty", plan.isEmpty());
    body.put(
        "merges",
        plan.merges().stream()
            .map(
                merge ->
                    Map.of(
                        "target", merge.target(),
                        "members",
                            merge.members().stream()
                                .map(
                                    member ->
                                        Map.of(
                                            "predicate", member.predicate(),
                                            "claims", member.claims(),
                                            "subjects", member.subjects()))
                                .toList(),
                        "signalEdges", merge.signalEdges(),
                        "sharedSubjects", merge.sharedSubjects(),
                        "keysBefore", merge.keysBefore(),
                        "keysAfter", merge.keysAfter()))
            .toList());
    body.put(
        "moves",
        plan.moves().stream()
            .map(
                move ->
                    Map.of(
                        "recordId", move.recordId(),
                        "subject", move.subject(),
                        "from", move.from(),
                        "to", move.to()))
            .toList());
    body.put("newlyFiring", supersessions(plan.newlyFiring()));
    body.put("stoppedFiring", supersessions(plan.stoppedFiring()));
    var totals = plan.totals();
    body.put(
        "totals",
        Map.of(
            "claims", totals.claims(),
            "predicatesBefore", totals.predicatesBefore(),
            "predicatesAfter", totals.predicatesAfter(),
            "keysBefore", totals.keysBefore(),
            "keysAfter", totals.keysAfter(),
            "skippedUnderReview", totals.skippedUnderReview()));
    body.put("rendered", plan.render());
    return body;
  }

  private static List<Map<String, String>> supersessions(
      List<PredicateConsolidationPlan.Supersession> list) {
    return list.stream()
        .map(
            s ->
                Map.of(
                    "subject", s.subject(),
                    "earlierId", s.earlierId(),
                    "earlierPredicate", s.earlierPredicate(),
                    "laterId", s.laterId(),
                    "laterPredicate", s.laterPredicate()))
        .toList();
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler({
    SecuredMemoryStore.AccessDeniedException.class,
    SecuredMemoryStore.ReadOnlyAttachmentException.class,
    IllegalStateException.class
  })
  public ResponseEntity<ApiResponse<Void>> denied(RuntimeException e) {
    // IllegalStateException: the scope's write policy does not let the authority re-key
    // (MemoryStore.revertPredicateConsolidation, journalled REFUSED).
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }

  /** A plan id no record in the segment carries (revert). */
  @ExceptionHandler(java.util.NoSuchElementException.class)
  public ResponseEntity<ApiResponse<Void>> notFound(java.util.NoSuchElementException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
  }

  /** The segment was erased since the plan was read (#317, #340): nothing queued. */
  @ExceptionHandler(com.integrallis.memory.core.MemoryStore.StaleErasureEpochException.class)
  public ResponseEntity<ApiResponse<Void>> erased(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
  }
}
