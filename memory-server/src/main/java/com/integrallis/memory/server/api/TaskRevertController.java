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
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.TaskRevertPlan;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A compensating revert of one task's direct writes over REST (#293), always two steps. {@code POST
 * /api/v1/memories/task-revert/preview} with {@code userId}, {@code namespace}, {@code agentId},
 * {@code writerAgentId}, {@code sessionId}, {@code since} (an ISO-8601 instant: when the task
 * started) and optionally {@code until} (when it ended) lists what would be retired, reinstated,
 * held for review and left alone, with the fingerprint the dry run is bound to, and changes
 * nothing. {@code POST /api/v1/memories/task-revert/apply} with the same fields plus {@code
 * fingerprint} and {@code authority} does it and answers with what was done.
 *
 * <p>The task is named by its writer: {@code writerAgentId} when given, else the request's {@code
 * agentId} (none: the user's own direct writes), and the session when given. The principal is the
 * request's, as on every write route: the user may revert their own writes and any of their agents'
 * tasks; an agent only its own (403 otherwise). A revert retires by claim and writes reinstated
 * beliefs as new versions; it never deletes.
 *
 * <p>Status codes: 400 for a missing user, a malformed {@code since}, an unknown field or a missing
 * or unknown authority; 409 when the segment moved since the dry run (nothing is reverted; preview
 * again); 403 for a read-only attachment or a write policy that does not let the authority admit
 * and supersede.
 */
@RestController
@RequestMapping("/api/v1/memories/task-revert")
public class TaskRevertController {

  /** The fields each route reads; anything else is refused (#231). */
  private static final Set<String> PREVIEW_FIELDS =
      Set.of("userId", "namespace", "agentId", "writerAgentId", "sessionId", "since", "until");

  private static final Set<String> APPLY_FIELDS =
      Set.of(
          "userId",
          "namespace",
          "agentId",
          "writerAgentId",
          "sessionId",
          "since",
          "until",
          "fingerprint",
          "authority");

  private final Memory memory;

  public TaskRevertController(Memory memory) {
    this.memory = memory;
  }

  /** The request's writer, principal and window. */
  private record Task(Principal who, MemoryScope writer, Instant since, Instant until) {

    static Task of(Map<String, Object> request) {
      var userId =
          text(request, "userId")
              .orElseThrow(() -> new IllegalArgumentException("userId is required"));
      // Narrowed against the credential (#458 S1).
      var identity = com.integrallis.memory.server.access.RequestIdentity.current();
      var tenant = identity.tenant(text(request, "namespace").orElse(null));
      var who = identity.principal(tenant, userId, text(request, "agentId").orElse(null));
      var agentId =
          Optional.ofNullable(identity.agent(text(request, "agentId").orElse(null)))
              .filter(a -> !a.isBlank());
      var since =
          text(request, "since")
              .map(Task::instant)
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "since is required: the ISO-8601 instant the task started"));
      var until = text(request, "until").map(Task::instant).orElse(null);
      // The writer is the caller's own agent, or the agent the user names (review N6); the
      // facade refuses an agent naming any writer but itself.
      var writerAgent = text(request, "writerAgentId").or(() -> agentId);
      var writer = MemoryScope.of(tenant, userId);
      if (writerAgent.isPresent()) {
        writer = writer.withAgent(writerAgent.get());
      }
      var sessionId = text(request, "sessionId");
      if (sessionId.isPresent()) {
        writer = writer.withSession(sessionId.get());
      }
      return new Task(who, writer, since, until);
    }

    private static Instant instant(String value) {
      try {
        return Instant.parse(value);
      } catch (java.time.format.DateTimeParseException e) {
        throw new IllegalArgumentException(
            "since and until must be ISO-8601 instants, e.g. 2026-09-07T00:00:00Z: " + value, e);
      }
    }
  }

  @PostMapping("/preview")
  public ResponseEntity<ApiResponse<Map<String, Object>>> preview(
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "TaskRevertController.requireKnown: PREVIEW_FIELDS",
              partition = true)
          @RequestBody
          Map<String, Object> request) {
    requireKnown(request, PREVIEW_FIELDS, "preview");
    var task = Task.of(request);
    var plan = memory.previewTaskRevert(task.who(), task.writer(), task.since(), task.until());
    return ResponseEntity.ok(
        ApiResponse.success(
            toBody(plan),
            plan.retire().size()
                + " to retire, "
                + plan.reinstate().size()
                + " to reinstate, "
                + plan.review().size()
                + " for review; nothing changed (dry run)"));
  }

  @PostMapping("/apply")
  public ResponseEntity<ApiResponse<Map<String, Object>>> apply(
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "TaskRevertController.requireKnown: APPLY_FIELDS",
              partition = true)
          @RequestBody
          Map<String, Object> request) {
    requireKnown(request, APPLY_FIELDS, "apply");
    var task = Task.of(request);
    var fingerprint =
        text(request, "fingerprint")
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "fingerprint is required: preview the task revert first"));
    var authority =
        com.integrallis.memory.server.access.RequestIdentity.current()
            .authority(
                WriteAuthority.parse(
                    text(request, "authority")
                        .orElseThrow(
                            () ->
                                new SecuredMemoryStore.MissingWriteAuthorityException(
                                    "(task revert)"))));
    var outcome =
        memory.applyTaskRevert(
            task.who(), task.writer(), task.since(), task.until(), fingerprint, authority);
    var body = new LinkedHashMap<String, Object>();
    body.put("revertId", outcome.revertId());
    body.put("retired", outcome.retired());
    body.put(
        "reinstated",
        outcome.reinstated().stream()
            .map(r -> Map.of("incumbentId", r.incumbentId(), "restoredId", r.restoredId()))
            .toList());
    body.put("reviewItems", outcome.reviewItems());
    return ResponseEntity.ok(
        ApiResponse.success(
            body,
            "retired "
                + outcome.retired().size()
                + ", reinstated "
                + outcome.reinstated().size()
                + ", held for review "
                + outcome.reviewItems().size()));
  }

  /** The plan as plain JSON: every field, and its {@code render()} for a person. */
  static Map<String, Object> toBody(TaskRevertPlan plan) {
    var body = new LinkedHashMap<String, Object>();
    body.put("scope", plan.writer().segmentKey());
    body.put("agentId", plan.writer().agentId().orElse(null));
    body.put("sessionId", plan.writer().sessionId().orElse(null));
    body.put("since", plan.since().toString());
    body.put("until", plan.until().map(Instant::toString).orElse(null));
    body.put("fingerprint", plan.fingerprint());
    body.put("empty", plan.isEmpty());
    body.put("retire", plan.retire());
    body.put(
        "reinstate",
        plan.reinstate().stream()
            .map(r -> Map.of("incumbentId", r.incumbentId(), "supersededBy", r.supersededBy()))
            .toList());
    body.put("review", held(plan.review()));
    body.put("left", held(plan.left()));
    body.put("rendered", plan.render());
    return body;
  }

  private static List<Map<String, Object>> held(List<TaskRevertPlan.Held> list) {
    return list.stream()
        .map(
            h -> {
              var row = new LinkedHashMap<String, Object>();
              row.put("kind", h.kind().name());
              row.put("recordId", h.recordId());
              row.put("taskWriteId", h.taskWriteId());
              row.put("currentId", h.currentId().orElse(null));
              row.put("reason", h.reason());
              return (Map<String, Object>) row;
            })
        .toList();
  }

  private static void requireKnown(Map<String, Object> request, Set<String> fields, String route) {
    var unknown = new java.util.TreeSet<>(request.keySet());
    unknown.removeAll(fields);
    if (!unknown.isEmpty()) {
      throw new IllegalArgumentException(
          "task revert "
              + route
              + " does not take "
              + unknown
              + "; it takes "
              + new java.util.TreeSet<>(fields));
    }
  }

  private static Optional<String> text(Map<String, Object> request, String key) {
    var value = request.get(key);
    return value == null || String.valueOf(value).isBlank()
        ? Optional.empty()
        : Optional.of(String.valueOf(value));
  }

  /** The segment moved since the dry run: 409, nothing reverted. */
  @ExceptionHandler(TaskRevertPlan.StaleException.class)
  public ResponseEntity<ApiResponse<Void>> stale(TaskRevertPlan.StaleException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler({
    SecuredMemoryStore.AccessDeniedException.class,
    SecuredMemoryStore.ReadOnlyAttachmentException.class,
    TaskRevertPlan.RefusedException.class
  })
  public ResponseEntity<ApiResponse<Void>> denied(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }
}
