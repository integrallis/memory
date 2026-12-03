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
import com.integrallis.memory.api.temporal.InvalidationEvent;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The invalidation-event webhook (#26): {@code POST /api/v1/events} with {@code userId}, {@code
 * namespace}, {@code source}, {@code subject}, {@code predicate} (a pattern; {@code *} is a
 * wildcard; #193: the subject and a literal predicate are keyed as claims are, a pattern is matched
 * as written against the keyed predicates), {@code reason} (an {@code InvalidationReason}), {@code
 * authority}, optional {@code occurredAt}, {@code reference} and {@code agentId} (the agent
 * applying it for the user). Closes the matching open claims and answers with their ids; 403 and
 * nothing closed when the caller may not close every one of them. Off unless {@code
 * memory.server.events.enabled}: a deploy hook must not start retiring claims because a server was
 * upgraded, and with it off the endpoint answers 409 and nothing changes.
 */
@RestController
@RequestMapping("/api/v1/events")
public class EventController {

  private static final String DEFAULT_NAMESPACE = "default";

  /** The fields an event body may carry; anything else is a 400 (#244). */
  private static final java.util.Set<String> FIELDS =
      java.util.Set.of(
          "userId",
          "namespace",
          "agentId",
          "source",
          "subject",
          "predicate",
          "reason",
          "authority",
          "occurredAt",
          "reference");

  private final Memory memory;
  private final boolean enabled;
  private final com.integrallis.memory.api.inference.PredicateResolver predicates;

  public EventController(
      Memory memory,
      com.integrallis.memory.server.profile.MemoryProfile profile,
      com.integrallis.memory.api.inference.PredicateResolver predicates) {
    this.memory = memory;
    this.enabled = profile.eventsEnabled();
    this.predicates = predicates;
  }

  @PostMapping
  public ResponseEntity<ApiResponse<List<String>>> apply(
      @com.integrallis.memory.server.api.RequestKeys(checkedBy = "EventController.apply: FIELDS")
          @RequestBody
          Map<String, String> request) {
    // An event closes claims, so an unknown field is refused rather than dropped (#244).
    var unknown = new java.util.TreeSet<>(request.keySet());
    unknown.removeAll(FIELDS);
    if (!unknown.isEmpty()) {
      throw new IllegalArgumentException(
          "unknown fields " + unknown + "; this route takes " + new java.util.TreeSet<>(FIELDS));
    }
    if (!enabled) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(
              ApiResponse.error(
                  "invalidation events are disabled (memory.server.events.enabled=false)"));
    }
    var userId = require(request, "userId");
    var tenant = request.getOrDefault("namespace", DEFAULT_NAMESPACE);
    if (tenant == null || tenant.isBlank()) {
      tenant = DEFAULT_NAMESPACE;
    }
    var now = Instant.now();
    var occurredAt =
        request.get("occurredAt") == null || request.get("occurredAt").isBlank()
            ? now
            : Instant.parse(request.get("occurredAt"));
    var event =
        new InvalidationEvent(
            require(request, "source"),
            subjectKey(require(request, "subject")),
            predicateKey(require(request, "predicate")),
            InvalidationReason.valueOf(require(request, "reason").toUpperCase(Locale.ROOT)),
            occurredAt,
            now,
            WriteAuthority.parse(require(request, "authority")),
            request.getOrDefault("reference", ""));
    // The caller is the user, or the agent acting for them when the request names one (#83), so
    // an agent's read-only attachment (#23) and clearance hold on this path as on every other.
    var agentId = request.get("agentId");
    var caller =
        agentId == null || agentId.isBlank()
            ? Principal.user(userId, tenant)
            : Principal.agent(agentId, tenant, userId);
    var closed = memory.applyEvent(caller, MemoryScope.of(tenant, userId), event);
    return ResponseEntity.ok(
        ApiResponse.success(
            closed,
            closed.isEmpty() ? "no open claim matched" : "closed " + closed.size() + " claims"));
  }

  /**
   * The subject as claims are keyed (#193), by {@link
   * com.integrallis.memory.api.inference.ClaimSubject#key}: an event naming "Payments Service"
   * closes the claim stored under {@code payments-service}. Blank once keyed is a 400.
   */
  private static String subjectKey(String subject) {
    var key = com.integrallis.memory.api.inference.ClaimSubject.key(subject);
    if (key.isBlank()) {
      throw new IllegalArgumentException("subject is required");
    }
    return key;
  }

  /**
   * A literal predicate keyed as claims are (#193), through the server's {@link
   * com.integrallis.memory.api.inference.PredicateResolver}. A pattern (one containing {@code *})
   * is left as written and matched against the stored, keyed predicates, so it must be written in
   * keyed form: lowercase, hyphenated, as resolved (e.g. {@code deployed-*}, not {@code
   * Deployed*}).
   */
  private String predicateKey(String predicate) {
    if (predicate.contains("*")) {
      return predicate;
    }
    var key = predicates.resolve(predicate);
    if (key.isBlank()) {
      throw new IllegalArgumentException("predicate is required");
    }
    return key;
  }

  private static String require(Map<String, String> request, String key) {
    var value = request.get(key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(key + " is required");
    }
    return value;
  }

  @ExceptionHandler({IllegalArgumentException.class, java.time.format.DateTimeParseException.class})
  public ResponseEntity<ApiResponse<Void>> badRequest(RuntimeException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  /**
   * An event the caller may not apply (#26): a read-only attachment, a segment the caller does not
   * act for, or a matching claim the caller may not write. Nothing was closed.
   */
  @ExceptionHandler({
    com.integrallis.memory.security.SecuredMemoryStore.AccessDeniedException.class,
    com.integrallis.memory.security.SecuredMemoryStore.ReadOnlyAttachmentException.class
  })
  public ResponseEntity<ApiResponse<Void>> forbidden(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }
}
