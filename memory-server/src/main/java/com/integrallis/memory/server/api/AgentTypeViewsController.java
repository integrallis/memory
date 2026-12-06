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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.types.AgentTypes;
import com.integrallis.memory.core.types.DecisionLog;
import com.integrallis.memory.core.types.IdentityProfile;
import com.integrallis.memory.core.types.SkillIndex;
import com.integrallis.memory.core.types.TaskGraph;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The typed views of the four agent types (#40) over REST, read-only. Records of these types are
 * written through {@code POST /api/v1/memories} with their fields under {@code metadata}, once the
 * deployment registers the types ({@code memory.server.types.verticals}, e.g. the shipped {@code
 * examples/agent-types.tsv}); each view is assembled from the records the caller may read, as of
 * {@code asOf} (an ISO-8601 instant; default now), never kept as a second store.
 *
 * <ul>
 *   <li>{@code GET /api/v1/views/tasks} - the board: every task with its open blockers, the
 *       readiness frontier and what could not be read; {@code /tasks/ready} the frontier alone
 *       (open tasks whose every blocker is done); {@code /tasks/{taskId}} one task.
 *   <li>{@code GET /api/v1/views/skills} - one index line per skill, procedures left out; {@code
 *       /skills/{name}} one skill with its procedure.
 *   <li>{@code GET /api/v1/views/decisions} - the log, each decision with its rationale and its
 *       evidence split into still believed, no longer believed and missing; {@code
 *       /decisions/{key}} one decision.
 *   <li>{@code GET /api/v1/views/identity} - every statement with its standing, and the validated
 *       ones; {@code /identity/{aspect}} the statement about one aspect, only if it may be used.
 * </ul>
 *
 * <p>Every view reports what it cannot read under {@code problems} rather than dropping it. A
 * request without a user is 400; one for a single entry that the view does not hold is 404.
 */
@RestController
@RequestMapping("/api/v1/views")
public class AgentTypeViewsController {

  private static final String DEFAULT_NAMESPACE = "default";

  private final Memory memory;

  public AgentTypeViewsController(Memory memory) {
    this.memory = memory;
  }

  /** The caller's request: who asks, which segment, as of when. */
  private record Ask(Principal who, MemoryScope scope, Instant at) {}

  private static Ask ask(String userId, String namespace, String agentId, String asOf) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    var tenant = namespace == null || namespace.isBlank() ? DEFAULT_NAMESPACE : namespace;
    var who =
        agentId == null || agentId.isBlank()
            ? Principal.user(userId, tenant)
            : Principal.agent(agentId, tenant, userId);
    Instant at;
    try {
      at = asOf == null || asOf.isBlank() ? Instant.now() : Instant.parse(asOf.strip());
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("asOf must be an ISO-8601 instant: " + asOf, e);
    }
    return new Ask(who, MemoryScope.of(tenant, userId), at);
  }

  // ------------------------------------------------------------------ tasks

  @GetMapping("/tasks")
  public ResponseEntity<ApiResponse<Map<String, Object>>> tasks(
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId,
      @RequestParam(required = false) String asOf) {
    var graph = taskGraph(ask(userId, namespace, agentId, asOf));
    var body = new LinkedHashMap<String, Object>();
    body.put("tasks", graph.tasks().stream().map(task -> task(graph, task)).toList());
    body.put("ready", graph.ready().stream().map(TaskGraph.Task::taskId).toList());
    body.put("problems", problems(graph.problems()));
    return ResponseEntity.ok(ApiResponse.success(body));
  }

  @GetMapping("/tasks/ready")
  public ResponseEntity<ApiResponse<List<Map<String, Object>>>> ready(
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId,
      @RequestParam(required = false) String asOf) {
    var graph = taskGraph(ask(userId, namespace, agentId, asOf));
    var ready = graph.ready().stream().map(task -> task(graph, task)).toList();
    return ResponseEntity.ok(ApiResponse.success(ready, ready.size() + " ready"));
  }

  @GetMapping("/tasks/{taskId}")
  public ResponseEntity<ApiResponse<Map<String, Object>>> task(
      @PathVariable String taskId,
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId,
      @RequestParam(required = false) String asOf) {
    var graph = taskGraph(ask(userId, namespace, agentId, asOf));
    return graph
        .task(taskId)
        .map(task -> ResponseEntity.ok(ApiResponse.success(task(graph, task))))
        .orElseGet(() -> notFound("no task " + taskId + " held by exactly one readable record"));
  }

  private TaskGraph taskGraph(Ask ask) {
    return memory.taskGraph(ask.who(), ask.scope(), ask.at());
  }

  private static Map<String, Object> task(TaskGraph graph, TaskGraph.Task task) {
    var out = new LinkedHashMap<String, Object>();
    out.put("taskId", task.taskId());
    out.put("status", task.status().declared());
    out.put("description", task.description());
    out.put("openBlockers", graph.openBlockersOf(task.taskId()));
    out.put("recordId", task.record().id());
    return out;
  }

  // ------------------------------------------------------------------ skills

  @GetMapping("/skills")
  public ResponseEntity<ApiResponse<Map<String, Object>>> skills(
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId,
      @RequestParam(required = false) String asOf) {
    var index = skillIndex(ask(userId, namespace, agentId, asOf));
    var body = new LinkedHashMap<String, Object>();
    body.put("lines", index.lines());
    // The index carries no procedure: that is what progressive disclosure leaves out.
    body.put(
        "skills",
        index.skills().stream()
            .map(
                skill ->
                    Map.<String, Object>of(
                        "name", skill.name(),
                        "trigger", skill.trigger(),
                        "recordId", skill.record().id()))
            .toList());
    body.put("problems", problems(index.problems()));
    return ResponseEntity.ok(ApiResponse.success(body));
  }

  @GetMapping("/skills/{name}")
  public ResponseEntity<ApiResponse<Map<String, Object>>> skill(
      @PathVariable String name,
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId,
      @RequestParam(required = false) String asOf) {
    return skillIndex(ask(userId, namespace, agentId, asOf))
        .skill(name)
        .map(
            skill ->
                ResponseEntity.ok(
                    ApiResponse.success(
                        Map.<String, Object>of(
                            "name", skill.name(),
                            "trigger", skill.trigger(),
                            "indexLine", skill.indexLine(),
                            "procedure", skill.procedure(),
                            "recordId", skill.record().id()))))
        .orElseGet(() -> notFound("no indexed skill " + name));
  }

  private SkillIndex skillIndex(Ask ask) {
    return memory.skillIndex(ask.who(), ask.scope(), ask.at());
  }

  // ------------------------------------------------------------------ decisions

  @GetMapping("/decisions")
  public ResponseEntity<ApiResponse<Map<String, Object>>> decisions(
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId,
      @RequestParam(required = false) String asOf) {
    var log = decisionLog(ask(userId, namespace, agentId, asOf));
    var body = new LinkedHashMap<String, Object>();
    body.put("decisions", log.decisions().stream().map(d -> decision(log, d)).toList());
    body.put("problems", problems(log.problems()));
    return ResponseEntity.ok(ApiResponse.success(body));
  }

  @GetMapping("/decisions/{key}")
  public ResponseEntity<ApiResponse<Map<String, Object>>> decision(
      @PathVariable String key,
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId,
      @RequestParam(required = false) String asOf) {
    var log = decisionLog(ask(userId, namespace, agentId, asOf));
    return log.decision(key)
        .map(d -> ResponseEntity.ok(ApiResponse.success(decision(log, d))))
        .orElseGet(() -> notFound("no decision " + key));
  }

  private DecisionLog decisionLog(Ask ask) {
    return memory.decisionLog(ask.who(), ask.scope(), ask.at());
  }

  private static Map<String, Object> decision(DecisionLog log, DecisionLog.Decision decision) {
    var evidence = log.evidenceOf(decision);
    var out = new LinkedHashMap<String, Object>();
    out.put("key", decision.key());
    out.put("decision", decision.decision());
    out.put("rationale", decision.rationale());
    out.put(
        "evidence",
        Map.of(
            "believed", ids(evidence.believed()),
            "noLongerBelieved", ids(evidence.noLongerBelieved()),
            "missing", evidence.missing()));
    out.put("recordId", decision.record().id());
    return out;
  }

  // ------------------------------------------------------------------ identity

  @GetMapping("/identity")
  public ResponseEntity<ApiResponse<Map<String, Object>>> identity(
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId,
      @RequestParam(required = false) String asOf) {
    var profile = identityProfile(ask(userId, namespace, agentId, asOf));
    var body = new LinkedHashMap<String, Object>();
    body.put("all", profile.all().stream().map(AgentTypeViewsController::identity).toList());
    body.put(
        "validated", profile.validated().stream().map(AgentTypeViewsController::identity).toList());
    body.put("problems", problems(profile.problems()));
    return ResponseEntity.ok(ApiResponse.success(body));
  }

  @GetMapping("/identity/{aspect}")
  public ResponseEntity<ApiResponse<Map<String, Object>>> identity(
      @PathVariable String aspect,
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId,
      @RequestParam(required = false) String asOf) {
    return identityProfile(ask(userId, namespace, agentId, asOf))
        .validated(aspect)
        .map(i -> ResponseEntity.ok(ApiResponse.success(identity(i))))
        .orElseGet(() -> notFound("no validated identity statement about " + aspect));
  }

  private IdentityProfile identityProfile(Ask ask) {
    return memory.identityProfile(ask.who(), ask.scope(), ask.at());
  }

  private static Map<String, Object> identity(IdentityProfile.Identity identity) {
    return Map.of(
        "aspect", identity.aspect(),
        "standing", identity.standing().name(),
        "statement", identity.statement(),
        "recordId", identity.record().id());
  }

  // ------------------------------------------------------------------

  private static List<Map<String, String>> problems(List<AgentTypes.Problem> problems) {
    return problems.stream()
        .map(p -> Map.of("recordId", p.recordId(), "reason", p.reason()))
        .toList();
  }

  private static List<String> ids(List<MemoryRecord> records) {
    return records.stream().map(MemoryRecord::id).toList();
  }

  private static <T> ResponseEntity<ApiResponse<T>> notFound(String message) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(message));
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
