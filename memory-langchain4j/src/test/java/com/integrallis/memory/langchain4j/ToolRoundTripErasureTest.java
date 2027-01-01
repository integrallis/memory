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
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #460 review (rr #861): the reply to a user's turn in a tool-using conversation is the whole round
 * trip, every tool-call turn and every tool result up to and including the final answer, with their
 * turn data; author erasure removes all of it with the question. A round trip with no final answer
 * held, or one another speaker's turn interrupts, cannot be told apart from something else, and the
 * erasure refuses. Every conversation goes through the provider's chat memory, as an AiServices
 * application drives it.
 */
class ToolRoundTripErasureTest {

  private static final MemoryScope CHANNEL = MemoryScope.of("acme", "ch-launch");
  private static final MemoryScope SESSION = CHANNEL.withSession("chat-1");
  private static final Principal OWNER = Principal.user("ch-launch", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);
  private static final String SECRET = "Quillmarsh562";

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

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(CLOCK).purgeScheduling(false).build();
  private final AtomicReference<String> speaking = new AtomicReference<>();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private ChatMemory chat(int maxMessages) {
    var builder =
        MemoryChatMemoryProvider.builder()
            .sessions(memory.sessions())
            .scopes(MemoryChatMemoryStore.defaultScopes("acme", "ch-launch"))
            .clock(CLOCK)
            .executor(Runnable::run)
            .speaker((memoryId, message) -> Principal.user(speaking.get(), "acme"));
    if (maxMessages > 0) builder = builder.maxMessages(maxMessages);
    return builder.build().get("chat-1");
  }

  private static ToolExecutionRequest call(String id, String file) {
    return ToolExecutionRequest.builder()
        .id(id)
        .name("lookup")
        .arguments("{\"file\":\"" + file + "\"}")
        .build();
  }

  private static ToolExecutionResultMessage result(String id, String text) {
    return ToolExecutionResultMessage.from(id, "lookup", text);
  }

  private void dana(ChatMemory chat, String words) {
    speaking.set("dana");
    chat.add(UserMessage.from(words));
  }

  /** Tom's own question and its plain answer, after Dana's round trip: these must stay. */
  private void tomAsks(ChatMemory chat) {
    speaking.set("tom");
    chat.add(UserMessage.from("Tom asks about Brackenford217."));
    chat.add(AiMessage.from("Brackenford217 is a room."));
  }

  private WorkingMemory session() {
    return memory.sessions().get(SESSION, T0).orElseThrow();
  }

  private void erasesTheWholeRoundTripAndKeepsTom() {
    var certificate =
        memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard-dana");
    assertThat(certificate.complete()).isTrue();
    var after = session();
    assertThat(after.messages())
        .extracting(MemoryMessage::content)
        .containsExactly("Tom asks about Brackenford217.", "Brackenford217 is a room.");
    assertThat(after.messages()).noneMatch(turn -> turn.content().contains(SECRET));
    assertThat(after.data().values()).noneMatch(value -> value.contains(SECRET));
    var held = new java.util.HashSet<String>();
    after.messages().forEach(turn -> held.add(turn.turnId()));
    // Tom's plain answer has no tool calls; nothing of the round trip's turn data is left.
    assertThat(after.data().keySet())
        .filteredOn(key -> key.startsWith(ToolCalls.PREFIX))
        .allMatch(key -> held.contains(key.substring(ToolCalls.PREFIX.length())));
  }

  private void refusesAndKeepsEverything() {
    var before = session();
    assertThatThrownBy(
            () -> memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard-dana"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(session().messages()).isEqualTo(before.messages());
    assertThat(session().data()).isEqualTo(before.data());
  }

  @Test
  void aSingleToolCallRoundTripIsErasedWhole() {
    var chat = chat(0);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call("call-1", SECRET + ".png"))));
    chat.add(result("call-1", SECRET + " is a badge"));
    chat.add(AiMessage.from("It is the " + SECRET + " badge."));
    tomAsks(chat);
    erasesTheWholeRoundTripAndKeepsTom();
  }

  @Test
  void aParallelToolCallRoundTripIsErasedWhole() {
    var chat = chat(0);
    dana(chat, "Compare " + SECRET + ".png and " + SECRET + ".txt.");
    chat.add(
        AiMessage.from(List.of(call("call-1", SECRET + ".png"), call("call-2", SECRET + ".txt"))));
    chat.add(result("call-1", SECRET + " is a badge"));
    chat.add(result("call-2", SECRET + " is a name"));
    chat.add(AiMessage.from("Both are " + SECRET + "."));
    tomAsks(chat);
    erasesTheWholeRoundTripAndKeepsTom();
  }

  @Test
  void aChainedToolCallRoundTripIsErasedWhole() {
    var chat = chat(0);
    dana(chat, "Who owns " + SECRET + "?");
    chat.add(AiMessage.from(List.of(call("call-1", SECRET + ".png"))));
    chat.add(result("call-1", SECRET + " is badge 7"));
    chat.add(AiMessage.from(List.of(call("call-2", "badge-7"))));
    chat.add(result("call-2", "badge 7 belongs to Dana " + SECRET));
    chat.add(AiMessage.from("Dana owns " + SECRET + "."));
    tomAsks(chat);
    erasesTheWholeRoundTripAndKeepsTom();
  }

  @Test
  void aRoundTripWithNoFinalAnswerRefuses() {
    var chat = chat(0);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call("call-1", SECRET + ".png"))));
    chat.add(result("call-1", SECRET + " is a badge"));
    refusesAndKeepsEverything();
  }

  @Test
  void aRoundTripAnotherSpeakerInterruptsRefuses() {
    var chat = chat(0);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call("call-1", SECRET + ".png"))));
    chat.add(result("call-1", SECRET + " is a badge"));
    tomAsks(chat);
    refusesAndKeepsEverything();
  }

  /**
   * rr2 #861: two concurrent invocations on one shared memory interleave Dana's round trip with
   * Tom's exchange. The tool result is bound to Dana's call by its id, so it is neither Tom's
   * (erasing Tom must not take it) nor closed by Dana's run (no final answer of hers is held in
   * it): erasing either refuses, changing nothing.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"dana", "tom"})
  void anInterleavedRoundTripRefusesErasingEitherSpeaker(String erased) {
    var chat = chat(0);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call("call-1", SECRET + ".png"))));
    tomAsks(chat);
    chat.add(result("call-1", SECRET + " is a badge"));
    chat.add(AiMessage.from("It is the " + SECRET + " badge."));
    var before = session();
    assertThatThrownBy(
            () -> memory.eraseRecords(OWNER, CHANNEL, erased, Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(session().messages()).isEqualTo(before.messages());
    assertThat(session().data()).isEqualTo(before.data());
  }

  /**
   * The id a Models local chat model gives a response's {@code index}th tool call: models-api
   * {@code ToolCall.syntheticId}, {@code String.format("%0" + 9 + "d", index)}. It is positional,
   * so every response's first call is "000000000".
   */
  private static String synthetic(int index) {
    return String.format("%09d", index);
  }

  /**
   * rr3 #861: two concurrent requests whose calls both carry "000000000". While both are open, a
   * result cannot be told to answer one rather than the other: erasing either speaker refuses.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"dana", "tom"})
  void concurrentRoundTripsWithRepeatedCallIdsRefuseErasingEitherSpeaker(String erased) {
    var chat = chat(0);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call(synthetic(0), SECRET + ".png"))));
    speaking.set("tom");
    chat.add(UserMessage.from("Where is Brackenford217?"));
    chat.add(AiMessage.from(List.of(call(synthetic(0), "Brackenford217"))));
    chat.add(result(synthetic(0), "Brackenford217 is a room"));
    chat.add(AiMessage.from("Brackenford217 is a room."));
    chat.add(result(synthetic(0), SECRET + " is a badge"));
    chat.add(AiMessage.from("It is the " + SECRET + " badge."));
    var before = session();
    assertThatThrownBy(
            () -> memory.eraseRecords(OWNER, CHANNEL, erased, Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(session().messages()).isEqualTo(before.messages());
    assertThat(session().data()).isEqualTo(before.data());
  }

  /**
   * rr3 #861: Tom's round trip, bound by its own id, runs inside Dana's while her call still waits
   * for its result. Whose the assistant turns after Tom's question are cannot be shown while Dana's
   * round trip is open, and her run holds her call but not its result or her answer: erasing either
   * speaker refuses, changing nothing.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"dana", "tom"})
  void aRoundTripNestedInsideAnOpenOneRefusesErasingEitherSpeaker(String erased) {
    var chat = chat(0);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call("c1", SECRET + ".png"))));
    speaking.set("tom");
    chat.add(UserMessage.from("Where is Brackenford217?"));
    chat.add(AiMessage.from(List.of(call("c2", "Brackenford217"))));
    chat.add(result("c2", "Brackenford217 is a room"));
    chat.add(AiMessage.from("Brackenford217 is a room."));
    chat.add(result("c1", SECRET + " is a badge"));
    chat.add(AiMessage.from("It is the " + SECRET + " badge."));
    var before = session();
    assertThatThrownBy(
            () -> memory.eraseRecords(OWNER, CHANNEL, erased, Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(session().messages()).isEqualTo(before.messages());
    assertThat(session().data()).isEqualTo(before.data());
  }

  /**
   * rr3 #861: Dana's call is still waiting for its result when Tom asks, so the answer after Tom's
   * question may be Dana's: erasing Tom refuses.
   */
  @Test
  void anExchangeAskedWhileAnEarlierCallWaitsRefusesErasingItsAsker() {
    var chat = chat(0);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call("c1", SECRET + ".png"))));
    tomAsks(chat);
    var before = session();
    assertThatThrownBy(() -> memory.eraseRecords(OWNER, CHANNEL, "tom", Optional.empty(), "off"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(session().messages()).isEqualTo(before.messages());
  }

  /** rr3 #861: a result of Dana's call that arrives after her answer is outside her round trip. */
  @Test
  void aResultArrivingAfterItsRoundTripsAnswerRefuses() {
    var chat = chat(0);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call("c1", SECRET + ".png"))));
    chat.add(AiMessage.from("Still looking."));
    speaking.set("tom");
    chat.add(UserMessage.from("Where is Brackenford217?"));
    chat.add(result("c1", SECRET + " is a badge"));
    var before = session();
    assertThatThrownBy(() -> memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "off"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(session().messages()).isEqualTo(before.messages());
  }

  /**
   * rr3 #861: of two parallel calls, one result arrives before Dana's answer and one after another
   * speaker's question: the late one is her round trip's but outside it, so erasing Dana refuses.
   */
  @Test
  void aParallelCallsLateResultOutsideTheRoundTripRefuses() {
    var chat = chat(0);
    dana(chat, "Compare " + SECRET + ".png and " + SECRET + ".txt.");
    chat.add(
        AiMessage.from(List.of(call(synthetic(0), SECRET + ".png"), call(synthetic(1), "txt"))));
    chat.add(result(synthetic(0), SECRET + " is a badge"));
    chat.add(AiMessage.from("The png is the " + SECRET + " badge."));
    tomAsks(chat);
    chat.add(result(synthetic(1), SECRET + " is a name"));
    var before = session();
    assertThatThrownBy(() -> memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "off"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThat(session().messages()).isEqualTo(before.messages());
  }

  /** rr3 #861: sequential round trips with the same synthetic id are each their asker's. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"dana", "tom"})
  void sequentialRoundTripsWithRepeatedCallIdsAreEachErasedWithTheirAsker(String erased) {
    var chat = chat(0);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call(synthetic(0), SECRET + ".png"))));
    chat.add(result(synthetic(0), SECRET + " is a badge"));
    chat.add(AiMessage.from("It is the " + SECRET + " badge."));
    speaking.set("tom");
    chat.add(UserMessage.from("Where is Brackenford217?"));
    chat.add(AiMessage.from(List.of(call(synthetic(0), "Brackenford217"))));
    chat.add(result(synthetic(0), "Brackenford217 is a room"));
    chat.add(AiMessage.from("Brackenford217 is a room."));
    var certificate =
        memory.eraseRecords(OWNER, CHANNEL, erased, Optional.empty(), "offboard-" + erased);
    assertThat(certificate.complete()).isTrue();
    var kept = erased.equals("dana") ? "Brackenford217" : SECRET;
    var gone = erased.equals("dana") ? SECRET : "Brackenford217";
    assertThat(session().messages()).hasSize(4);
    assertThat(session().messages()).anyMatch(turn -> turn.content().contains(kept));
    assertThat(session().messages()).noneMatch(turn -> turn.content().contains(gone));
    assertThat(session().data().values()).noneMatch(value -> value.contains(gone));
  }

  /** rr3 #861: one person's repeated round trips, each numbering its call from zero, erase. */
  @Test
  void onePersonsRepeatedRoundTripsWithRepeatedCallIdsAreErased() {
    var chat = chat(0);
    for (var round = 1; round <= 3; round++) {
      dana(chat, "Round " + round + ": what is in " + SECRET + ".png?");
      chat.add(
          AiMessage.from(
              List.of(call(synthetic(0), SECRET + ".png"), call(synthetic(1), SECRET + ".txt"))));
      chat.add(result(synthetic(0), SECRET + " is a badge"));
      chat.add(result(synthetic(1), SECRET + " is a name"));
      chat.add(AiMessage.from("Round " + round + ": it is the " + SECRET + " badge."));
    }
    tomAsks(chat);
    erasesTheWholeRoundTripAndKeepsTom();
  }

  /** Two round trips one after the other are each their asker's, bound by their call ids. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"dana", "tom"})
  void sequentialRoundTripsAreEachErasedWithTheirAsker(String erased) {
    var chat = chat(0);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call("call-1", SECRET + ".png"))));
    chat.add(result("call-1", SECRET + " is a badge"));
    chat.add(AiMessage.from("It is the " + SECRET + " badge."));
    speaking.set("tom");
    chat.add(UserMessage.from("Where is Brackenford217?"));
    chat.add(AiMessage.from(List.of(call("call-2", "Brackenford217"))));
    chat.add(result("call-2", "Brackenford217 is a room"));
    chat.add(AiMessage.from("Brackenford217 is a room."));
    var certificate =
        memory.eraseRecords(OWNER, CHANNEL, erased, Optional.empty(), "offboard-" + erased);
    assertThat(certificate.complete()).isTrue();
    var kept = erased.equals("dana") ? "Brackenford217" : SECRET;
    var gone = erased.equals("dana") ? SECRET : "Brackenford217";
    assertThat(session().messages()).hasSize(4);
    assertThat(session().messages()).anyMatch(turn -> turn.content().contains(kept));
    assertThat(session().messages()).noneMatch(turn -> turn.content().contains(gone));
    assertThat(session().data().values()).noneMatch(value -> value.contains(gone));
  }

  /** A tool result that arrives after another speaker's question may be Dana's: refused. */
  @Test
  void aToolResultAfterAnotherSpeakersQuestionRefuses() {
    var chat = chat(0);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call("call-1", SECRET + ".png"))));
    speaking.set("tom");
    chat.add(UserMessage.from("Tom asks about Brackenford217."));
    chat.add(result("call-1", SECRET + " is a badge"));
    chat.add(AiMessage.from("It is the " + SECRET + " badge."));
    refusesAndKeepsEverything();
  }

  /**
   * The provider's chat memory evicts the start of the round trip from what the model is shown (a
   * window of three); the session still holds it, hidden, so it is still Dana's reply and goes with
   * her question.
   */
  @Test
  void aRoundTripCutOffByTheChatMemoryWindowIsStillErasedWhole() {
    var chat = chat(3);
    dana(chat, "What is in " + SECRET + ".png?");
    chat.add(AiMessage.from(List.of(call("call-1", SECRET + ".png"))));
    chat.add(result("call-1", SECRET + " is a badge"));
    chat.add(AiMessage.from("It is the " + SECRET + " badge."));
    tomAsks(chat);
    assertThat(chat.messages()).hasSizeLessThanOrEqualTo(3);
    assertThat(session().messages()).hasSize(6);
    erasesTheWholeRoundTripAndKeepsTom();
  }

  /**
   * A {@code MessageWindowChatMemory} over the provider's store evicts by saving a shorter window:
   * the store then no longer holds Dana's question, and the rest of her round trip is left with no
   * question it answers. Whose it is cannot be shown, so the erasure must not certify it gone.
   */
  @Test
  void aRoundTripWhoseQuestionAStoreWindowEvictedIsNeverCertifiedGone() {
    var store =
        MemoryChatMemoryProvider.builder()
            .sessions(memory.sessions())
            .scopes(MemoryChatMemoryStore.defaultScopes("acme", "ch-launch"))
            .clock(CLOCK)
            .executor(Runnable::run)
            .speaker((memoryId, message) -> Principal.user(speaking.get(), "acme"))
            .build()
            .chatMemoryStore();
    var window =
        dev.langchain4j.memory.chat.MessageWindowChatMemory.builder()
            .id("chat-1")
            .maxMessages(3)
            .chatMemoryStore(store)
            .build();
    dana(window, "What is in " + SECRET + ".png?");
    window.add(AiMessage.from(List.of(call("call-1", SECRET + ".png"))));
    window.add(result("call-1", SECRET + " is a badge"));
    window.add(AiMessage.from("It is the " + SECRET + " badge."));
    assertThat(session().messages())
        .extracting(MemoryMessage::role)
        .containsExactly(
            MemoryMessage.Role.ASSISTANT, MemoryMessage.Role.TOOL, MemoryMessage.Role.ASSISTANT);
    var before = session();
    assertThatThrownBy(
            () -> memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard-dana"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("tool round trip whose question is no longer held");
    assertThat(session().messages()).isEqualTo(before.messages());
  }
}
