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
import com.integrallis.memory.core.TurnClaimExtractor;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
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
 * <p>Every route acts as the principal the request names, as the memory routes do: the user {@code
 * userId}, or the agent {@code agentId} acting for that user, whose session is narrowed to the
 * agent (#83). Reads, appends, compaction, promotion and clearing all go through the facade's
 * principal-taking paths, so a read-only attachment, agent privacy and the isolation policy's
 * required components hold here as on every other write; a refusal is a 403.
 */
@RestController
@RequestMapping("/api/v1/sessions")
public class SessionController {

  private final Memory memory;
  private final ObjectProvider<Summarizer> summarizers;
  private final SessionCounters counters;

  /**
   * The document path's extractor (#72); {@code FactExtractor.none()} with extraction off, or when
   * the turn type's policy declines claims.
   */
  private final com.integrallis.memory.api.inference.FactExtractor facts;

  private final int maxTokens;
  private final int keepRecent;
  private final boolean autoCompact;

  public SessionController(
      Memory memory,
      ObjectProvider<Summarizer> summarizers,
      SessionCounters counters,
      com.integrallis.memory.api.inference.FactExtractor facts,
      com.integrallis.memory.core.types.TypeRegistry types,
      @Value("${memory.server.sessions.max-tokens:8000}") int maxTokens,
      @Value("${memory.server.sessions.keep-recent:4}") int keepRecent,
      @Value("${memory.server.sessions.auto-compact:false}") boolean autoCompact) {
    // Refused rather than half-run (#239): without a summarizer an over-budget append promotes and
    // never folds, while /config still reports sessionAutoCompact=true, the value arms gate on.
    if (autoCompact && summarizers.getIfAvailable() == null) {
      throw new IllegalStateException(
          "memory.server.sessions.auto-compact=true needs a summarizer to fold turns into;"
              + " set memory.server.summarizer.enabled=true or turn auto-compact off");
    }
    this.memory = memory;
    this.summarizers = summarizers;
    this.counters = counters;
    // A turn is the text atomised here, kept under TurnExtractor's type when it is not: that type's
    // extractClaims policy decides, by the document path's own rule (#72).
    this.facts =
        MemoryApiController.extractsClaims(types, com.integrallis.memory.core.TurnExtractor.TYPE_ID)
            ? facts
            : com.integrallis.memory.api.inference.FactExtractor.none();
    this.maxTokens = maxTokens;
    this.keepRecent = keepRecent;
    this.autoCompact = autoCompact;
  }

  /** Appends one turn; with auto-compaction on, promotes and folds when the budget is exceeded. */
  @PostMapping("/{sessionId}/messages")
  public ResponseEntity<ApiResponse<SessionResponse>> append(
      @PathVariable String sessionId, @Valid @RequestBody SessionMessageRequest request) {
    var caller = callerOf(request.userId(), request.namespace(), request.agentId(), sessionId);
    var role = roleOf(request.role());
    var at = occurredAt(request.occurredAt());
    memory.append(caller.who(), caller.scope(), MemoryMessage.of(role, request.content(), at));
    counters.messagesAppended.incrementAndGet();
    var session = memory.session(caller.who(), caller.scope()).orElseThrow();
    if (session.maxTokens() != maxTokens) {
      // The server's budget, applied to a session the library created with its own default, as
      // one step on the session (#305): a turn or a staged memory a concurrent request added
      // between the read and the write is kept, where a read-then-save would erase it. Read at
      // the session's own last activity, as the save this replaces checked expiry.
      session =
          memory
              .sessions()
              .update(
                  caller.scope(),
                  session.lastAccessedAt(),
                  stored -> stored.withMaxTokens(maxTokens))
              .orElse(session);
    }
    var promoted = 0;
    var folded = 0;
    if (autoCompact && session.isOverBudget()) {
      promoted = promote(caller);
      folded = compact(caller);
    }
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(
            ApiResponse.success(toResponse(sessionId, request.userId(), caller, folded, promoted)));
  }

  @GetMapping("/{sessionId}")
  public ResponseEntity<ApiResponse<SessionResponse>> get(
      @PathVariable String sessionId,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var caller = callerOf(userId, namespace, agentId, sessionId);
    if (memory.session(caller.who(), caller.scope()).isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("No session " + sessionId + " for " + userId));
    }
    // The segment's erasure epoch (#340), for a write the client derives from this transcript.
    return ResponseEntity.ok()
        .header(
            MemoryApiController.ERASURE_EPOCH_RESPONSE,
            String.valueOf(memory.engine().erasureEpoch(caller.scope().segment())))
        .body(ApiResponse.success(toResponse(sessionId, userId, caller, 0, 0)));
  }

  /** Extracts the unconsumed turns and promotes them into long-term memory through admission. */
  @PostMapping("/{sessionId}/promote")
  public ResponseEntity<ApiResponse<SessionResponse>> promote(
      @PathVariable String sessionId,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var caller = callerOf(userId, namespace, agentId, sessionId);
    if (memory.session(caller.who(), caller.scope()).isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("No session " + sessionId + " for " + userId));
    }
    var result = promoteResult(caller);
    if (!result.keptStaged().isEmpty()) {
      if (result.admitted()
              + result.contradictions()
              + result.nearDuplicates()
              + result.leftStanding()
          == 0) {
        // Nothing admitted: the quota refused all of it, and all of it is still staged.
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .body(ApiResponse.error("Nothing promoted: " + keptStaged(result)));
      }
      return ResponseEntity.ok(
          ApiResponse.success(
              toResponse(sessionId, userId, caller, 0, result.admitted()),
              "Promoted " + result.admitted() + "; " + keptStaged(result)));
    }
    return ResponseEntity.ok(
        ApiResponse.success(toResponse(sessionId, userId, caller, 0, result.admitted())));
  }

  /**
   * Folds the consumed turns beyond the recent window into the summary; 409 without a summarizer.
   */
  @PostMapping("/{sessionId}/compact")
  public ResponseEntity<ApiResponse<SessionResponse>> compact(
      @PathVariable String sessionId,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var caller = callerOf(userId, namespace, agentId, sessionId);
    if (memory.session(caller.who(), caller.scope()).isEmpty()) {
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
    var folded = compact(caller);
    return ResponseEntity.ok(ApiResponse.success(toResponse(sessionId, userId, caller, folded, 0)));
  }

  /**
   * Forgets one turn of the session (#278): it leaves the transcript, a memory staged from it is
   * dropped, and what was promoted from it is handed to the derived-source cascade under {@code
   * memory.server.derived.on-source-retired}. Answers what the cascade did, naming only memories
   * the caller may read, including the episodes reinstated when a compaction summary that folded
   * the turn is un-folded (#530); 404 when the session holds no such turn.
   */
  @DeleteMapping("/{sessionId}/messages/{turnId}")
  public ResponseEntity<ApiResponse<java.util.Map<String, Object>>> forgetTurn(
      @PathVariable String sessionId,
      @PathVariable String turnId,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var caller = callerOf(userId, namespace, agentId, sessionId);
    var result = memory.forgetTurn(caller.who(), caller.scope(), turnId);
    if (!result.found()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("No turn " + turnId + " in session " + sessionId));
    }
    var body = new java.util.LinkedHashMap<String, Object>();
    body.put("sessionId", sessionId);
    body.put("turnId", turnId);
    body.put("policy", result.policy());
    body.put("stagedDropped", result.stagedDropped());
    body.put("retired", result.retired());
    body.put("flagged", result.flagged());
    body.put("untouched", result.untouched());
    body.put("downstreamRetired", result.downstreamRetired());
    body.put("downstreamFlagged", result.downstreamFlagged());
    body.put("reinstated", result.reinstated());
    return ResponseEntity.ok(ApiResponse.success(body));
  }

  @DeleteMapping("/{sessionId}")
  public ResponseEntity<ApiResponse<Void>> delete(
      @PathVariable String sessionId,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var caller = callerOf(userId, namespace, agentId, sessionId);
    memory.clearSession(caller.who(), caller.scope());
    return ResponseEntity.ok(ApiResponse.success(null, "Session cleared; long-term memories kept"));
  }

  private int promote(Caller caller) {
    return promoteResult(caller).admitted();
  }

  private com.integrallis.memory.api.model.PromotionResult promoteResult(Caller caller) {
    // Extraction marks turns consumed, so it is a write and is checked as one: a caller refused
    // the promotion must not have changed the session on the way to the refusal.
    // One claim path (#72): each turn goes to the document path's FactExtractor with the
    // relations this caller may read, as a stored document's text does, and its claims are staged
    // under the same claim keys; a turn with no claim, or every turn with extraction off, is kept
    // as it was said. The known relations are read only when an extractor will be offered them.
    var known =
        facts == com.integrallis.memory.api.inference.FactExtractor.none()
            ? List.<String>of()
            : memory.knownPredicates(
                caller.who(), caller.scope(), MemoryApiController.KNOWN_PREDICATES);
    memory.extract(caller.who(), caller.scope(), new TurnClaimExtractor(facts, known));
    var result = memory.promote(caller.who(), caller.scope());
    counters.promotions.incrementAndGet();
    counters.recordsPromoted.addAndGet(result.admitted());
    return result;
  }

  /**
   * What a promotion kept staged because the writer's admission quota refused it (#56, #456
   * review), for the response: retryable, so they wait for a later promotion.
   */
  private static String keptStaged(com.integrallis.memory.api.model.PromotionResult result) {
    return result.keptStaged().size()
        + " kept staged (quota exceeded; retry later): "
        + String.join(", ", result.keptStaged());
  }

  private int compact(Caller caller) {
    var summarizer = summarizers.getIfAvailable();
    if (summarizer == null) {
      return 0;
    }
    var folded = memory.compactSession(caller.who(), caller.scope(), summarizer, keepRecent);
    if (folded > 0) {
      counters.compactions.incrementAndGet();
      counters.messagesFolded.addAndGet(folded);
    }
    return folded;
  }

  private SessionResponse toResponse(
      String sessionId, String userId, Caller caller, int folded, int promoted) {
    WorkingMemory session = memory.session(caller.who(), caller.scope()).orElseThrow();
    List<SessionResponse.Turn> turns =
        session.messages().stream()
            .map(
                m ->
                    new SessionResponse.Turn(
                        m.turnId(),
                        m.role().name().toLowerCase(Locale.ROOT),
                        m.content(),
                        m.createdAt(),
                        m.isPersisted(),
                        m.isFailed(),
                        session.isHidden(m)))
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

  /** Who a request acts as, and the session it names: narrowed to the agent when it names one. */
  private record Caller(Principal who, MemoryScope scope) {}

  private static Caller callerOf(
      String userId, String namespace, String agentId, String sessionId) {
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
      return new Caller(who, segment.withSession(sessionId));
    }
    return new Caller(who, segment.withAgent(agent).withSession(sessionId));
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

  /** A caller the session refuses: another agent's, or a scope attached read-only (#23, #83). */
  @ExceptionHandler({
    SecuredMemoryStore.AccessDeniedException.class,
    SecuredMemoryStore.ReadOnlyAttachmentException.class
  })
  public ResponseEntity<ApiResponse<Void>> refused(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }
}
