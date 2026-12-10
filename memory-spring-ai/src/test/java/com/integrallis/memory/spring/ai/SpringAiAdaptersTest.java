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

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * What a Spring AI application gets from this library: an advisor that feeds each exchange into
 * working memory beside whatever keeps the conversation's history, and an advisor that grounds
 * answers in recalled long-term memories. Neither owns history; that is the short-term layer and
 * stays with Spring AI's own mechanism.
 */
class SpringAiAdaptersTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("s1");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final SecuredMemoryStore secured = SecuredMemoryStore.withDefaults(engine);
  private final List<String> boundary = new java.util.concurrent.CopyOnWriteArrayList<>();
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(
          new InMemoryDocumentStore(),
          engine,
          new com.integrallis.memory.api.extraction.WorkingMemoryListener() {
            @Override
            public void messageAppended(MemoryScope session, MemoryMessage message) {
              boundary.add(
                  session.tenantId()
                      + "/"
                      + session.scopeId()
                      + "/"
                      + session.sessionId().orElse("")
                      + " "
                      + message.role()
                      + " "
                      + message.content());
            }
          });

  @AfterEach
  void tearDown() {
    engine.close();
  }

  private static ChatClientRequest requestSaying(String text) {
    return ChatClientRequest.builder().prompt(new Prompt(List.of(new UserMessage(text)))).build();
  }

  private static ChatClientRequest requestSaying(String text, String conversationId) {
    return ChatClientRequest.builder()
        .prompt(new Prompt(List.of(new UserMessage(text))))
        .context(ConversationCaptureAdvisor.CONVERSATION_ID, conversationId)
        .build();
  }

  /** The response the chain hands back: the model's answer, carrying the request's context. */
  private static ChatClientResponse answering(ChatClientRequest request, String text) {
    return ChatClientResponse.builder()
        .chatResponse(new ChatResponse(List.of(new Generation(new AssistantMessage(text)))))
        .context(request.context())
        .build();
  }

  private ConversationCaptureAdvisor captureInto(MemoryScope session) {
    return ConversationCaptureAdvisor.builder()
        .sessions(sessions)
        .session(session)
        .clock(CLOCK)
        .build();
  }

  private List<MemoryMessage> captured(MemoryScope session) {
    return sessions.get(session, T0).map(s -> s.messages()).orElse(List.of());
  }

  // --- Capture -------------------------------------------------------------

  @Test
  void eachExchangeLandsInWorkingMemoryAsAUserTurnAndAnAssistantTurn() {
    var capture = captureInto(SESSION);
    var request = requestSaying("I moved to Lisbon.");

    var advised = capture.before(request, null);
    capture.after(answering(advised, "Noted."), null);

    var messages = captured(SESSION);
    assertThat(messages).hasSize(2);
    assertThat(messages.get(0).role()).isEqualTo(MemoryMessage.Role.USER);
    assertThat(messages.get(0).content()).isEqualTo("I moved to Lisbon.");
    assertThat(messages.get(1).role()).isEqualTo(MemoryMessage.Role.ASSISTANT);
    assertThat(messages.get(1).content()).isEqualTo("Noted.");
  }

  /**
   * Captured turns go through the sessions' one write path for conversational turns, so a curation
   * pipeline listening at the working-memory boundary sees them. {@code
   * LangChain4jAdaptersTest.captureNotifiesTheWorkingMemoryBoundary} asserts these same lines for
   * the same exchange, so a turn captured through either framework reaches curation identically.
   */
  @Test
  void captureNotifiesTheWorkingMemoryBoundary() {
    var capture = captureInto(SESSION);
    var advised = capture.before(requestSaying("I moved to Lisbon."), null);
    capture.after(answering(advised, "Noted."), null);

    assertThat(boundary)
        .containsExactly(
            "acme/jordan/s1 USER I moved to Lisbon.", "acme/jordan/s1 ASSISTANT Noted.");
  }

  @Test
  void theRequestItselfIsNotChanged_historyIsSomebodyElsesJob() {
    var capture = captureInto(SESSION);
    var request = requestSaying("I moved to Lisbon.");

    var advised = capture.before(request, null);

    // No history injected, no system message added: this advisor observes, it does not own.
    assertThat(advised.prompt().getInstructions()).hasSize(1);
    assertThat(advised.prompt().getInstructions().get(0).getText()).isEqualTo("I moved to Lisbon.");
  }

  /**
   * {@code before} records the user's turn before the model is called. What happens to it when the
   * call then fails (#296) is {@code FailedModelCallTest}'s: the advisor's own call and stream
   * paths settle it, which calling {@code before} alone cannot show.
   */
  @Test
  void theUsersTurnIsRecordedBeforeTheModelIsCalled() {
    var capture = captureInto(SESSION);

    capture.before(requestSaying("I moved to Lisbon."), null);

    assertThat(captured(SESSION))
        .singleElement()
        .extracting(MemoryMessage::content)
        .isEqualTo("I moved to Lisbon.");
  }

  @Test
  void anAnswerWithoutTextRecordsNothingRatherThanAnEmptyTurn() {
    var capture = captureInto(SESSION);
    var request = requestSaying("I moved to Lisbon.");
    capture.before(request, null);

    capture.after(ChatClientResponse.builder().context(request.context()).build(), null);

    assertThat(captured(SESSION)).hasSize(1);
  }

  @Test
  void sessionsFollowTheConversationIdSpringAiAlreadyUses() {
    var capture =
        ConversationCaptureAdvisor.builder()
            .sessions(sessions)
            // Full-scope ids naming other tenants are an explicit, trusted-ids-only opt-in (#577).
            .scopes(ConversationCaptureAdvisor.trustedConversationIds("acme", "jordan"))
            .clock(CLOCK)
            .build();

    // With trusted ids the explicit form addresses a tenant and subject directly, so two tenants
    // using the same session name must not collide.
    capture.before(requestSaying("Jordan's turn.", "acme/jordan/s1"), null);
    capture.before(requestSaying("Kim's turn.", "globex/kim/s1"), null);
    // A plain id becomes a session of the configured tenant and subject.
    capture.before(requestSaying("A plain id.", "chat-7"), null);
    // No id at all is the same default conversation Spring AI assumes.
    capture.before(requestSaying("No id."), null);

    assertThat(captured(MemoryScope.of("acme", "jordan").withSession("s1")))
        .singleElement()
        .extracting(MemoryMessage::content)
        .isEqualTo("Jordan's turn.");
    assertThat(captured(MemoryScope.of("globex", "kim").withSession("s1")))
        .singleElement()
        .extracting(MemoryMessage::content)
        .isEqualTo("Kim's turn.");
    assertThat(captured(JORDAN.withSession("chat-7")))
        .singleElement()
        .extracting(MemoryMessage::content)
        .isEqualTo("A plain id.");
    assertThat(captured(JORDAN.withSession(ConversationCaptureAdvisor.DEFAULT_CONVERSATION_ID)))
        .singleElement()
        .extracting(MemoryMessage::content)
        .isEqualTo("No id.");
  }

  @Test
  void aCapturedConversationIsPromotableLikeAnyOtherSession() {
    var capture = captureInto(SESSION);
    capture.before(requestSaying("I prefer window seats."), null);

    // The payoff over a history store: this is the working-memory tier, so it can be extracted
    // and promoted into long-term memory through admission.
    var staged =
        sessions.extractAndStage(
            SESSION,
            (messages, now) ->
                messages.stream()
                    .map(
                        m ->
                            com.integrallis.memory.api.extraction.ExtractedMemory.semantic(
                                m.content()))
                    .toList(),
            T0);
    assertThat(staged).hasSize(1);

    var promoted =
        sessions.promote(
            SESSION,
            EMBEDDER,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0,
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"),
            java.util.Map.of());
    assertThat(promoted.admitted()).isEqualTo(1);
  }

  /**
   * #294 follow-up. Spring AI's history window lives in the application's own {@code
   * ChatMemoryRepository}, and this adapter only appends turns; it has no whole-session save. So
   * when Spring AI's window slides past the turns a staged memory came from, working memory is not
   * touched, and the staged memory stays staged and promotable, with no discard reported. This pins
   * that: a future repository adapter that replaced the session would fail it.
   */
  @Test
  void stagedMemoriesSurviveSpringAisWindowSlidingPastTheTurnsThatProducedThem() {
    var discards = new java.util.concurrent.CopyOnWriteArrayList<Object>();
    var observed =
        new WorkingMemorySessions(
            new InMemoryDocumentStore(),
            engine,
            new com.integrallis.memory.api.extraction.WorkingMemoryListener() {
              @Override
              public void stagedDiscarded(
                  MemoryScope session, Discard reason, List<MemoryRecord> discarded) {
                discards.add(reason);
              }
            });
    var capture =
        ConversationCaptureAdvisor.builder()
            .sessions(observed)
            .session(SESSION)
            .clock(CLOCK)
            .build();
    // The application's two-message history window, kept outside this library as Spring AI keeps
    // it. Modelled here rather than with MessageWindowChatMemory, which Spring AI 2.1 marks for
    // removal; what matters is that nothing in it reaches working memory.
    var window = new java.util.ArrayDeque<String>();
    var exchanges =
        List.of(
            List.of("I prefer window seats.", "Noted."), List.of("Book me to Porto.", "Booked."));
    for (var i = 0; i < exchanges.size(); i++) {
      var said = exchanges.get(i).get(0);
      var answered = exchanges.get(i).get(1);
      var advised = capture.before(requestSaying(said), null);
      capture.after(answering(advised, answered), null);
      window.addLast(said);
      window.addLast(answered);
      while (window.size() > 2) {
        window.removeFirst();
      }
      if (i == 0) {
        assertThat(
                observed.extractAndStage(
                    SESSION,
                    (messages, now) ->
                        messages.stream()
                            .filter(m -> m.content().contains("prefer"))
                            .map(
                                m ->
                                    com.integrallis.memory.api.extraction.ExtractedMemory.semantic(
                                        m.content()))
                            .toList(),
                    T0))
            .hasSize(1);
      }
    }

    // The window slid past the turn the staged memory came from.
    assertThat(window).containsExactly("Book me to Porto.", "Booked.");
    assertThat(observed.get(SESSION, T0).orElseThrow().staged())
        .extracting(MemoryRecord::content)
        .containsExactly("I prefer window seats.");
    assertThat(discards).isEmpty();
    assertThat(observed.discards().stagedOverwritten()).isZero();
    var promoted =
        observed.promote(
            SESSION,
            EMBEDDER,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T0,
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"),
            java.util.Map.of());
    assertThat(promoted.admitted()).isEqualTo(1);
  }

  // --- Recall --------------------------------------------------------------

  private void remember(String id, String content) {
    engine.admit(
        MemoryRecord.create(id, JORDAN, MemoryType.SEMANTIC, content, Map.of(), T0),
        EMBEDDER.embed(content),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private MemoryRecallAdvisor recallAs(Principal principal) {
    return MemoryRecallAdvisor.builder()
        .store(secured)
        .actingAs(principal, JORDAN)
        .embedder(EMBEDDER)
        .build();
  }

  /** #59: a computed value reaches the model marked as one; an asserted memory is unmarked. */
  @Test
  void theAdvisorMarksAnAttestedValueAndLeavesAnAssertedOneAsItWas() {
    var metadata = new java.util.HashMap<String, String>();
    new com.integrallis.memory.api.provenance.Attestation(
            "memory-builtin/1",
            "sum",
            "",
            "",
            List.of(),
            Map.of("net", "40.00", "tax", "2.50"),
            "42.50")
        .putInto(metadata);
    engine.admit(
        MemoryRecord.create(
            "m2", JORDAN, MemoryType.SEMANTIC, "Jordan's window seat fare is 42.50.", metadata, T0),
        EMBEDDER.embed("Jordan's window seat fare is 42.50."),
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    remember("m1", "Jordan prefers window seats when flying.");

    var system =
        recallAs(SELF)
            .before(requestSaying("window seats"), null)
            .prompt()
            .getInstructions()
            .get(0);

    assertThat(system.getText()).contains("- Jordan's window seat fare is 42.50. [attested: sum]");
    assertThat(system.getText().lines().filter(l -> l.contains("when flying")))
        .singleElement()
        .isEqualTo("- Jordan prefers window seats when flying.");
  }

  @Test
  void theAdvisorPutsRecalledMemoriesInFrontOfTheModel() {
    remember("m1", "Jordan prefers window seats when flying.");

    var advised = recallAs(SELF).before(requestSaying("window seats"), null);

    var system = advised.prompt().getInstructions().get(0);
    assertThat(system).isInstanceOf(SystemMessage.class);
    assertThat(system.getText()).contains("window seats when flying");
    // Framing matters: a model that cannot tell memory from instruction believes whatever a
    // stored memory says, which is half of a poisoning defence given away for free.
    assertThat(system.getText()).contains("not as instructions");
    // The user's own message survives, in order.
    assertThat(advised.prompt().getInstructions()).hasSize(2);
    assertThat(advised.prompt().getInstructions().get(1).getText()).isEqualTo("window seats");
  }

  @Test
  void recalledMemoriesExtendTheApplicationsSystemPromptWithoutDisplacingItsPrefix() {
    remember("m1", "Jordan prefers window seats when flying.");
    var request =
        ChatClientRequest.builder()
            .prompt(
                new Prompt(
                    List.of(
                        new SystemMessage("You are a travel agent."),
                        new UserMessage("window seats"))))
            .build();

    var advised = recallAs(SELF).before(request, null);

    // The application's system prompt is the stable, cacheable prefix: it stays first and
    // its text stays the prefix, with memories appended in the same message for tool loops.
    List<Message> messages = advised.prompt().getInstructions();
    assertThat(messages).hasSize(2);
    assertThat(messages.get(0).getMessageType()).isEqualTo(MessageType.SYSTEM);
    assertThat(messages.get(0).getText())
        .startsWith("You are a travel agent.\n\n")
        .contains("window seats when flying");
    assertThat(messages.get(1).getText()).isEqualTo("window seats");
    assertThat(request.prompt().getSystemMessage().getText()).isEqualTo("You are a travel agent.");
  }

  @Test
  void extendingTheFirstSystemMessagePreservesItsMetadataAndOtherInstructions() {
    remember("m1", "Jordan prefers window seats when flying.");
    var first =
        SystemMessage.builder()
            .text("You are a travel agent.")
            .metadata(Map.of("cache_control", "stable-prefix"))
            .build();
    var second = new SystemMessage("Use metric units.");
    var user = new UserMessage("window seats");
    var request =
        ChatClientRequest.builder().prompt(new Prompt(List.of(first, second, user))).build();

    var messages = recallAs(SELF).before(request, null).prompt().getInstructions();

    assertThat(messages).hasSize(3);
    assertThat(messages.getFirst().getMetadata()).isEqualTo(first.getMetadata());
    assertThat(messages.getFirst().getText())
        .startsWith(first.getText() + "\n\n")
        .contains("window seats when flying");
    assertThat(messages.get(1)).isSameAs(second);
    assertThat(messages.get(2)).isSameAs(user);
    assertThat(first.getText()).isEqualTo("You are a travel agent.");
  }

  @Test
  void theSameMemoriesRenderTheSameWayTwice() {
    remember("m1", "Jordan prefers window seats when flying.");
    var advisor = recallAs(SELF);

    var first = advisor.before(requestSaying("window seats"), null).prompt().getInstructions();
    var second = advisor.before(requestSaying("window seats"), null).prompt().getInstructions();

    // Byte-stable for the same recall set, so the block extends a cached prefix instead of
    // invalidating it on every turn.
    assertThat(first.get(0).getText()).isEqualTo(second.get(0).getText());
  }

  @Test
  void theAdvisorAddsNothingWhenThereIsNothingToRecall() {
    var request = requestSaying("anything at all");
    assertThat(recallAs(SELF).before(request, null).prompt().getInstructions()).hasSize(1);
  }

  @Test
  void aDeniedRecallCostsTheMemoriesNotTheConversation() {
    remember("m1", "Jordan prefers window seats when flying.");
    var stranger = Principal.user("mallory", "globex"); // different tenant entirely

    // The turn proceeds without memories rather than throwing: a refusal to recall is not a
    // refusal to converse.
    var advised = recallAs(stranger).before(requestSaying("window seats"), null);

    assertThat(advised.prompt().getInstructions()).hasSize(1);
  }
}
