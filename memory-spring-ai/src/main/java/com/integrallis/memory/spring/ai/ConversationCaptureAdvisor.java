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
package com.integrallis.memory.spring.ai;

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.WorkingMemorySessions;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.ai.chat.client.ChatClientMessageAggregator;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.AdvisorChain;
import org.springframework.ai.chat.client.advisor.api.BaseAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

/**
 * Feeds each exchange into this library's working memory, so that admission can later decide what
 * in it is worth keeping.
 *
 * <p>This advisor observes a conversation; it does not own it. Conversation history — what the
 * model sees of earlier turns — stays with whatever Spring AI mechanism the application already
 * uses: a chat-memory advisor today, Spring AI Session's event-sourced history tomorrow. Both are
 * the short-term layer. This library is the long-term layer: the turns captured here are the
 * working-memory tier that {@code WorkingMemorySessions} extracts, deduplicates, checks for
 * contradiction and promotes, which a message list cannot do and which a history store should not
 * be asked to do. Two layers, neither replacing the other; this advisor is the seam between them.
 *
 * <p>The user's turn is recorded before the model is called and the assistant's turn after it. Only
 * text is kept: a tool-call loop's intermediate messages belong to the history layer, and working
 * memory stores what was said.
 *
 * <p><b>A failed model call (#296).</b> Spring AI's {@code BaseAdvisor} runs {@code after} only
 * when the call returns, and its streaming aggregation hands over a response only when the stream
 * completes; a failure skips both. So this advisor wraps the call itself: when the model call
 * throws, or the stream errors or is cancelled before it completes, the user turn recorded for it
 * is marked failed through {@link WorkingMemorySessions#markTurnFailed} under the session's lock,
 * and the original exception is rethrown unchanged. A failed turn stays in the transcript, marked,
 * and is left out of extraction and of everything that hands earlier turns to a model; anything an
 * extraction pass staged from it while the call ran is discarded. Text a stream produced before it
 * failed is not stored: it is not an answer, and Spring AI's own aggregation drops it too.
 *
 * <p>Which session a turn lands in is resolved from the request context. The default reads the same
 * {@value #CONVERSATION_ID} key Spring AI's own chat-memory advisors read, so an application that
 * already names its conversations keeps naming them once, and maps it onto this library's {@code
 * (tenant, subject, session)} scope as a session of a configured tenant and subject. An id shaped
 * {@code tenant/subject/session} is accepted only when it names that tenant and subject; one naming
 * another is refused (#577, see {@link #conversationScoped(String, String)}). Applications with
 * real principals should supply their own mapping rather than encode identity in a string.
 */
public final class ConversationCaptureAdvisor implements BaseAdvisor {

  /** Wraps recall, session history and the entire default Spring AI tool loop. */
  public static final int DEFAULT_ORDER = Ordered.HIGHEST_PRECEDENCE + 100;

  /**
   * The request-context key naming the conversation, identical in value to the key Spring AI's
   * chat-memory advisors use, so one id serves both layers. Not a reference to that type on
   * purpose: the string is the contract, and it outlives any one abstraction.
   */
  public static final String CONVERSATION_ID = "chat_memory_conversation_id";

  /** The conversation id assumed when the context names none; the same default Spring AI uses. */
  public static final String DEFAULT_CONVERSATION_ID = "default";

  private static final System.Logger LOG =
      System.getLogger(ConversationCaptureAdvisor.class.getName());

  private final WorkingMemorySessions sessions;
  private final Function<Map<String, Object>, MemoryScope> scopes;
  private final Clock clock;
  private final int order;

  /** The trust recorded against each turn this advisor appends (#658). */
  private final com.integrallis.memory.api.provenance.Trust writerTrust;

  /** Who a request's user turn is attributed to (#460); null: see {@link #subjectSpeaks}. */
  private final Function<ChatClientRequest, com.integrallis.memory.api.security.Principal> speaker;

  /** Each conversation is its scope subject's alone: a user turn is the subject's (#460). */
  private final boolean subjectSpeaks;

  /** A user turn this advisor recorded, and where, so a failed call can settle exactly it. */
  private record Recorded(MemoryScope scope, MemoryMessage message, String turnId) {}

  /**
   * The request-context entry {@link #before} leaves the recorded user turn's id under, so {@link
   * #after} links the answer to exactly that question (#460) when concurrent requests interleave.
   */
  static final String ASKED_TURN = ConversationCaptureAdvisor.class.getName() + ".askedTurn";

  /**
   * Another path that may capture a call's turns itself, so that one turn is never captured twice
   * (#446): Spring AI Session's event log, when memory-spring-ai-session captures from it. The
   * hand-off is decided per call, never by a global switch (#446 review).
   *
   * <p>Before the call, {@link #mayCapture} is asked with the class names of the advisors still to
   * run. When it answers {@code false} the call is captured here as always. When it answers {@code
   * true}, nothing is recorded before the call; once the call has returned, or failed, {@link
   * #captured} says whether the other path captured it. If it did, this advisor records nothing
   * (and on a failure marks the user turn the other path wrote failed, #296); if it did not, this
   * advisor records the user turn, dated when the call began, and the answer, or the user turn
   * marked failed.
   */
  public interface CapturedElsewhere {

    /** Whether another path may capture this call, given what is still to run in its chain. */
    boolean mayCapture(Map<String, Object> context, List<String> advisorsAhead);

    /**
     * The user turn the other path captured for this call, at or after {@code since}, and where;
     * empty when it captured nothing. Given the response's context when the call returned (it holds
     * what the chain added on the way down), the request's when it failed.
     */
    Optional<Captured> captured(Map<String, Object> context, Instant since);

    /** A user turn another path wrote into working memory, and the session it is in. */
    record Captured(MemoryScope scope, MemoryMessage userTurn) {
      public Captured {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(userTurn, "userTurn");
      }
    }
  }

  private final CapturedElsewhere capturedElsewhere;

  private ConversationCaptureAdvisor(Builder builder) {
    this.sessions = Objects.requireNonNull(builder.sessions, "sessions");
    this.scopes = Objects.requireNonNull(builder.scopes, "scopes");
    this.clock = Objects.requireNonNull(builder.clock, "clock");
    this.order = builder.order;
    this.capturedElsewhere = builder.capturedElsewhere;
    this.writerTrust = builder.writerTrust;
    if (builder.speaker != null && builder.subjectSpeaks) {
      throw new IllegalStateException(
          "set either a speaker hook or speakerIsScopeSubject(), not both");
    }
    this.speaker = builder.speaker;
    this.subjectSpeaks = builder.subjectSpeaks;
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * The default scope resolution: sessions of one tenant and subject, which nothing it resolves can
   * leave (#577). The context's conversation id is a session of {@code tenant}/{@code subject}; an
   * id shaped {@code tenant/subject/session} is accepted only when it names this tenant and
   * subject, and is then the same session as its plain {@code session} part. An id of that shape
   * naming any other tenant or subject is refused with an {@link IllegalArgumentException} before
   * the model is called, so a conversation id taken from a request cannot write into another
   * tenant's or subject's conversation. An application that serves many tenants through one
   * advisor, from ids it builds itself, uses {@link #trustedConversationIds} instead.
   */
  public static Function<Map<String, Object>, MemoryScope> conversationScoped(
      String tenant, String subject) {
    var bound = MemoryScope.of(tenant, subject);
    return context -> {
      var conversationId = conversationIdOf(context);
      var parts = conversationId.split("/", 3);
      if (parts.length != 3) {
        return bound.withSession(conversationId);
      }
      if (!parts[0].equals(bound.tenantId()) || !parts[1].equals(bound.scopeId())) {
        throw new IllegalArgumentException(
            "Conversation id '"
                + conversationId
                + "' names a conversation outside this advisor's tenant and subject ("
                + bound.tenantId()
                + "/"
                + bound.scopeId()
                + "). Use the session alone, or ConversationCaptureAdvisor.trustedConversationIds"
                + " when the application, not a request, builds every conversation id (#577).");
      }
      return bound.withSession(parts[2]);
    };
  }

  /**
   * <b>Trusted ids only.</b> An explicit multi-tenant resolution: a conversation id shaped {@code
   * tenant/subject/session} is that scope, <em>whatever tenant and subject it names</em>, and any
   * other id is a session of {@code defaultTenant}/{@code defaultSubject}. This is the resolution
   * {@link #conversationScoped(String, String)} had before #577. Every conversation id it is given
   * must come from the application itself, never from an end user or a request: whoever controls
   * the id writes turns into any tenant's conversation. Opt-in only; the auto-configuration and the
   * builder's {@code conversationScoped} never use it.
   */
  public static Function<Map<String, Object>, MemoryScope> trustedConversationIds(
      String defaultTenant, String defaultSubject) {
    var fallback = MemoryScope.of(defaultTenant, defaultSubject);
    return context -> {
      var conversationId = conversationIdOf(context);
      var parts = conversationId.split("/", 3);
      return parts.length == 3
          ? MemoryScope.of(parts[0], parts[1]).withSession(parts[2])
          : fallback.withSession(conversationId);
    };
  }

  private static String conversationIdOf(Map<String, Object> context) {
    var id = context.get(CONVERSATION_ID);
    return id == null ? DEFAULT_CONVERSATION_ID : id.toString();
  }

  @Override
  public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
    return recordUser(request)
        .map(recorded -> request.mutate().context(ASKED_TURN, recorded.turnId()).build())
        .orElse(request);
  }

  @Override
  public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
    var asked = response.context().get(ASKED_TURN);
    return answered(response, asked instanceof String id ? id : null);
  }

  /** Records the answer, linked to the question {@code asked} names (#460) when there is one. */
  private ChatClientResponse answered(ChatClientResponse response, String asked) {
    var text = assistantText(response);
    if (!text.isBlank()) {
      var scope = scopes.apply(response.context());
      var message = MemoryMessage.of(MemoryMessage.Role.ASSISTANT, text, clock.instant());
      try {
        sessions.append(scope, message, clock.instant(), writerTrust, Map.of(), asked);
      } catch (IllegalArgumentException gone) {
        // The question is no longer in the session (it expired, or was cleared): record the
        // answer unlinked; author erasure then decides from the transcript, or refuses.
        sessions.append(scope, message, clock.instant(), writerTrust, Map.of());
      }
    }
    return response;
  }

  /**
   * {@link BaseAdvisor#adviseCall}, with the user turn settled when the model call throws (#296):
   * the inherited method has no handler, so a failure skipped {@code after} and left the turn
   * unanswered. The exception is rethrown unchanged.
   */
  @Override
  public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
    if (capturedElsewhere != null
        && capturedElsewhere.mayCapture(request.context(), names(chain.getCallAdvisors()))) {
      return adviseCallDeferred(request, chain);
    }
    var recorded = recordUser(request);
    ChatClientResponse response;
    try {
      response = chain.nextCall(request);
    } catch (RuntimeException | Error failure) {
      recorded.ifPresent(this::settleFailed);
      throw failure;
    }
    return answered(response, recorded.map(Recorded::turnId).orElse(null));
  }

  /**
   * A streamed answer is one assistant turn, not one per chunk: the chunks are aggregated and the
   * complete message recorded once, as Spring AI's own chat-memory advisors do. The aggregation
   * records only a stream that completes; one that errors or is cancelled first settles the user
   * turn instead (#296), stores none of the partial text, and passes the error on unchanged.
   */
  @Override
  public Flux<ChatClientResponse> adviseStream(
      ChatClientRequest request, StreamAdvisorChain chain) {
    if (capturedElsewhere != null
        && capturedElsewhere.mayCapture(request.context(), names(chain.getStreamAdvisors()))) {
      return adviseStreamDeferred(request, chain);
    }
    var recorded = recordUser(request);
    Flux<ChatClientResponse> responses;
    try {
      responses = chain.nextStream(request);
    } catch (RuntimeException | Error failure) {
      recorded.ifPresent(this::settleFailed);
      throw failure;
    }
    return new ChatClientMessageAggregator()
        .aggregateChatClientResponse(
            responses, response -> answered(response, recorded.map(Recorded::turnId).orElse(null)))
        .doOnError(failure -> recorded.ifPresent(this::settleFailed))
        .doOnCancel(() -> recorded.ifPresent(this::settleFailed));
  }

  @Override
  public int getOrder() {
    return order;
  }

  // ------------------------------------------------------------------

  /**
   * A call another path may capture (#446 review): run it first, then record here only what that
   * path did not. The user turn is dated when the call began.
   */
  private ChatClientResponse adviseCallDeferred(ChatClientRequest request, CallAdvisorChain chain) {
    var began = clock.instant();
    ChatClientResponse response;
    try {
      response = chain.nextCall(request);
    } catch (RuntimeException | Error failure) {
      settleDeferredFailure(request, began);
      throw failure;
    }
    settleDeferred(request, began, response);
    return response;
  }

  private Flux<ChatClientResponse> adviseStreamDeferred(
      ChatClientRequest request, StreamAdvisorChain chain) {
    var began = clock.instant();
    Flux<ChatClientResponse> responses;
    try {
      responses = chain.nextStream(request);
    } catch (RuntimeException | Error failure) {
      settleDeferredFailure(request, began);
      throw failure;
    }
    return new ChatClientMessageAggregator()
        .aggregateChatClientResponse(
            responses, response -> settleDeferred(request, began, response))
        .doOnError(failure -> settleDeferredFailure(request, began))
        .doOnCancel(() -> settleDeferredFailure(request, began));
  }

  /** After a deferred call returned: records both turns unless the other path captured it. */
  private void settleDeferred(
      ChatClientRequest request, Instant began, ChatClientResponse response) {
    // The response's context: what the chain added to the call's context on its way down (the id
    // the session log stored the call's message under) is there, so the claim is the call's own.
    if (capturedElsewhere.captured(response.context(), began).isPresent()) {
      return;
    }
    var text = latestUserText(request);
    String asked = null;
    if (!text.isBlank()) {
      asked = recordUser(request, text, began).turnId();
    }
    answered(response, asked);
  }

  /**
   * After a deferred call failed: the user turn the other path wrote is marked failed; if it wrote
   * none, this advisor records the user turn and marks it failed (#296).
   */
  private void settleDeferredFailure(ChatClientRequest request, Instant began) {
    try {
      var captured = capturedElsewhere.captured(request.context(), began);
      if (captured.isPresent()) {
        settleFailed(
            new Recorded(
                captured.get().scope(),
                captured.get().userTurn(),
                captured.get().userTurn().turnId()));
        return;
      }
      var text = latestUserText(request);
      if (!text.isBlank()) {
        settleFailed(recordUser(request, text, began));
      }
    } catch (RuntimeException failure) {
      LOG.log(
          System.Logger.Level.WARNING,
          "The user turn of a failed model call could not be settled",
          failure);
    }
  }

  private static List<String> names(List<?> advisors) {
    return advisors.stream().map(advisor -> advisor.getClass().getName()).toList();
  }

  private Optional<Recorded> recordUser(ChatClientRequest request) {
    var text = latestUserText(request);
    if (text.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(recordUser(request, text, clock.instant()));
  }

  /**
   * Records the request's user turn, stamped as its speaker's (#460) so author-scoped erasure can
   * select it. The speaker is what the configured {@link Builder#speaker} answers for the request,
   * or the scope's subject when {@link Builder#speakerIsScopeSubject()} declared conversations are
   * one person's; never what the request says of itself. With neither, the turn is not stamped and
   * author erasure refuses its partition rather than attribute a shared scope's words to it. A host
   * application, not a credential, established the principal, so the stamp says it was asserted.
   */
  private Recorded recordUser(ChatClientRequest request, String text, Instant at) {
    var scope = scopes.apply(request.context());
    var message = MemoryMessage.of(MemoryMessage.Role.USER, text, at);
    if (speaker == null && !subjectSpeaks) {
      var stored = sessions.append(scope, message, clock.instant(), writerTrust, Map.of());
      return new Recorded(scope, message, stored.messages().getLast().turnId());
    }
    var principal =
        speaker == null
            ? com.integrallis.memory.api.security.Principal.user(scope.scopeId(), scope.tenantId())
            : Objects.requireNonNull(
                speaker.apply(request), "the speaker hook answered no principal");
    if (!principal.tenantId().equals(scope.tenantId())) {
      throw new IllegalArgumentException(
          "the speaker hook named a principal of tenant '"
              + principal.tenantId()
              + "' for a conversation of tenant '"
              + scope.tenantId()
              + "'");
    }
    var stored =
        sessions.append(
            scope,
            message,
            clock.instant(),
            writerTrust,
            com.integrallis.memory.api.provenance.Authorship.of(principal));
    // Every turn goes through WorkingMemorySessions#append, the one write path for conversational
    // turns, so a curation pipeline listening at the working-memory boundary sees every one.
    return new Recorded(scope, message, stored.messages().getLast().turnId());
  }

  /**
   * Settles a user turn whose model call failed. A failure here is logged and not thrown: the
   * caller is about to rethrow the model's exception, and that is the one the application must see.
   */
  private void settleFailed(Recorded recorded) {
    try {
      sessions.markTurnFailed(recorded.scope(), recorded.message(), clock.instant());
    } catch (RuntimeException failure) {
      LOG.log(
          System.Logger.Level.WARNING,
          "The user turn of a failed model call could not be settled",
          failure);
    }
  }

  private static String latestUserText(ChatClientRequest request) {
    var instructions = request.prompt().getInstructions();
    for (var i = instructions.size() - 1; i >= 0; i--) {
      var message = instructions.get(i);
      if (message.getMessageType() == MessageType.USER) {
        var text = message.getText();
        return text == null ? "" : text;
      }
    }
    return "";
  }

  private static String assistantText(ChatClientResponse response) {
    var chatResponse = response.chatResponse();
    if (chatResponse == null || chatResponse.getResult() == null) {
      return "";
    }
    var output = chatResponse.getResult().getOutput();
    if (output == null || output.getText() == null) {
      return "";
    }
    return output.getText();
  }

  /** Assembly; the sessions and a scope resolution are required. */
  public static final class Builder {
    private WorkingMemorySessions sessions;
    private Function<Map<String, Object>, MemoryScope> scopes;
    private Clock clock = Clock.systemUTC();
    private int order = DEFAULT_ORDER;
    private CapturedElsewhere capturedElsewhere;
    private com.integrallis.memory.api.provenance.Trust writerTrust =
        com.integrallis.memory.api.provenance.Trust.REPORTED;
    private Function<ChatClientRequest, com.integrallis.memory.api.security.Principal> speaker;
    private boolean subjectSpeaks;

    /**
     * Declares that every conversation this advisor captures is its scope subject's alone (#460):
     * each user turn is stamped as the subject's, so author-scoped erasure of that person selects
     * it. Only for a scope that is one person's; a shared scope (a channel) stamped this way would
     * attribute every speaker's words to the channel, so use {@link #speaker} there. Without
     * either, user turns are not stamped and author erasure refuses their partition.
     */
    public Builder speakerIsScopeSubject() {
      this.subjectSpeaks = true;
      return this;
    }

    /**
     * Who each request's user turn is attributed to (#460): given the request, the principal whose
     * words its user message is, in the conversation's tenant. Author-scoped erasure selects turns
     * by this stamp. Set it when a conversation is shared (a channel), so each turn names its real
     * speaker, for example from a request-context entry the application put there. Only this hook
     * decides the stamp: a message cannot set it. Without it, or {@link #speakerIsScopeSubject()},
     * user turns are not stamped and author erasure refuses their partition.
     */
    public Builder speaker(
        Function<ChatClientRequest, com.integrallis.memory.api.security.Principal> speaker) {
      this.speaker = Objects.requireNonNull(speaker, "speaker");
      return this;
    }

    public Builder sessions(WorkingMemorySessions sessions) {
      this.sessions = sessions;
      return this;
    }

    /** How a request's context names the session a turn belongs to. */
    public Builder scopes(Function<Map<String, Object>, MemoryScope> scopes) {
      this.scopes = scopes;
      return this;
    }

    /** The default resolution, see {@link #conversationScoped(String, String)}. */
    public Builder conversationScoped(String tenant, String subject) {
      this.scopes = ConversationCaptureAdvisor.conversationScoped(tenant, subject);
      return this;
    }

    /** One fixed session, for single-conversation applications and tests. */
    public Builder session(MemoryScope scope) {
      Objects.requireNonNull(scope, "scope");
      this.scopes = context -> scope;
      return this;
    }

    public Builder clock(Clock clock) {
      this.clock = Objects.requireNonNull(clock, "clock");
      return this;
    }

    /**
     * Overrides {@link #DEFAULT_ORDER} for a custom chain. Keep capture outside recall and both
     * outside any advisor that repeats the downstream chain, such as a tool loop or retry.
     */
    public Builder order(int order) {
      this.order = order;
      return this;
    }

    /**
     * Another path that may capture some calls itself (#446); see {@link CapturedElsewhere}. By
     * default none: every call is captured here.
     */
    public Builder capturedElsewhere(CapturedElsewhere capturedElsewhere) {
      this.capturedElsewhere = Objects.requireNonNull(capturedElsewhere, "capturedElsewhere");
      return this;
    }

    /**
     * The trust the source writing these conversations earns (#658), recorded against each turn
     * this advisor appends ({@code WorkingMemorySessions.TURN_TRUST_PREFIX}), as the facade's
     * {@code Memory.append(Principal, ...)} records its writer's: what extraction stages from a
     * turn below {@code REPORTED} stays held at that level, whoever promotes it. {@code REPORTED}
     * by default, which records nothing.
     */
    public Builder writerTrust(com.integrallis.memory.api.provenance.Trust writerTrust) {
      this.writerTrust = Objects.requireNonNull(writerTrust, "writerTrust");
      return this;
    }

    public ConversationCaptureAdvisor build() {
      return new ConversationCaptureAdvisor(this);
    }
  }
}
