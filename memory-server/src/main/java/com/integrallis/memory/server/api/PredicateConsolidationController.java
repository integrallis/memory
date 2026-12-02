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
 * <p>Applying a plan is not offered: it is a write that retires and re-keys claims, and #54 routes
 * it through a person ({@code PredicateConsolidationPlan.render()} shown first), for which no
 * review flow exists yet.
 */
@RestController
@RequestMapping("/api/v1/memories/predicates")
public class PredicateConsolidationController {

  private static final String DEFAULT_NAMESPACE = "default";

  private final Memory memory;

  public PredicateConsolidationController(Memory memory) {
    this.memory = memory;
  }

  /** The dry-run plan for the caller's segment; 400 without a user, 403 for an isolated agent. */
  @GetMapping("/consolidation")
  public ResponseEntity<ApiResponse<Map<String, Object>>> preview(
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    var tenant = namespace == null || namespace.isBlank() ? DEFAULT_NAMESPACE : namespace;
    var who =
        agentId == null || agentId.isBlank()
            ? Principal.user(userId, tenant)
            : Principal.agent(agentId, tenant, userId);
    var plan = memory.previewPredicateConsolidation(who, MemoryScope.of(tenant, userId));
    return ResponseEntity.ok(ApiResponse.success(toBody(plan)));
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

  @ExceptionHandler(SecuredMemoryStore.AccessDeniedException.class)
  public ResponseEntity<ApiResponse<Void>> denied(SecuredMemoryStore.AccessDeniedException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }
}
