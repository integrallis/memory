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
package com.integrallis.memory.spring.ai.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.TurnExtractor;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.MemoryRecallAdvisor;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.session.advisor.SessionMemoryAdvisor;
import org.springframework.ai.session.compaction.CompactionRequest;
import org.springframework.ai.session.compaction.CompactionStrategy;
import org.springframework.ai.session.compaction.TurnCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;

/**
 * #445: a compaction forwards what it drops into working memory, so compaction is input to
 * consolidation rather than a loss. Driven through Spring AI's real {@code SessionService} and
 * {@code SessionAdvisors} loop on memory's own session repository.
 */
class ForwardingCompactionStrategyTest {

  private static final String TENANT = "acme";
  private static final Principal JORDAN = Principal.user("jordan", TENANT);
  private static final MemoryScope SEGMENT = MemoryScope.of(TENANT, "jordan");

  private Memory memory;
  private MemorySessionRepository repository;
  private SessionService service;

  @BeforeEach
  void setUp() {
    memory = Memory.builder().embedder(SessionFixtures.wordEmbedder()).build();
    repository =
        MemorySessionRepository.builder()
            .documents(new InMemoryDocumentStore())
            .tenant(TENANT)
            .build();
    service = DefaultSessionService.builder().sessionRepository(repository).build();
  }

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private ForwardingCompactionStrategy forwarding(CompactionStrategy delegate) {
    return ForwardingCompactionStrategy.builder()
        .delegate(delegate)
        .sessions(memory.sessions())
        .scopes(SessionScopes.principalOr(repository, "anonymous"))
        .build();
  }

  /** Runs the conversation: the first turn states the fact, later turns push it out of view. */
  private SessionFixtures.RecordingModel converse(CompactionStrategy strategy) {
    var model = new SessionFixtures.RecordingModel("Noted.");
    var recall =
        MemoryRecallAdvisor.builder()
            .store(memory.secured())
            .actingAs(JORDAN, SEGMENT)
            .embedder(SessionFixtures.wordEmbedder()::embed)
            .build();
    var client =
        ChatClient.builder(model)
            .defaultSystem("You are a helpful assistant.")
            .defaultAdvisors(
                SessionAdvisors.builder(service)
                    // More than two turns in view: keep the newest one, drop the rest.
                    .compaction(new TurnCountTrigger(2), strategy)
                    .build())
            .defaultAdvisors(recall)
            .build();
    for (var said :
        List.of(
            "My locker code is 4512.",
            "Let's plan the weekend.",
            "Saturday looks rainy.",
            "Sunday then.")) {
      client.prompt().user(said).advisors(session()).call().content();
    }
    return model;
  }

  private static java.util.function.Consumer<ChatClient.AdvisorSpec> session() {
    return advisors ->
        advisors
            .param(SessionMemoryAdvisor.SESSION_ID_CONTEXT_KEY, "chat-1")
            .param(
                SessionMemoryAdvisor.SESSION_METADATA_CONTEXT_KEY,
                Map.of(SessionAttributes.PRINCIPAL_NAME, "jordan"));
  }

  /** The consolidation step an application runs over working memory: extract, then promote. */
  private void consolidate() {
    var scope = SEGMENT.withSession("chat-1");
    if (memory.session(scope).isPresent()) {
      memory.extract(scope, new TurnExtractor());
      memory.promote(JORDAN, scope);
    }
  }

  private static WindowCompactionStrategy window() {
    return WindowCompactionStrategy.builder().lastTurns(1).build();
  }

  @Test
  void aFactOnlyInADroppedTurnIsRecalledAfterCompaction() {
    converse(forwarding(window()));

    // Spring AI dropped the first turn from the conversation the model is sent.
    assertThat(service.getActiveMessages("chat-1"))
        .extracting(Message::getText)
        .noneMatch(text -> text != null && text.contains("4512"));

    consolidate();
    var model = new SessionFixtures.RecordingModel("It is 4512.");
    var client =
        ChatClient.builder(model)
            .defaultAdvisors(SessionAdvisors.builder(service).build())
            .defaultAdvisors(
                MemoryRecallAdvisor.builder()
                    .store(memory.secured())
                    .actingAs(JORDAN, SEGMENT)
                    .embedder(SessionFixtures.wordEmbedder()::embed)
                    .build())
            .build();
    client.prompt().user("What is my locker code?").advisors(session()).call().content();

    assertThat(model.lastSystemText()).contains("My locker code is 4512.");
  }

  @Test
  void withoutForwardingTheDroppedFactIsLostToRecall() {
    // The control: the same conversation and consolidation with Spring AI's strategy unwrapped.
    converse(window());
    consolidate();
    var model = new SessionFixtures.RecordingModel("I do not know.");
    var client =
        ChatClient.builder(model)
            .defaultAdvisors(SessionAdvisors.builder(service).build())
            .defaultAdvisors(
                MemoryRecallAdvisor.builder()
                    .store(memory.secured())
                    .actingAs(JORDAN, SEGMENT)
                    .embedder(SessionFixtures.wordEmbedder()::embed)
                    .build())
            .build();
    client.prompt().user("What is my locker code?").advisors(session()).call().content();

    assertThat(model.lastSystemText()).doesNotContain("4512");
  }

  @Test
  void toolCallsAndResultsAreForwardedUnderTheSessionWithTheirEventIdsAsTurnIds() {
    service.create(
        CreateSessionRequest.builder()
            .id("chat-2")
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
    var events =
        List.of(
            event("chat-2", "u1", new UserMessage("What's the weather in Paris?")),
            event(
                "chat-2",
                "a1",
                AssistantMessage.builder()
                    .toolCalls(
                        List.of(
                            new AssistantMessage.ToolCall(
                                "call-1", "function", "get_weather", "{\"city\":\"Paris\"}")))
                    .build()),
            event(
                "chat-2",
                "t1",
                ToolResponseMessage.builder()
                    .responses(
                        List.of(
                            new ToolResponseMessage.ToolResponse("call-1", "get_weather", "22C")))
                    .build()),
            event("chat-2", "a2", new AssistantMessage("It is 22C in Paris.")),
            event("chat-2", "u2", new UserMessage("Thanks.")),
            event("chat-2", "a3", new AssistantMessage("You're welcome.")));
    events.forEach(service::appendEvent);

    service.compact("chat-2", request -> true, forwarding(window()));

    var transcript = memory.sessions().get(SEGMENT.withSession("chat-2"), Instant.now());
    assertThat(transcript).isPresent();
    assertThat(transcript.get().messages())
        .extracting(MemoryMessage::id, MemoryMessage::role, MemoryMessage::content)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                "u1", MemoryMessage.Role.USER, "What's the weather in Paris?"),
            org.assertj.core.groups.Tuple.tuple(
                "a1", MemoryMessage.Role.ASSISTANT, "tool call get_weather {\"city\":\"Paris\"}"),
            org.assertj.core.groups.Tuple.tuple(
                "t1", MemoryMessage.Role.TOOL, "tool result get_weather: 22C"),
            org.assertj.core.groups.Tuple.tuple(
                "a2", MemoryMessage.Role.ASSISTANT, "It is 22C in Paris."));

    // Promoted, a forwarded turn names the Spring AI event it came from.
    memory.extract(SEGMENT.withSession("chat-2"), new TurnExtractor());
    memory.promote(JORDAN, SEGMENT.withSession("chat-2"));
    var promoted =
        memory.recall(JORDAN, SEGMENT, "weather Paris 22C", 10).stream()
            .filter(r -> r.content().contains("22C in Paris"))
            .findFirst()
            .orElseThrow();
    assertThat(promoted.metadata()).containsEntry(WorkingMemorySessions.SOURCE_TURNS, "a2");
  }

  @Test
  void anEventIsForwardedAtMostOnceAcrossRepeatedCompactions() {
    service.create(
        CreateSessionRequest.builder()
            .id("chat-3")
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
    for (var i = 0; i < 4; i++) {
      service.appendEvent(event("chat-3", "u" + i, new UserMessage("question " + i)));
      service.appendEvent(event("chat-3", "a" + i, new AssistantMessage("answer " + i)));
    }
    var strategy = forwarding(window());
    var view = repository.findEvents("chat-3", org.springframework.ai.session.EventFilter.active());
    var request = CompactionRequest.of(repository.findById("chat-3"), view);

    // A compaction whose write a concurrent writer overtook is decided again over the same view:
    // the strategy runs twice on the same events.
    strategy.compact(request);
    strategy.compact(request);
    // Then the service records one, and a later pass covers the turns that followed.
    service.compact("chat-3", r -> true, strategy);
    service.appendEvent(event("chat-3", "u4", new UserMessage("question 4")));
    service.compact("chat-3", r -> true, strategy);

    var ids =
        memory
            .sessions()
            .get(SEGMENT.withSession("chat-3"), Instant.now())
            .orElseThrow()
            .messages()
            .stream()
            .map(MemoryMessage::id)
            .toList();
    assertThat(ids).containsExactly("u0", "a0", "u1", "a1", "u2", "a2", "u3", "a3");
  }

  @Test
  void aSessionWithoutAPrincipalIsForwardedUnderTheDefaultSubject() {
    service.create(CreateSessionRequest.builder().id("chat-4").build());
    service.appendEvent(event("chat-4", "u0", new UserMessage("first")));
    service.appendEvent(event("chat-4", "u1", new UserMessage("second")));

    service.compact("chat-4", r -> true, forwarding(window()));

    assertThat(
            memory
                .sessions()
                .get(MemoryScope.of(TENANT, "anonymous").withSession("chat-4"), Instant.now())
                .orElseThrow()
                .messages())
        .extracting(MemoryMessage::id)
        .containsExactly("u0");
  }

  private static SessionEvent event(String sessionId, String id, Message message) {
    return SessionEvent.builder().id(id).sessionId(sessionId).message(message).build();
  }
}
