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
import com.integrallis.memory.core.FailedTurnPolicy;
import com.integrallis.memory.core.WorkingMemorySessions;
import java.time.Clock;
import java.time.Instant;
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
 * is settled through {@link WorkingMemorySessions#settleFailedTurn} under the session's lock,
 * removed or kept marked failed according to {@link FailedTurnPolicy#DEFAULT}, and the original
 * exception is rethrown unchanged. Text a stream produced before it failed is not stored: it is not
 * an answer, and Spring AI's own aggregation drops it too. Without this, the turn stayed as a
 * question nobody answered, extraction was offered it, and the next turn recalled it as context.
 *
 * <p>Which session a turn lands in is resolved from the request context. The default reads the same
 * {@value #CONVERSATION_ID} key Spring AI's own chat-memory advisors read, so an application that
 * already names its conversations keeps naming them once, and maps it onto this library's {@code
 * (tenant, subject, session)} scope — either literally, when the id has the shape {@code
 * tenant/subject/session}, or under a configured tenant and subject otherwise. Applications with
 * real principals should supply their own mapping rather than encode identity in a string.
 */
public final class ConversationCaptureAdvisor implements BaseAdvisor {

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
  private final FailedTurnPolicy failedTurns;

  /** A user turn this advisor recorded, and where, so a failed call can settle exactly it. */
  private record Recorded(MemoryScope scope, MemoryMessage message) {}

  private ConversationCaptureAdvisor(Builder builder) {
    this.sessions = Objects.requireNonNull(builder.sessions, "sessions");
    this.scopes = Objects.requireNonNull(builder.scopes, "scopes");
    this.clock = Objects.requireNonNull(builder.clock, "clock");
    this.order = builder.order;
    this.failedTurns = Objects.requireNonNull(builder.failedTurns, "failedTurns");
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * The default scope resolution: the context's conversation id, read as {@code
   * tenant/subject/session} when it has that shape, otherwise as the session of the given tenant
   * and subject.
   */
  public static Function<Map<String, Object>, MemoryScope> conversationScoped(
      String tenant, String subject) {
    Objects.requireNonNull(tenant, "tenant");
    Objects.requireNonNull(subject, "subject");
    return context -> {
      var id = context.get(CONVERSATION_ID);
      var conversationId = id == null ? DEFAULT_CONVERSATION_ID : id.toString();
      var parts = conversationId.split("/", 3);
      return parts.length == 3
          ? MemoryScope.of(parts[0], parts[1]).withSession(parts[2])
          : MemoryScope.of(tenant, subject).withSession(conversationId);
    };
  }

  @Override
  public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
    recordUser(request);
    return request;
  }

  @Override
  public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
    var text = assistantText(response);
    if (!text.isBlank()) {
      record(response.context(), MemoryMessage.Role.ASSISTANT, text);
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
    var recorded = recordUser(request);
    ChatClientResponse response;
    try {
      response = chain.nextCall(request);
    } catch (RuntimeException | Error failure) {
      recorded.ifPresent(this::settleFailed);
      throw failure;
    }
    return after(response, chain);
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
    var recorded = recordUser(request);
    Flux<ChatClientResponse> responses;
    try {
      responses = chain.nextStream(request);
    } catch (RuntimeException | Error failure) {
      recorded.ifPresent(this::settleFailed);
      throw failure;
    }
    return new ChatClientMessageAggregator()
        .aggregateChatClientResponse(responses, response -> after(response, chain))
        .doOnError(failure -> recorded.ifPresent(this::settleFailed))
        .doOnCancel(() -> recorded.ifPresent(this::settleFailed));
  }

  @Override
  public int getOrder() {
    return order;
  }

  // ------------------------------------------------------------------

  private Optional<Recorded> recordUser(ChatClientRequest request) {
    var text = latestUserText(request);
    if (text.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(record(request.context(), MemoryMessage.Role.USER, text));
  }

  /**
   * Through {@link WorkingMemorySessions#append}, the one write path for conversational turns, so a
   * curation pipeline listening at the working-memory boundary sees every captured turn.
   */
  private Recorded record(Map<String, Object> context, MemoryMessage.Role role, String text) {
    var scope = scopes.apply(context);
    Instant now = clock.instant();
    var message = MemoryMessage.of(role, text, now);
    sessions.append(scope, message, now);
    return new Recorded(scope, message);
  }

  /**
   * Settles a user turn whose model call failed. A failure here is logged and not thrown: the
   * caller is about to rethrow the model's exception, and that is the one the application must see.
   */
  private void settleFailed(Recorded recorded) {
    try {
      sessions.settleFailedTurn(recorded.scope(), recorded.message(), failedTurns, clock.instant());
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
    private int order = 0;
    private FailedTurnPolicy failedTurns = FailedTurnPolicy.DEFAULT;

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

    public Builder order(int order) {
      this.order = order;
      return this;
    }

    /**
     * Package-private on purpose: the policy is chosen once, in {@link FailedTurnPolicy#DEFAULT},
     * until the owner decides #296. This lets the tests pin both.
     */
    Builder failedTurns(FailedTurnPolicy failedTurns) {
      this.failedTurns = Objects.requireNonNull(failedTurns, "failedTurns");
      return this;
    }

    public ConversationCaptureAdvisor build() {
      return new ConversationCaptureAdvisor(this);
    }
  }
}
