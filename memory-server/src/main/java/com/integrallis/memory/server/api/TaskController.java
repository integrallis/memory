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
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.facade.TaskEvidence;
import com.integrallis.memory.facade.TaskOptions;
import com.integrallis.memory.facade.TaskResult;
import com.integrallis.memory.facade.TaskScope;
import com.integrallis.memory.facade.TaskStatus;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import com.integrallis.memory.server.api.dto.MemoryResponse;
import com.integrallis.memory.server.api.dto.TaskRequests;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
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
 * Task scopes over REST (#292), one route per verb of the library's {@link TaskScope}: begin
 * ({@link Memory#openTask}, or {@link TaskScope#child} with {@code parentTaskId}), note ({@link
 * TaskScope#note}), end ({@link TaskScope#succeed}/{@link TaskScope#fail}, then {@link
 * TaskScope#close}), and a read-only status ({@link Memory#taskStatus}). A harness hook can end a
 * task with the outcome of its own test run.
 *
 * <p>A task spans requests, so each route after begin reaches it through {@link Memory#task}, by
 * id, as the principal the request names: the user {@code userId}, or the agent {@code agentId}
 * acting for that user (#83). Agent privacy, a read-only attachment and the isolation policy's
 * required components hold as on the session routes; a refusal is a 403, and an id that names no
 * open task (never opened, already ended, or expired) is a 404.
 */
@RestController
@RequestMapping("/api/v1/tasks")
public class TaskController {

  private final Memory memory;

  public TaskController(Memory memory) {
    this.memory = memory;
  }

  /** What begin answers: the task, and the context recalled for it once, at open. */
  public record Begun(
      String taskId, String parentTaskId, String userId, List<MemoryResponse> context) {}

  /** What a note answers: the staged note and how many the task now holds. */
  public record Noted(String taskId, String noteId, int staged) {}

  /** A settled task's {@link TaskResult}, flat, with absent values as null. */
  public record Ended(
      String taskId,
      String parentTaskId,
      String outcome,
      String settlement,
      int staged,
      int promoted,
      int duplicates,
      int refused,
      int leftStanding,
      int queuedForReview,
      int merged,
      int discarded,
      String authority,
      boolean outcomeGate,
      boolean gateRefused,
      String reason) {

    static Ended of(TaskResult result) {
      return new Ended(
          result.taskId(),
          result.parentTaskId().orElse(null),
          result.outcome().name(),
          result.settlement().name(),
          result.staged(),
          result.promoted(),
          result.duplicates(),
          result.refused(),
          result.leftStanding(),
          result.queuedForReview(),
          result.merged(),
          result.discarded(),
          result.authority().map(Enum::name).orElse(null),
          result.outcomeGate(),
          result.gateRefused(),
          result.reason());
    }
  }

  /** One child in a {@link Status}. */
  public record ChildStatus(String taskId, String state, String outcome) {}

  /** A task's {@link TaskStatus}, flat, with absent values as null. */
  public record Status(
      String taskId,
      String parentTaskId,
      String state,
      int staged,
      List<ChildStatus> children,
      String outcome,
      String settlement,
      String reason) {

    static Status of(TaskStatus status) {
      return new Status(
          status.taskId(),
          status.parentTaskId().orElse(null),
          status.state().name(),
          status.staged(),
          status.children().stream()
              .map(
                  child ->
                      new ChildStatus(
                          child.taskId(),
                          child.state().name(),
                          child.outcome().map(Enum::name).orElse(null)))
              .toList(),
          status.outcome().map(Enum::name).orElse(null),
          status.settlement().map(Enum::name).orElse(null),
          status.reason().orElse(null));
    }
  }

  /**
   * A task's state, read without changing it: {@code OPEN} or {@code SETTLED}, its notes, its
   * children and, once settled, its outcome. A settled task is reported for {@link
   * TaskScope#SETTLED_RETENTION} after it settles. 404 when no task has that id (never opened,
   * expired unsettled, or settled longer ago than that); 403 for another agent's task under agent
   * privacy.
   */
  @GetMapping("/{taskId}")
  public ResponseEntity<ApiResponse<Status>> status(
      @PathVariable String taskId,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var caller = callerOf(userId, namespace, agentId);
    return memory
        .taskStatus(caller.who(), caller.scope(), taskId)
        .map(status -> ResponseEntity.ok(ApiResponse.success(Status.of(status))))
        .orElseGet(
            () ->
                ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiResponse.error("No task " + taskId)));
  }

  /** Opens a task, or a child of {@code parentTaskId}; 404 when that parent is not open. */
  @PostMapping
  public ResponseEntity<ApiResponse<Begun>> begin(@Valid @RequestBody TaskRequests.Begin request) {
    var caller = callerOf(request.userId(), request.namespace(), request.agentId());
    var options = TaskOptions.defaults();
    if (request.contextQuery() != null && !request.contextQuery().isBlank()) {
      options =
          options.withContext(
              request.contextQuery(),
              request.contextLimit() == null
                  ? TaskOptions.DEFAULT_CONTEXT_LIMIT
                  : request.contextLimit());
    }
    if (request.onUnsettled() != null && !request.onUnsettled().isBlank()) {
      options = options.withOnUnsettled(TaskOptions.OnUnsettled.parse(request.onUnsettled()));
    }
    TaskScope task;
    if (request.parentTaskId() == null || request.parentTaskId().isBlank()) {
      task = memory.openTask(caller.who(), caller.scope(), options);
    } else {
      var parent = memory.task(caller.who(), caller.scope(), request.parentTaskId());
      if (parent.isEmpty()) {
        return notFound(request.parentTaskId());
      }
      task = parent.get().child(options);
    }
    var context =
        task.context().stream()
            .map(MemoryResponse.rendering(memory.engine().excludeStale()))
            .toList();
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(
            ApiResponse.success(
                new Begun(task.id(), task.parentId().orElse(null), request.userId(), context)));
  }

  /** Stages a note in the task; 404 when it is not open. */
  @PostMapping("/{taskId}/notes")
  public ResponseEntity<ApiResponse<Noted>> note(
      @PathVariable String taskId, @Valid @RequestBody TaskRequests.Note request) {
    var caller = callerOf(request.userId(), request.namespace(), request.agentId());
    var task = memory.task(caller.who(), caller.scope(), taskId);
    if (task.isEmpty()) {
      return notFound(taskId);
    }
    var type =
        request.memoryType() == null || request.memoryType().isBlank()
            ? "semantic"
            : request.memoryType();
    var noted = task.get().note(request.text(), type);
    var staged =
        memory.session(caller.who(), task.get().scope()).map(s -> s.staged().size()).orElse(0);
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(ApiResponse.success(new Noted(taskId, noted.id(), staged)));
  }

  /**
   * Reports the task's outcome and settles it: {@code succeeded} promotes through admission under
   * the request's {@code authority}, {@code failed} discards, and no outcome applies the task's
   * unsettled rule. 404 when it is not open; a second end of the same task is a 404.
   */
  @PostMapping("/{taskId}/end")
  public ResponseEntity<ApiResponse<Ended>> end(
      @PathVariable String taskId, @Valid @RequestBody TaskRequests.End request) {
    var caller = callerOf(request.userId(), request.namespace(), request.agentId());
    var outcome = outcomeOf(request.outcome());
    Optional<TaskEvidence> evidence = Optional.empty();
    if (outcome.filter("succeeded"::equals).isPresent()) {
      if (request.authority() == null || request.authority().isBlank()) {
        throw new IllegalArgumentException(
            "a succeeded outcome needs an authority: who reported it (VERIFIER or HOOK for a check"
                + " that ran, AGENT for the agent's own word)");
      }
      // Recorded as declared; an absent field stays absent rather than gaining a default.
      evidence =
          Optional.of(
              new TaskEvidence(
                  com.integrallis.memory.server.access.RequestIdentity.current()
                      .authority(WriteAuthority.parse(request.authority())),
                  Optional.ofNullable(request.command()),
                  Optional.ofNullable(request.exitCode()),
                  Optional.ofNullable(request.reportHash())));
    }
    var task = memory.task(caller.who(), caller.scope(), taskId);
    if (task.isEmpty()) {
      return notFound(taskId);
    }
    if (evidence.isPresent()) {
      task.get().succeed(evidence.get());
    } else if (outcome.filter("failed"::equals).isPresent()) {
      task.get().fail(request.reason());
    }
    task.get().close();
    return ResponseEntity.ok(ApiResponse.success(Ended.of(task.get().result().orElseThrow())));
  }

  private static Optional<String> outcomeOf(String outcome) {
    if (outcome == null || outcome.isBlank()) {
      return Optional.empty();
    }
    var named = outcome.strip().toLowerCase(Locale.ROOT);
    if (!named.equals("succeeded") && !named.equals("failed")) {
      throw new IllegalArgumentException(
          "outcome must be succeeded or failed, or absent to settle with no outcome; not '"
              + outcome
              + "'");
    }
    return Optional.of(named);
  }

  private static <T> ResponseEntity<ApiResponse<T>> notFound(String taskId) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND)
        .body(ApiResponse.error("No open task " + taskId));
  }

  /** Who a request acts as, and the scope its tasks belong to: narrowed to the agent it names. */
  private record Caller(Principal who, MemoryScope scope) {}

  private static Caller callerOf(String userId, String namespace, String agentId) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    // Narrowed against the credential (#458 S1): its principal, its tenant, its agent.
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    var tenant = identity.tenant(namespace);
    var who = identity.principal(tenant, userId, agentId);
    var agent = identity.agent(agentId);
    var segment = MemoryScope.of(tenant, userId);
    if (agent == null || agent.isBlank()) {
      return new Caller(who, segment);
    }
    return new Caller(who, segment.withAgent(agent));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  /** A task that has an outcome already, or whose parent has settled: the caller's conflict. */
  @ExceptionHandler(IllegalStateException.class)
  public ResponseEntity<ApiResponse<Void>> conflict(IllegalStateException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
  }

  /** A caller the task refuses: another agent's, or a scope attached read-only (#23, #83). */
  @ExceptionHandler({
    SecuredMemoryStore.AccessDeniedException.class,
    SecuredMemoryStore.ReadOnlyAttachmentException.class
  })
  public ResponseEntity<ApiResponse<Void>> refused(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }
}
