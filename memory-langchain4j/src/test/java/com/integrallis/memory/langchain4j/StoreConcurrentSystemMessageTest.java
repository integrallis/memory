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
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #547: two concurrent first exchanges on one conversation through LangChain4j's own {@code
 * MessageWindowChatMemory}, each carrying the same system message, over a store from {@link
 * MemoryChatMemoryProvider#chatMemoryStore()}. Both read the conversation empty before either
 * saves. The conversation must hold that system message once, not once per exchange.
 */
class StoreConcurrentSystemMessageTest {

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
  private final ExecutorService pool = Executors.newFixedThreadPool(2);

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    engine.close();
  }

  private List<String> transcript(String id) {
    return sessions
        .get(MemoryScope.of("acme", "jordan").withSession(id), Instant.now())
        .map(s -> s.messages())
        .orElse(List.of())
        .stream()
        .map(m -> m.role().name().charAt(0) + ":" + m.content())
        .toList();
  }

  /** The store, with every read held until both exchanges have read: both read before a save. */
  private ChatMemoryStore bothReadFirst(CyclicBarrier barrier) {
    return new ChatMemoryStore() {
      @Override
      public List<ChatMessage> getMessages(Object id) {
        var read = store.getMessages(id);
        try {
          barrier.await(20, TimeUnit.SECONDS);
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
        return read;
      }

      @Override
      public void updateMessages(Object id, List<ChatMessage> messages) {
        store.updateMessages(id, messages);
      }

      @Override
      public void deleteMessages(Object id) {
        store.deleteMessages(id);
      }
    };
  }

  @Test
  void twoConcurrentFirstExchangesStoreTheirSystemMessageOnce() throws Exception {
    var barrier = new CyclicBarrier(2);
    var exchanges = new ArrayList<Future<?>>();
    for (var k = 0; k < 2; k++) {
      var question = "q" + k;
      exchanges.add(
          pool.submit(
              () -> {
                var memory =
                    MessageWindowChatMemory.builder()
                        .id("sy")
                        .maxMessages(20)
                        .chatMemoryStore(bothReadFirst(barrier))
                        .build();
                memory.add(SystemMessage.from("be brief"));
                memory.add(UserMessage.from(question));
                return null;
              }));
    }
    for (var exchange : exchanges) {
      exchange.get(30, TimeUnit.SECONDS);
    }

    var stored = transcript("sy");
    assertThat(stored)
        .as("one system message, first, then both questions (their order is the race's)")
        .hasSize(3)
        .startsWith("S:be brief");
    assertThat(stored.subList(1, 3)).containsExactlyInAnyOrder("U:q0", "U:q1");
  }
}
