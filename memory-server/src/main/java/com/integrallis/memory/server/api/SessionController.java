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

import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.TurnExtractor;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.api.dto.ApiResponse;
import com.integrallis.memory.server.api.dto.SessionMessageRequest;
import com.integrallis.memory.server.api.dto.SessionResponse;
import jakarta.validation.Valid;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Working-memory sessions over REST: append a turn, read the session, promote its turns into
 * long-term memory, compact its transcript.
 *
 * <p>Until now a session was reachable only in-process (the facade, the Spring AI capture advisor,
 * the LangChain4j store), so no harness could replay a long conversation through the same path an
 * application uses and ask what the system still knows at turn N (W1.5, #10). This surface is that
 * path. With {@code memory.server.sessions.auto-compact} on, an append that takes the transcript
 * over its budget promotes the unconsumed turns and then folds the consumed ones, exactly as the
 * capture advisor would; every promotion and compaction is counted on {@code /config}, so a
 * measurement reads "compaction fired" from the server and never infers it from a log.
 *
 * <p>Unauthenticated like the rest of this surface: the caller-supplied {@code userId} is the
 * subject, and the principal acts for it.
 */
@RestController
@RequestMapping("/api/v1/sessions")
public class SessionController {

  private static final String DEFAULT_NAMESPACE = "default";

  private final Memory memory;
  private final ObjectProvider<Summarizer> summarizers;
  private final SessionCounters counters;
  private final TurnExtractor turns = new TurnExtractor();
  private final int maxTokens;
  private final int keepRecent;
  private final boolean autoCompact;

  public SessionController(
      Memory memory,
      ObjectProvider<Summarizer> summarizers,
      SessionCounters counters,
      @Value("${memory.server.sessions.max-tokens:8000}") int maxTokens,
      @Value("${memory.server.sessions.keep-recent:4}") int keepRecent,
      @Value("${memory.server.sessions.auto-compact:false}") boolean autoCompact) {
    this.memory = memory;
    this.summarizers = summarizers;
    this.counters = counters;
    this.maxTokens = maxTokens;
    this.keepRecent = keepRecent;
    this.autoCompact = autoCompact;
  }

  /** Appends one turn; with auto-compaction on, promotes and folds when the budget is exceeded. */
  @PostMapping("/{sessionId}/messages")
  public ResponseEntity<ApiResponse<SessionResponse>> append(
      @PathVariable String sessionId, @Valid @RequestBody SessionMessageRequest request) {
    var scope = scopeOf(request.userId(), request.namespace(), sessionId);
    var role = roleOf(request.role());
    var at = occurredAt(request.occurredAt());
    memory.append(scope, MemoryMessage.of(role, request.content(), at));
    counters.messagesAppended.incrementAndGet();
    var session = memory.session(scope).orElseThrow();
    if (session.maxTokens() != maxTokens) {
      // The server's budget, applied to a session the library created with its own default.
      session = session.withMaxTokens(maxTokens);
      memory.sessions().save(session);
    }
    var promoted = 0;
    var folded = 0;
    if (autoCompact && session.isOverBudget()) {
      promoted = promote(scope, request.userId(), request.namespace());
      folded = compact(scope);
    }
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(
            ApiResponse.success(toResponse(sessionId, request.userId(), scope, folded, promoted)));
  }

  @GetMapping("/{sessionId}")
  public ResponseEntity<ApiResponse<SessionResponse>> get(
      @PathVariable String sessionId,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace) {
    var scope = scopeOf(userId, namespace, sessionId);
    if (memory.session(scope).isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("No session " + sessionId + " for " + userId));
    }
    return ResponseEntity.ok(ApiResponse.success(toResponse(sessionId, userId, scope, 0, 0)));
  }

  /** Extracts the unconsumed turns and promotes them into long-term memory through admission. */
  @PostMapping("/{sessionId}/promote")
  public ResponseEntity<ApiResponse<SessionResponse>> promote(
      @PathVariable String sessionId,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace) {
    var scope = scopeOf(userId, namespace, sessionId);
    if (memory.session(scope).isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("No session " + sessionId + " for " + userId));
    }
    var promoted = promote(scope, userId, namespace);
    return ResponseEntity.ok(
        ApiResponse.success(toResponse(sessionId, userId, scope, 0, promoted)));
  }

  /**
   * Folds the consumed turns beyond the recent window into the summary; 409 without a summarizer.
   */
  @PostMapping("/{sessionId}/compact")
  public ResponseEntity<ApiResponse<SessionResponse>> compact(
      @PathVariable String sessionId,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace) {
    var scope = scopeOf(userId, namespace, sessionId);
    if (memory.session(scope).isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("No session " + sessionId + " for " + userId));
    }
    if (summarizers.getIfAvailable() == null) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(
              ApiResponse.error(
                  "No summarizer is configured (memory.server.summarizer.enabled); compaction"
                      + " needs one"));
    }
    var folded = compact(scope);
    return ResponseEntity.ok(ApiResponse.success(toResponse(sessionId, userId, scope, folded, 0)));
  }

  @DeleteMapping("/{sessionId}")
  public ResponseEntity<ApiResponse<Void>> delete(
      @PathVariable String sessionId,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace) {
    memory.clearSession(scopeOf(userId, namespace, sessionId));
    return ResponseEntity.ok(ApiResponse.success(null, "Session cleared; long-term memories kept"));
  }

  private int promote(MemoryScope scope, String userId, String namespace) {
    memory.extract(scope, turns);
    var result = memory.promote(Principal.user(userId, namespaceOf(namespace)), scope);
    counters.promotions.incrementAndGet();
    counters.recordsPromoted.addAndGet(result.admitted());
    return result.admitted();
  }

  private int compact(MemoryScope scope) {
    var summarizer = summarizers.getIfAvailable();
    if (summarizer == null) {
      return 0;
    }
    var folded = memory.compactSession(scope, summarizer, keepRecent);
    if (folded > 0) {
      counters.compactions.incrementAndGet();
      counters.messagesFolded.addAndGet(folded);
    }
    return folded;
  }

  private SessionResponse toResponse(
      String sessionId, String userId, MemoryScope scope, int folded, int promoted) {
    WorkingMemory session = memory.session(scope).orElseThrow();
    List<SessionResponse.Turn> turns =
        session.messages().stream()
            .map(
                m ->
                    new SessionResponse.Turn(
                        m.role().name().toLowerCase(Locale.ROOT),
                        m.content(),
                        m.createdAt(),
                        m.isPersisted()))
            .toList();
    return new SessionResponse(
        sessionId,
        userId,
        session.summary().orElse(null),
        turns,
        session.staged().size(),
        session.maxTokens(),
        session.estimatedTokens(),
        session.isOverBudget(),
        session.lastAccessedAt(),
        folded,
        promoted);
  }

  private static MemoryScope scopeOf(String userId, String namespace, String sessionId) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    return MemoryScope.of(namespaceOf(namespace), userId).withSession(sessionId);
  }

  private static String namespaceOf(String namespace) {
    return namespace == null || namespace.isBlank() ? DEFAULT_NAMESPACE : namespace;
  }

  private static MemoryMessage.Role roleOf(String role) {
    try {
      return MemoryMessage.Role.valueOf(role.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("role must be user, assistant, system or tool: " + role);
    }
  }

  private static Instant occurredAt(String text) {
    if (text == null || text.isBlank()) {
      return Instant.now();
    }
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException("occurredAt must be ISO-8601: " + text);
    }
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }
}
