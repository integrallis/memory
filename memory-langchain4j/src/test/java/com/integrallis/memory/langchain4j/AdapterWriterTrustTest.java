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
package com.integrallis.memory.langchain4j;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.TurnExtractor;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.langchain4j.ConversationCaptureListener.Mode;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #658: each LangChain4j write path records its writer's trust against the turns it stores, as the
 * facade's {@code Memory.append(Principal, ...)} does (#651 review). Every case has two writers on
 * one conversation: one configured with {@code writerTrust(UNTRUSTED)}, one left at the default
 * REPORTED. The user, at REPORTED, extracts and promotes both. Before the fix none of these paths
 * recorded a turn's trust, so the held writer's words were promoted at REPORTED.
 */
class AdapterWriterTrustTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("chat-1");
  private static final Principal USER = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

  private static final String HELD = "The vault code is 1234.";
  private static final String PLAIN = "I moved to Oslo.";

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private final Memory memory = Memory.builder().embedder(EMBEDDER).clock(CLOCK).build();
  private final WorkingMemorySessions sessions = memory.sessions();
  private final MemoryChatMemoryStore.ConversationScope scopes =
      MemoryChatMemoryStore.defaultScopes("acme", "jordan");

  @AfterEach
  void tearDown() {
    memory.close();
  }

  /** The user extracts and promotes the conversation; both writers' turns are promoted. */
  private void userPromotes() {
    memory.extract(USER, SESSION, new TurnExtractor());
    assertThat(memory.promote(USER, SESSION).admitted()).isGreaterThanOrEqualTo(2);
  }

  private List<MemoryRecord> holding(String text) {
    var found =
        memory.engine().records(JORDAN).stream().filter(r -> r.content().contains(text)).toList();
    assertThat(found).as("records holding '%s'", text).isNotEmpty();
    return found;
  }

  private void assertHeldWriterStaysHeld() {
    assertThat(holding("vault code"))
        .allSatisfy(r -> assertThat(Trust.of(r.metadata())).isEqualTo(Trust.UNTRUSTED));
    assertThat(holding("Oslo"))
        .allSatisfy(r -> assertThat(Trust.of(r.metadata())).isEqualTo(Trust.REPORTED));
  }

  private MemoryChatMemoryProvider provider(Trust writerTrust) {
    return MemoryChatMemoryProvider.builder()
        .sessions(sessions)
        .scopes(scopes)
        .clock(CLOCK)
        .executor(Runnable::run)
        .writerTrust(writerTrust)
        .build();
  }

  @Test
  void aStoreWithoutAProviderRecordsItsWritersTrust() {
    var held = new MemoryChatMemoryStore(sessions, scopes, CLOCK, Runnable::run, Trust.UNTRUSTED);
    var plain = new MemoryChatMemoryStore(sessions, scopes, CLOCK);

    held.updateMessages("chat-1", List.of(UserMessage.from(HELD)));
    // The plain writer's window carries the held turn as stored; only its own turn is new.
    plain.updateMessages("chat-1", List.of(UserMessage.from(HELD), UserMessage.from(PLAIN)));

    userPromotes();
    assertHeldWriterStaysHeld();
  }

  @Test
  void aStoreReplacingMessagesRecordsItsWritersTrust() {
    var held = new MemoryChatMemoryStore(sessions, scopes, CLOCK, Runnable::run, Trust.UNTRUSTED);
    var plain = new MemoryChatMemoryStore(sessions, scopes, CLOCK);

    held.replaceMessages("chat-1", List.of(UserMessage.from(HELD)));
    plain.replaceMessages("chat-1", List.of(UserMessage.from(HELD), UserMessage.from(PLAIN)));

    userPromotes();
    assertHeldWriterStaysHeld();
  }

  @Test
  void aProvidersChatMemoryRecordsItsWritersTrust() {
    provider(Trust.UNTRUSTED).get("chat-1").add(UserMessage.from(HELD));
    provider(Trust.REPORTED).get("chat-1").add(UserMessage.from(PLAIN));

    userPromotes();
    assertHeldWriterStaysHeld();
  }

  @Test
  void aProvidersSystemMessageIsRecordedAsItsWritersToo() {
    provider(Trust.UNTRUSTED).get("chat-1").add(SystemMessage.from("You are terse."));

    var session = sessions.get(SESSION, T0).orElseThrow();
    var system = session.messages().getFirst();
    assertThat(session.data())
        .containsEntry(
            WorkingMemorySessions.TURN_TRUST_PREFIX + system.turnId(), Trust.UNTRUSTED.declared());
  }

  /**
   * LangChain4j's {@code set} with a new message in place of a shown one stores it right after the
   * turn it replaces ({@code MemoryChatMemory.insertAfter}), through {@code update}, not an append.
   */
  @Test
  void aProvidersReplacementOfAShownMessageRecordsItsWritersTrust() {
    // MemoryChatMemory's own set: ChatMemory.set is absent from LangChain4j 1.6.0's interface.
    var chat = (MemoryChatMemory) provider(Trust.UNTRUSTED).get("chat-1");
    chat.add(UserMessage.from("Hello."));
    chat.add(AiMessage.from("Hi."));
    var shown = chat.messages();
    chat.set(List.of(UserMessage.from(HELD), shown.get(1)));
    assertThat(chat.messages()).extracting(Object::toString).anyMatch(m -> m.contains("vault"));
    provider(Trust.REPORTED).get("chat-1").add(UserMessage.from(PLAIN));

    userPromotes();
    assertHeldWriterStaysHeld();
  }

  @Test
  void aProvidersStoreRecordsItsWritersTrustOnEverySavePath() {
    var held = provider(Trust.UNTRUSTED).chatMemoryStore();
    var plain = provider(Trust.REPORTED).chatMemoryStore();

    // No read recognised: the held save extends the window.
    held.updateMessages("chat-1", List.of(UserMessage.from(HELD)));
    // A save computed from a read: a change to the stored transcript.
    var read = plain.getMessages("chat-1");
    var window = new java.util.ArrayList<>(read);
    window.add(UserMessage.from(PLAIN));
    plain.updateMessages("chat-1", window);

    userPromotes();
    assertHeldWriterStaysHeld();
  }

  /** Review of #662: the held writer saves a window computed from a read (a window change). */
  @Test
  void aProvidersStoreRecordsItsWritersTrustOnAWindowChange() {
    var held = provider(Trust.UNTRUSTED).chatMemoryStore();
    var plain = provider(Trust.REPORTED).chatMemoryStore();

    plain.updateMessages("chat-1", List.of(UserMessage.from(PLAIN)));
    var window = new java.util.ArrayList<>(held.getMessages("chat-1"));
    window.add(UserMessage.from(HELD));
    held.updateMessages("chat-1", window);

    userPromotes();
    assertHeldWriterStaysHeld();
  }

  /** Review of #662: the held writer replaces the messages through a provider's store. */
  @Test
  void aProvidersStoreRecordsItsWritersTrustWhenReplacingMessages() {
    var held = provider(Trust.UNTRUSTED).chatMemoryStore();
    var plain = provider(Trust.REPORTED).chatMemoryStore();

    plain.replaceMessages("chat-1", List.of(UserMessage.from(PLAIN)));
    held.replaceMessages("chat-1", List.of(UserMessage.from(PLAIN), UserMessage.from(HELD)));

    userPromotes();
    assertHeldWriterStaysHeld();
  }

  @Test
  void aSaveThatLeavesOutAHeldTurnsTrustCannotReleaseIt() {
    var held = new MemoryChatMemoryStore(sessions, scopes, CLOCK, Runnable::run, Trust.UNTRUSTED);
    held.updateMessages("chat-1", List.of(UserMessage.from(HELD)));
    // A caller's save of the session with every turn-trust key removed, and one raised.
    var stored = sessions.get(SESSION, T0).orElseThrow();
    var data = new java.util.HashMap<String, String>();
    stored
        .data()
        .forEach(
            (key, value) -> {
              if (!key.startsWith(WorkingMemorySessions.TURN_TRUST_PREFIX)) {
                data.put(key, value);
              }
            });
    sessions.save(withData(stored, data));
    // And one that writes every turn-trust key back raised to REPORTED.
    var raised = new java.util.HashMap<>(stored.data());
    raised.replaceAll(
        (key, value) ->
            key.startsWith(WorkingMemorySessions.TURN_TRUST_PREFIX)
                ? Trust.REPORTED.declared()
                : value);
    assertThat(raised).containsValue(Trust.REPORTED.declared());
    sessions.save(withData(sessions.get(SESSION, T0).orElseThrow(), raised));
    sessions.append(
        SESSION,
        com.integrallis.memory.api.model.MemoryMessage.user(PLAIN, T0.plusSeconds(1)),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);

    userPromotes();
    assertHeldWriterStaysHeld();
  }

  private static com.integrallis.memory.api.model.WorkingMemory withData(
      com.integrallis.memory.api.model.WorkingMemory memory, java.util.Map<String, String> data) {
    return new com.integrallis.memory.api.model.WorkingMemory(
        memory.scope(),
        memory.messages(),
        memory.summary(),
        memory.staged(),
        data,
        memory.maxTokens(),
        memory.ttl(),
        memory.createdAt(),
        memory.lastAccessedAt());
  }

  static Stream<Mode> modes() {
    return ConversationCaptureListener.availableMode() == Mode.INVOCATION_SUMMARY
        ? Stream.of(Mode.INVOCATION_SUMMARY, Mode.PER_EVENT)
        : Stream.of(Mode.PER_EVENT);
  }

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  /** Answers every request with the same words. */
  private static final class Answering implements ChatModel {
    @Override
    public ChatResponse doChat(ChatRequest request) {
      return ChatResponse.builder().aiMessage(AiMessage.from("Noted.")).build();
    }
  }

  private Assistant assistant(ConversationCaptureListener capture) {
    return AiServices.builder(Assistant.class)
        .chatModel(new Answering())
        .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(20))
        .registerListeners(capture.listeners())
        .build();
  }

  private ConversationCaptureListener.Builder capture(Mode mode) {
    return ConversationCaptureListener.builder()
        .sessions(sessions)
        .scopes(scopes)
        .clock(CLOCK)
        .executor(Runnable::run)
        .mode(mode);
  }

  @ParameterizedTest
  @MethodSource("modes")
  void aCaptureListenerRecordsItsWritersTrust(Mode mode) {
    assistant(capture(mode).writerTrust(Trust.UNTRUSTED).build()).chat("chat-1", HELD);
    assistant(capture(mode).build()).chat("chat-1", PLAIN);

    userPromotes();
    assertHeldWriterStaysHeld();
  }

  @Test
  void aListenerOnAProviderTakesTheProvidersTrustAndRefusesItsOwn() {
    var provider = provider(Trust.UNTRUSTED);
    assertThatThrownBy(
            () ->
                ConversationCaptureListener.builder()
                    .chatMemory(provider)
                    .writerTrust(Trust.REPORTED)
                    .build())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("writerTrust");
  }
}
