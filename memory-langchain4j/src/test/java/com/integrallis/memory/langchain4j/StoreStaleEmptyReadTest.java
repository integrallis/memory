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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #524: a save through a store from {@link MemoryChatMemoryProvider#chatMemoryStore()} made after
 * this thread's last read of the conversation came back empty, when another thread has written to
 * the conversation since. Everything is LangChain4j's own: its {@code MessageWindowChatMemory}
 * reads and writes, and the application's window is built from its message types. Run on every line
 * of the CI matrix (1.6.0, 1.17.2, 1.23.0).
 */
class StoreStaleEmptyReadTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("ez");

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);
  private final MemoryChatMemoryProvider provider =
      MemoryChatMemoryProvider.builder()
          .sessions(sessions)
          .conversationScoped("acme", "jordan")
          .build();
  private final MemoryChatMemoryStore store = provider.chatMemoryStore();
  private final java.util.concurrent.ExecutorService other = Executors.newSingleThreadExecutor();

  @AfterEach
  void tearDown() throws Exception {
    other.shutdownNow();
    other.awaitTermination(10, TimeUnit.SECONDS);
    engine.close();
  }

  private MessageWindowChatMemory window() {
    return MessageWindowChatMemory.builder()
        .id("ez")
        .maxMessages(20)
        .chatMemoryStore(store)
        .build();
  }

  private List<String> transcript() {
    return sessions.get(SESSION, Instant.now()).map(s -> s.messages()).orElse(List.of()).stream()
        .map(m -> m.role() + " " + m.content())
        .toList();
  }

  /** Another thread's LangChain4j chat memory adds {@code texts}, alternately user and AI. */
  private void otherThreadAdds(String... texts) throws Exception {
    other
        .submit(
            () -> {
              var memory = window();
              for (var i = 0; i < texts.length; i++) {
                memory.add(i % 2 == 0 ? UserMessage.from(texts[i]) : AiMessage.from(texts[i]));
              }
            })
        .get(10, TimeUnit.SECONDS);
  }

  /**
   * The issue's trigger: this thread reads an empty conversation, another writes {@code [q1, a1]},
   * and this thread saves a window the application built of new objects, {@code [q1, a1, q2]}. It
   * was stored as {@code [q1, a1, q1, a1, q2]}.
   */
  @Test
  void anApplicationWindowAfterAStaleEmptyReadDoesNotDuplicateTurnsWrittenMeanwhile()
      throws Exception {
    assertThat(window().messages()).isEmpty();
    otherThreadAdds("q1", "a1");

    store.updateMessages(
        "ez", List.of(UserMessage.from("q1"), AiMessage.from("a1"), UserMessage.from("q2")));

    assertThat(transcript()).containsExactly("USER q1", "ASSISTANT a1", "USER q2");
    assertThat(store.getMessages("ez")).hasSize(3);
  }

  /**
   * After an empty read, a window matched only in part keeps the turns written meanwhile that it
   * does not carry: nothing is evicted on a save no read of those turns was computed from.
   */
  @Test
  void aPartlyMatchingWindowAfterAStaleEmptyReadKeepsTheOtherTurns() throws Exception {
    assertThat(window().messages()).isEmpty();
    otherThreadAdds("q1", "a1");

    store.updateMessages("ez", List.of(AiMessage.from("a1"), UserMessage.from("q2")));

    assertThat(transcript()).containsExactly("USER q1", "ASSISTANT a1", "USER q2");
  }

  /**
   * LangChain4j's own first exchange is unchanged: its chat memory reads, finds the conversation
   * empty and saves the one message it added, so a question another invocation stored meanwhile
   * stays, even one with the same words, and the new question is stored as well.
   */
  @Test
  void aFirstExchangeAfterAnEmptyReadStillAppendsItsQuestion() throws Exception {
    assertThat(window().messages()).isEmpty();
    otherThreadAdds("hello");

    store.updateMessages("ez", List.of(UserMessage.from("hello")));

    assertThat(transcript()).containsExactly("USER hello", "USER hello");
  }

  /** The first exchange of a conversation nobody else wrote to is stored as it is. */
  @Test
  void aFirstExchangeOfAnEmptyConversationIsStored() {
    var memory = window();
    memory.add(UserMessage.from("q1"));
    memory.add(AiMessage.from("a1"));

    assertThat(transcript()).containsExactly("USER q1", "ASSISTANT a1");
  }
}
