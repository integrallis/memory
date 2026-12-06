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
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #555, owner decision: {@link MemoryChatMemoryStore#replaceMessages} replaces a conversation's
 * transcript with a window and keeps the session's staged memories, as the store's save did before
 * #539 (#294). Clearing first ({@code deleteMessages}) discards them. The conversation is written
 * and read through LangChain4j's own {@code MessageWindowChatMemory}.
 */
class StoreReplaceMessagesTest {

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
  private final MemoryChatMemoryStore bound = provider.chatMemoryStore();
  private final MemoryChatMemoryStore plain =
      new MemoryChatMemoryStore(sessions, MemoryChatMemoryStore.defaultScopes("acme", "jordan"));

  @AfterEach
  void tearDown() {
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

  private static ChatMemory window(String id, MemoryChatMemoryStore store) {
    return MessageWindowChatMemory.builder().id(id).maxMessages(50).chatMemoryStore(store).build();
  }

  /** A conversation with one exchange, and a memory staged from it. */
  private void converse(String id, MemoryChatMemoryStore store) {
    var memory = window(id, store);
    memory.add(UserMessage.from("I live in Lisbon"));
    memory.add(AiMessage.from("noted"));
    sessions.extractAndStage(
        scope(id),
        (messages, now) -> List.of(ExtractedMemory.semantic("user lives in Lisbon")),
        Instant.now());
    assertThat(staged(id)).isEqualTo(1);
  }

  private static List<ChatMessage> newConversation() {
    return List.of(
        SystemMessage.from("be brief"), UserMessage.from("new topic"), AiMessage.from("go on"));
  }

  @Test
  void aBoundStoreReplacesTheTranscriptAndKeepsStagedMemories() {
    converse("bd", bound);

    bound.replaceMessages("bd", newConversation());

    assertThat(transcript("bd")).containsExactly("S:be brief", "U:new topic", "A:go on");
    assertThat(staged("bd")).as("the staged memory stays").isEqualTo(1);
    var memory = window("bd", bound);
    assertThat(memory.messages()).as("LangChain4j reads the window").isEqualTo(newConversation());
    memory.add(UserMessage.from("and then?"));
    assertThat(transcript("bd"))
        .as("the conversation continues from the replacement")
        .containsExactly("S:be brief", "U:new topic", "A:go on", "U:and then?");
  }

  @Test
  void aStoreWithNoProviderReplacesTheTranscriptAndKeepsStagedMemories() {
    converse("pl", plain);

    plain.replaceMessages("pl", newConversation());

    assertThat(transcript("pl")).containsExactly("S:be brief", "U:new topic", "A:go on");
    assertThat(staged("pl")).isEqualTo(1);
    assertThat(window("pl", plain).messages()).isEqualTo(newConversation());
  }

  /** The documented alternative, for contrast: clearing first discards the staged memory. */
  @Test
  void clearingFirstDiscardsStagedMemories() {
    converse("cf", bound);

    bound.deleteMessages("cf");
    bound.updateMessages("cf", newConversation());

    assertThat(transcript("cf")).containsExactly("S:be brief", "U:new topic", "A:go on");
    assertThat(staged("cf")).isZero();
  }

  /** As documented: an explicit replacement replaces turns other writers stored before it. */
  @Test
  void aReplacementReplacesAnotherWritersTurnStoredBeforeIt() throws Exception {
    converse("ow", bound);
    var other = Executors.newSingleThreadExecutor();
    try {
      other
          .submit(() -> window("ow", bound).add(UserMessage.from("another writer's question")))
          .get(20, TimeUnit.SECONDS);
    } finally {
      other.shutdownNow();
    }

    bound.replaceMessages("ow", List.of(UserMessage.from("only this")));

    assertThat(transcript("ow")).containsExactly("U:only this");
    assertThat(staged("ow")).isEqualTo(1);
  }

  @Test
  void aNullWindowIsRefused() {
    assertThatThrownBy(() -> bound.replaceMessages("nl", null))
        .isInstanceOf(NullPointerException.class);
  }
}
