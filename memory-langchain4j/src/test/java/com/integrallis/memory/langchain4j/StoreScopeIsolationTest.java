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

import com.integrallis.memory.api.model.MemoryMessage;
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
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #577: a store bound to a tenant and subject ({@code defaultScopes("acme", "jordan")}, or a
 * provider built with {@code conversationScoped("acme", "jordan")}) resolved a memory id shaped
 * {@code tenant/subject/session} as that scope, whatever tenant and subject it named, so the store
 * read, overwrote and deleted another tenant's conversation. Every store method is driven with
 * LangChain4j's own message types, and the chat memories with LangChain4j's own {@code
 * MessageWindowChatMemory}. Run on every line of the CI matrix (1.6.0, 1.17.2, 1.23.0).
 */
class StoreScopeIsolationTest {

  /** Another tenant's conversation, which nothing bound to acme/jordan may reach. */
  private static final MemoryScope MALLORY = MemoryScope.of("globex", "mallory").withSession("s1");

  private static final String MALLORY_ID = "globex/mallory/s1";

  /** The store's own tenant and another subject of it: also outside a store bound to jordan. */
  private static final String KIM_ID = "acme/kim/s1";

  private static final MemoryScope JORDAN_S1 = MemoryScope.of("acme", "jordan").withSession("s1");

  private final MemoryStore engine =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(new InMemoryDocumentStore(), engine);

  @AfterEach
  void tearDown() {
    engine.close();
  }

  /** A store built with a constructor, and one taken from a provider: both are bound. */
  static Stream<Named<Function<WorkingMemorySessions, MemoryChatMemoryStore>>> stores() {
    return Stream.of(
        Named.of(
            "constructor",
            s ->
                new MemoryChatMemoryStore(
                    s, MemoryChatMemoryStore.defaultScopes("acme", "jordan"))),
        Named.of(
            "provider",
            s ->
                MemoryChatMemoryProvider.builder()
                    .sessions(s)
                    .conversationScoped("acme", "jordan")
                    .build()
                    .chatMemoryStore()));
  }

  private void seed(MemoryScope scope, String text) {
    var now = Instant.now();
    sessions.append(
        scope,
        MemoryMessage.of(MemoryMessage.Role.USER, text, now),
        now,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
  }

  private List<String> transcript(MemoryScope scope) {
    return sessions.get(scope, Instant.now()).map(s -> s.messages()).orElse(List.of()).stream()
        .map(m -> m.role() + " " + m.content())
        .toList();
  }

  private static List<ChatMessage> overwrite() {
    return List.of(UserMessage.from("overwritten via acme/jordan store"));
  }

  @ParameterizedTest
  @MethodSource("stores")
  void getMessagesRefusesAnotherTenantsConversation(
      Function<WorkingMemorySessions, MemoryChatMemoryStore> bound) {
    seed(MALLORY, "mallory's secret");
    var store = bound.apply(sessions);

    assertThatThrownBy(() -> store.getMessages(MALLORY_ID))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("acme/jordan");
    assertThatThrownBy(() -> store.getMessages(KIM_ID))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @MethodSource("stores")
  void updateMessagesRefusesAnotherTenantsConversation(
      Function<WorkingMemorySessions, MemoryChatMemoryStore> bound) {
    seed(MALLORY, "mallory's secret");
    var store = bound.apply(sessions);

    assertThatThrownBy(() -> store.updateMessages(MALLORY_ID, overwrite()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.updateMessages(KIM_ID, overwrite()))
        .isInstanceOf(IllegalArgumentException.class);

    assertThat(transcript(MALLORY)).containsExactly("USER mallory's secret");
    assertThat(transcript(MemoryScope.of("acme", "kim").withSession("s1"))).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("stores")
  void replaceMessagesRefusesAnotherTenantsConversation(
      Function<WorkingMemorySessions, MemoryChatMemoryStore> bound) {
    seed(MALLORY, "mallory's secret");
    var store = bound.apply(sessions);

    assertThatThrownBy(() -> store.replaceMessages(MALLORY_ID, overwrite()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.replaceMessages(KIM_ID, overwrite()))
        .isInstanceOf(IllegalArgumentException.class);

    assertThat(transcript(MALLORY)).containsExactly("USER mallory's secret");
    // The store's own conversation, named in full, is replaced as the plain id is.
    store.replaceMessages("acme/jordan/s1", List.of(UserMessage.from("mine")));
    assertThat(transcript(JORDAN_S1)).containsExactly("USER mine");
  }

  @ParameterizedTest
  @MethodSource("stores")
  void deleteMessagesRefusesAnotherTenantsConversation(
      Function<WorkingMemorySessions, MemoryChatMemoryStore> bound) {
    seed(MALLORY, "mallory's secret");
    var store = bound.apply(sessions);

    assertThatThrownBy(() -> store.deleteMessages(MALLORY_ID))
        .isInstanceOf(IllegalArgumentException.class);

    assertThat(transcript(MALLORY)).containsExactly("USER mallory's secret");
  }

  @ParameterizedTest
  @MethodSource("stores")
  void theAsynchronousMethodsRefuseAnotherTenantsConversation(
      Function<WorkingMemorySessions, MemoryChatMemoryStore> bound) {
    seed(MALLORY, "mallory's secret");
    var store = bound.apply(sessions);

    assertThatThrownBy(() -> store.getMessagesAsync(MALLORY_ID).get(10, TimeUnit.SECONDS))
        .hasCauseInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> store.updateMessagesAsync(MALLORY_ID, overwrite()).get(10, TimeUnit.SECONDS))
        .hasCauseInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.deleteMessagesAsync(MALLORY_ID).join())
        .isInstanceOf(CompletionException.class)
        .hasCauseInstanceOf(IllegalArgumentException.class);

    assertThat(transcript(MALLORY)).containsExactly("USER mallory's secret");
  }

  @ParameterizedTest
  @MethodSource("stores")
  void langChain4jsOwnChatMemoryCannotReachAnotherTenantsConversation(
      Function<WorkingMemorySessions, MemoryChatMemoryStore> bound) {
    seed(MALLORY, "mallory's secret");
    var memory =
        MessageWindowChatMemory.builder()
            .id(MALLORY_ID)
            .maxMessages(20)
            .chatMemoryStore(bound.apply(sessions))
            .build();

    assertThatThrownBy(memory::messages).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> memory.add(UserMessage.from("overwritten via acme/jordan store")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(memory::clear).isInstanceOf(IllegalArgumentException.class);

    assertThat(transcript(MALLORY)).containsExactly("USER mallory's secret");
  }

  @ParameterizedTest
  @MethodSource("stores")
  void aFullIdNamingTheStoresOwnTenantAndSubjectIsTheSameConversationAsThePlainId(
      Function<WorkingMemorySessions, MemoryChatMemoryStore> bound) {
    var store = bound.apply(sessions);

    store.updateMessages("acme/jordan/s1", List.of(UserMessage.from("q"), AiMessage.from("a")));

    assertThat(transcript(JORDAN_S1)).containsExactly("USER q", "ASSISTANT a");
    assertThat(store.getMessages("s1")).hasSize(2);
    assertThat(store.getMessages("acme/jordan/s1")).hasSize(2);
    store.deleteMessages("acme/jordan/s1");
    assertThat(transcript(JORDAN_S1)).isEmpty();
  }

  @org.junit.jupiter.api.Test
  void aProvidersChatMemoryRefusesAnotherTenantsConversation() {
    seed(MALLORY, "mallory's secret");
    var provider =
        MemoryChatMemoryProvider.builder()
            .sessions(sessions)
            .conversationScoped("acme", "jordan")
            .build();

    assertThatThrownBy(() -> provider.get(MALLORY_ID).messages())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> provider.get(MALLORY_ID).add(UserMessage.from("overwritten via acme/jordan")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> provider.get(MALLORY_ID).clear())
        .isInstanceOf(IllegalArgumentException.class);

    assertThat(transcript(MALLORY)).containsExactly("USER mallory's secret");
    // The store's own conversation, named in full, is the provider's ordinary memory.
    provider.get("acme/jordan/s1").add(UserMessage.from("mine"));
    assertThat(transcript(JORDAN_S1)).containsExactly("USER mine");
  }
}
