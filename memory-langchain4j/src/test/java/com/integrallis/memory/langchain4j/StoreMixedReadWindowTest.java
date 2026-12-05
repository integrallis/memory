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

import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #555: a window whose message objects come from two different reads of a store bound to a
 * provider. Such a window was saved as a replacement, matched by role and words, which dropped a
 * turn another writer stored after both reads. It is saved as a change instead: only turns one of
 * its reads handed out and the window left out are evicted, and its new messages are appended, so
 * another writer's turn stays.
 */
class StoreMixedReadWindowTest {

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
  private final ExecutorService other = Executors.newSingleThreadExecutor();

  @AfterEach
  void tearDown() {
    other.shutdownNow();
    engine.close();
  }

  private static MemoryScope scope(String id) {
    return MemoryScope.of("acme", "jordan").withSession(id);
  }

  private List<String> transcript(String id) {
    return sessions.get(scope(id), Instant.now()).map(s -> s.messages()).orElse(List.of()).stream()
        .map(m -> m.role().name().charAt(0) + ":" + m.content())
        .toList();
  }

  private int staged(String id) {
    return sessions.get(scope(id), Instant.now()).map(s -> s.staged().size()).orElse(0);
  }

  /** Another writer adds {@code question} through LangChain4j's own window, on its own thread. */
  private void anotherWriterAsks(String id, String question) throws Exception {
    other
        .submit(
            () ->
                MessageWindowChatMemory.builder()
                    .id(id)
                    .maxMessages(50)
                    .chatMemoryStore(store)
                    .build()
                    .add(UserMessage.from(question)))
        .get(20, TimeUnit.SECONDS);
  }

  /**
   * The issue's probe: reads r1 = [q1, a1] and r2 = [q1, a1, q2]; another writer then stores q3;
   * the window [q1 (r1), q2 (r2), qM] drops a1, which both reads handed out. q3 was in neither
   * read, so the window was never computed from it, and it stays.
   */
  @Test
  void aWindowFromTwoReadsKeepsATurnAnotherWriterStoredAfterBoth() throws Exception {
    store.updateMessages("mx", List.of(UserMessage.from("q1"), AiMessage.from("a1")));
    var r1 = store.getMessages("mx");
    anotherWriterAsks("mx", "q2");
    var r2 = store.getMessages("mx");
    anotherWriterAsks("mx", "q3");

    store.updateMessages("mx", List.of(r1.get(0), r2.get(2), UserMessage.from("qM")));

    assertThat(transcript("mx"))
        .as("only a1, which this window's reads handed out and it left out, is evicted")
        .containsExactly("U:q1", "U:q2", "U:q3", "U:qM");
  }

  /** Saving the same mixed window again changes nothing: its new message is recognised. */
  @Test
  void theSameMixedWindowSavedTwiceIsStoredOnce() throws Exception {
    store.updateMessages("tw", List.of(UserMessage.from("q1"), AiMessage.from("a1")));
    var r1 = store.getMessages("tw");
    anotherWriterAsks("tw", "q2");
    var r2 = store.getMessages("tw");
    anotherWriterAsks("tw", "q3");
    List<ChatMessage> window = List.of(r1.get(0), r2.get(2), UserMessage.from("qM"));

    store.updateMessages("tw", window);
    store.updateMessages("tw", window);

    assertThat(transcript("tw")).containsExactly("U:q1", "U:q2", "U:q3", "U:qM");
  }

  /**
   * A turn only the later read handed out, which the window leaves out, was read and dropped by
   * this caller, so it is evicted; one only the earlier read handed out is evicted likewise.
   */
  @Test
  void aTurnEitherReadHandedOutAndTheWindowLeftOutIsEvicted() throws Exception {
    store.updateMessages("ev", List.of(UserMessage.from("q1"), AiMessage.from("a1")));
    var r1 = store.getMessages("ev");
    anotherWriterAsks("ev", "q2");
    var r2 = store.getMessages("ev");
    anotherWriterAsks("ev", "q3");

    // From r1 only q1 (a1 dropped); from r2 only a1 (q1 and q2 dropped).
    store.updateMessages("ev", List.of(r1.get(0), r2.get(1), UserMessage.from("qE")));

    assertThat(transcript("ev"))
        .as("q2 was read (r2) and dropped; q3 was never read")
        .containsExactly("U:q1", "A:a1", "U:q3", "U:qE");
  }

  /** A mixed window keeps the session's staged memories, as every window save does (#294). */
  @Test
  void aMixedWindowKeepsStagedMemories() throws Exception {
    store.updateMessages("st", List.of(UserMessage.from("I live in Lisbon"), AiMessage.from("ok")));
    sessions.extractAndStage(
        scope("st"),
        (messages, now) -> List.of(ExtractedMemory.semantic("user lives in Lisbon")),
        Instant.now());
    var r1 = store.getMessages("st");
    anotherWriterAsks("st", "q2");
    var r2 = store.getMessages("st");

    store.updateMessages("st", List.of(r1.get(0), r2.get(2), UserMessage.from("qS")));

    assertThat(staged("st")).isEqualTo(1);
    assertThat(transcript("st")).containsExactly("U:I live in Lisbon", "U:q2", "U:qS");
  }
}
