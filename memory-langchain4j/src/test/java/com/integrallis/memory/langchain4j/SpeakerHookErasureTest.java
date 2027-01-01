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
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #460 follow-up: every LangChain4j path that stores a user turn stamps it with its speaker when
 * the application configured one, so author-scoped erasure of that speaker succeeds on the
 * partition and removes only that speaker's turns. The speaker comes from the configured hook, or
 * the scope subject under the single-person declaration; never from the message. With neither, no
 * path stamps, and author erasure refuses.
 */
class SpeakerHookErasureTest {

  private static final MemoryScope CHANNEL = MemoryScope.of("acme", "ch-launch");
  private static final MemoryScope SESSION = CHANNEL.withSession("chat-1");
  private static final Principal OWNER = Principal.user("ch-launch", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);
  private static final String DANA = "Dana's badge is Quillmarsh562.";
  private static final String TOM = "Tom booked Brackenford217.";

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
  private final MemoryChatMemoryStore.ConversationScope scopes =
      MemoryChatMemoryStore.defaultScopes("acme", "ch-launch");

  /** Who the application says is speaking now: how a channel bot knows each message's author. */
  private final AtomicReference<String> speaking = new AtomicReference<>();

  private final BiFunction<Object, UserMessage, Principal> hook =
      (memoryId, message) -> Principal.user(speaking.get(), "acme");

  @AfterEach
  void tearDown() {
    memory.close();
  }

  enum Path {
    /** {@code MessageWindowChatMemory} on a store without a provider: replaceMessages. */
    STORE_WINDOW,
    /** {@link MemoryChatMemoryStore#replaceMessages}, without a provider. */
    STORE_REPLACE,
    /** A provider's store, saves computed from reads: saveWindowChange. */
    PROVIDER_STORE_WINDOW_CHANGE,
    /** A provider's store, a window no read handed out: extendWindow. */
    PROVIDER_STORE_EXTEND,
    /** A provider's store, explicit replaceMessages. */
    PROVIDER_STORE_REPLACE,
    /** A provider's chat memory: appendTurn. */
    PROVIDER_CHAT_MEMORY,
    /** A provider's chat memory, a set replacing a shown message: update (insertAfter). */
    PROVIDER_CHAT_MEMORY_SET
  }

  /** The paths run with no speaker configured at all. */
  private boolean unconfigured;

  private MemoryChatMemoryProvider provider() {
    var builder =
        MemoryChatMemoryProvider.builder()
            .sessions(memory.sessions())
            .scopes(scopes)
            .clock(CLOCK)
            .executor(Runnable::run);
    return (unconfigured ? builder : builder.speaker(hook)).build();
  }

  private MemoryChatMemoryStore store() {
    return unconfigured
        ? new MemoryChatMemoryStore(memory.sessions(), scopes, CLOCK, Runnable::run)
        : new MemoryChatMemoryStore(
            memory.sessions(), scopes, CLOCK, Runnable::run, Trust.REPORTED, hook);
  }

  /** Dana then Tom each say one thing through {@code path}. */
  private void converse(Path path) {
    switch (path) {
      case STORE_WINDOW -> {
        var chat =
            MessageWindowChatMemory.builder()
                .id("chat-1")
                .maxMessages(20)
                .chatMemoryStore(store())
                .build();
        speaking.set("dana");
        chat.add(UserMessage.from(DANA));
        speaking.set("tom");
        chat.add(UserMessage.from(TOM));
      }
      case STORE_REPLACE -> {
        var store = store();
        speaking.set("dana");
        store.replaceMessages("chat-1", List.of(UserMessage.from(DANA)));
        speaking.set("tom");
        store.replaceMessages("chat-1", List.of(UserMessage.from(DANA), UserMessage.from(TOM)));
      }
      case PROVIDER_STORE_WINDOW_CHANGE -> {
        var store = provider().chatMemoryStore();
        speaking.set("dana");
        store.updateMessages("chat-1", List.of(UserMessage.from(DANA)));
        speaking.set("tom");
        var window = new ArrayList<ChatMessage>(store.getMessages("chat-1"));
        window.add(UserMessage.from(TOM));
        store.updateMessages("chat-1", window);
      }
      case PROVIDER_STORE_EXTEND -> {
        var store = provider().chatMemoryStore();
        speaking.set("dana");
        store.updateMessages("chat-1", List.of(UserMessage.from(DANA)));
        speaking.set("tom");
        store.updateMessages("chat-1", List.of(UserMessage.from(DANA), UserMessage.from(TOM)));
      }
      case PROVIDER_STORE_REPLACE -> {
        var store = provider().chatMemoryStore();
        speaking.set("dana");
        store.replaceMessages("chat-1", List.of(UserMessage.from(DANA)));
        speaking.set("tom");
        store.replaceMessages("chat-1", List.of(UserMessage.from(DANA), UserMessage.from(TOM)));
      }
      case PROVIDER_CHAT_MEMORY -> {
        var chat = provider().get("chat-1");
        speaking.set("dana");
        chat.add(UserMessage.from(DANA));
        speaking.set("tom");
        chat.add(UserMessage.from(TOM));
      }
      case PROVIDER_CHAT_MEMORY_SET -> {
        var chat = (MemoryChatMemory) provider().get("chat-1");
        speaking.set("tom");
        chat.add(UserMessage.from("placeholder"));
        chat.add(AiMessage.from("Hi."));
        var shown = chat.messages();
        speaking.set("dana");
        chat.set(List.of(UserMessage.from(DANA), shown.get(1)));
        speaking.set("tom");
        chat.add(UserMessage.from(TOM));
      }
      default -> throw new AssertionError(path);
    }
  }

  private List<String> transcript() {
    return memory.sessions().get(SESSION, T0).orElseThrow().messages().stream()
        .map(MemoryMessage::content)
        .toList();
  }

  @ParameterizedTest
  @EnumSource(Path.class)
  void eachWritePathStampsItsSpeakerAndAuthorErasureRemovesOnlyThem(Path path) {
    converse(path);
    assertThat(transcript()).contains(DANA, TOM);
    var danaTurns =
        memory.sessions().get(SESSION, T0).orElseThrow().messages().stream()
            .filter(turn -> turn.content().equals(DANA))
            .map(MemoryMessage::turnId)
            .toList();
    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana"))
        .extracting(turn -> turn.turnId())
        .containsExactlyInAnyOrderElementsOf(danaTurns);

    memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard-" + path);
    assertThat(transcript()).doesNotContain(DANA).contains(TOM);
  }

  /**
   * Without a hook or the single-person declaration a user turn is not stamped, whatever the
   * message says of itself, and author erasure refuses the partition, on every write path.
   */
  @ParameterizedTest
  @EnumSource(Path.class)
  void withoutASpeakerNothingIsStampedAndErasureRefuses(Path path) {
    unconfigured = true;
    converse(path);
    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana")).isEmpty();
    assertThat(memory.sessions().authoredTurns(CHANNEL, "ch-launch")).isEmpty();
    assertThatThrownBy(
            () -> memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("no author stamp");
    assertThat(transcript()).contains(DANA, TOM);
  }

  /** A message's own name never sets the stamp: only the configured hook does. */
  @Test
  void aMessagesOwnNameNeverSetsTheStamp() {
    speaking.set("tom");
    store().updateMessages("chat-1", List.of(UserMessage.from("dana", DANA)));
    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana")).isEmpty();
    assertThat(memory.sessions().authoredTurns(CHANNEL, "tom")).hasSize(1);
  }

  /** The single-person declaration stamps the subject on the store and the provider alike. */
  @Test
  void theSinglePersonDeclarationStampsTheSubject() {
    new MemoryChatMemoryStore(
            memory.sessions(),
            scopes,
            CLOCK,
            Runnable::run,
            Trust.REPORTED,
            MemoryChatMemoryStore.speakerIsScopeSubject(scopes))
        .updateMessages("chat-1", List.of(UserMessage.from(DANA)));
    MemoryChatMemoryProvider.builder()
        .sessions(memory.sessions())
        .scopes(scopes)
        .clock(CLOCK)
        .executor(Runnable::run)
        .speakerIsScopeSubject()
        .build()
        .get("chat-1")
        .add(UserMessage.from(TOM));
    assertThat(memory.sessions().authoredTurns(CHANNEL, "ch-launch")).hasSize(2);
    memory.eraseRecords(OWNER, CHANNEL, "ch-launch", Optional.empty(), "offboard");
    assertThat(transcript()).doesNotContain(DANA, TOM);
  }

  /**
   * #843 re-review probe: a provider-store window that does not continue what is stored (another
   * writer appended a turn its read never saw) is appended whole, re-storing Dana's earlier turn
   * while Tom is the speaker. The re-stored copy is left unstamped, not stamped as Tom's, so
   * erasing Dana refuses instead of certifying her words gone while the copy keeps them.
   */
  @Test
  void aReStoredEarlierTurnIsNotStampedWithTheCurrentSpeaker() {
    var store = provider().chatMemoryStore();
    speaking.set("dana");
    store.updateMessages("chat-1", List.of(UserMessage.from(DANA)));
    memory
        .sessions()
        .append(
            SESSION,
            MemoryMessage.of(MemoryMessage.Role.ASSISTANT, "out-of-band note", T0),
            T0,
            Trust.REPORTED);
    speaking.set("tom");
    store.updateMessages("chat-1", List.of(UserMessage.from(DANA), UserMessage.from(TOM)));

    assertThat(transcript().stream().filter(DANA::equals)).hasSize(2);
    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana")).hasSize(1);
    assertThat(memory.sessions().authoredTurns(CHANNEL, "tom")).hasSize(1);
    assertThatThrownBy(
            () -> memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("no author stamp");
    assertThat(transcript().stream().filter(DANA::equals)).hasSize(2);
  }

  /**
   * #843 rr4: a person who says the same thing twice ("yes") has both turns stamped, through the
   * store's window and the provider store's window alike, and erasing them succeeds.
   */
  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void repeatedWordsAreStampedEachTime(boolean providerStore) {
    var chat =
        MessageWindowChatMemory.builder()
            .id("chat-1")
            .maxMessages(20)
            .chatMemoryStore(providerStore ? provider().chatMemoryStore() : store())
            .build();
    speaking.set("dana");
    chat.add(UserMessage.from("yes"));
    chat.add(AiMessage.from("Booked."));
    chat.add(UserMessage.from("yes"));
    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana")).hasSize(2);
    memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard");
    assertThat(transcript()).doesNotContain("yes");
  }

  /** #843 rr4: a set repeating a shown message's words never throws to the application. */
  @Test
  void aSetRepeatingShownWordsDoesNotThrow() {
    var chat = (MemoryChatMemory) provider().get("chat-1");
    speaking.set("dana");
    chat.add(UserMessage.from("yes"));
    chat.add(AiMessage.from("Hi."));
    var shown = chat.messages();
    chat.set(List.of(UserMessage.from("yes"), shown.get(1)));
    chat.set(List.of(UserMessage.from("Hi."), shown.get(1)));
    chat.add(UserMessage.from("yes"));
    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana")).isNotEmpty();
    memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard");
    assertThat(transcript()).doesNotContain("yes");
  }

  private static final com.integrallis.memory.api.model.MemoryMessage.Role USER =
      com.integrallis.memory.api.model.MemoryMessage.Role.USER;

  private long stampedBy(String speaker, String text) {
    var session = memory.sessions().get(SESSION, T0).orElseThrow();
    var stamp = com.integrallis.memory.core.WorkingMemorySessions.TURN_AUTHOR_PREFIX + "author.";
    return session.messages().stream()
        .filter(turn -> turn.role() == USER && turn.content().equals(text))
        .filter(turn -> speaker.equals(session.data().get(stamp + turn.turnId())))
        .count();
  }

  /**
   * #843 rr5: Dana's turn failed (or was hidden), so the framework's window never shows it, and a
   * window from Tom re-sending her words passes the continuation check vacuously. The re-sent copy
   * is left unstamped, not stamped as Tom's, and erasing Dana refuses.
   */
  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void aReSentFailedOrHiddenTurnIsNotStampedWithTheCurrentSpeaker(boolean hidden) {
    var store = provider().chatMemoryStore();
    speaking.set("dana");
    store.updateMessages("chat-1", List.of(UserMessage.from(DANA)));
    var turn = memory.sessions().get(SESSION, T0).orElseThrow().messages().getFirst();
    if (hidden) {
      memory.sessions().hideTurns(SESSION, List.of(turn), false, T0);
    } else {
      memory.sessions().markTurnFailed(SESSION, turn, T0);
    }
    speaking.set("tom");
    store.updateMessages("chat-1", List.of(UserMessage.from(DANA), UserMessage.from(TOM)));

    assertThat(stampedBy("tom", DANA)).isZero();
    assertThat(stampedBy("dana", DANA)).isEqualTo(1);
    assertThat(stampedBy("tom", TOM)).isEqualTo(1);
    assertThatThrownBy(
            () -> memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("no author stamp");
  }

  /**
   * #843 rr6: a window appended whole stamps only its tail after the last turn it shares with what
   * is stored. Here it re-sends one stored "yes" and repeats it: the repeat is not after the last
   * shared turn (it is one), so neither copy is stamped as Tom's, and Dana keeps hers.
   */
  @Test
  void aFallbackWindowStampsOnlyItsTailAfterTheLastSharedTurn() {
    var store = provider().chatMemoryStore();
    speaking.set("dana");
    store.updateMessages("chat-1", List.of(UserMessage.from("yes")));
    memory
        .sessions()
        .append(
            SESSION,
            MemoryMessage.of(MemoryMessage.Role.ASSISTANT, "out-of-band note", T0),
            T0,
            Trust.REPORTED);
    speaking.set("tom");
    store.updateMessages(
        "chat-1", List.of(UserMessage.from("yes"), UserMessage.from("yes"), UserMessage.from(TOM)));
    assertThat(stampedBy("dana", "yes")).isEqualTo(1);
    assertThat(stampedBy("tom", "yes")).isZero();
    assertThat(stampedBy("tom", TOM)).isEqualTo(1);
  }

  /**
   * #843 rr6: a window that neither continues what is stored nor shares any turn with it cannot be
   * told apart from a re-send of erased words, so none of it is stamped.
   */
  @Test
  void aFallbackWindowSharingNoTurnStampsNothing() {
    memory
        .sessions()
        .append(
            SESSION,
            MemoryMessage.of(MemoryMessage.Role.ASSISTANT, "out-of-band note", T0),
            T0,
            Trust.REPORTED);
    speaking.set("tom");
    provider().chatMemoryStore().updateMessages("chat-1", List.of(UserMessage.from(TOM)));
    assertThat(transcript()).contains(TOM);
    assertThat(stampedBy("tom", TOM)).isZero();
  }

  /**
   * #843 rr5, continuing window: a stored failed "yes" is matched as a multiset, so a window that
   * re-sends it once and says it once more stamps only the second as Tom's.
   */
  @Test
  void aContinuingWindowCountsReSentFailedCopies() {
    var store = provider().chatMemoryStore();
    speaking.set("dana");
    store.updateMessages("chat-1", List.of(UserMessage.from("yes")));
    var turn = memory.sessions().get(SESSION, T0).orElseThrow().messages().getFirst();
    memory.sessions().markTurnFailed(SESSION, turn, T0);
    speaking.set("tom");
    store.updateMessages("chat-1", List.of(UserMessage.from("yes"), UserMessage.from("yes")));
    assertThat(stampedBy("dana", "yes")).isEqualTo(1);
    assertThat(stampedBy("tom", "yes")).isEqualTo(1);
  }

  /** A clock that moves on a second each time it is read, as a live system's would. */
  private static final class Ticking extends Clock {
    private final java.util.concurrent.atomic.AtomicLong seconds =
        new java.util.concurrent.atomic.AtomicLong();

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return T0.plusSeconds(seconds.incrementAndGet());
    }
  }

  /**
   * #843 rr6 probe: after Dana is erased, the application's held window re-sends her words with
   * Tom's. Her words are no longer stored anywhere, so only the window's tail after the last turn
   * it shares with the transcript is stamped as Tom's; her re-sent words stay unstamped and a
   * second erasure of Dana refuses rather than certify them gone, nor can erasing Tom take them.
   */
  @Test
  void anErasedTurnReSentByAHeldWindowIsNotStampedAsTheCurrentSpeaker() {
    var clock = new Ticking();
    try (var live =
        Memory.builder().embedder(EMBEDDER).clock(clock).purgeScheduling(false).build()) {
      var store =
          MemoryChatMemoryProvider.builder()
              .sessions(live.sessions())
              .scopes(scopes)
              .clock(clock)
              .executor(Runnable::run)
              .speaker(hook)
              .build()
              .chatMemoryStore();
      speaking.set("dana");
      store.updateMessages("chat-1", List.of(UserMessage.from(DANA)));
      speaking.set("tom");
      store.updateMessages("chat-1", List.of(UserMessage.from(DANA), UserMessage.from("Tom T1")));
      live.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "first");
      store.updateMessages(
          "chat-1",
          List.of(UserMessage.from(DANA), UserMessage.from("Tom T1"), UserMessage.from("Tom T2")));

      var session = live.sessions().get(SESSION, clock.instant()).orElseThrow();
      var stamp = com.integrallis.memory.core.WorkingMemorySessions.TURN_AUTHOR_PREFIX + "author.";
      var resent = session.messages().stream().filter(turn -> turn.content().equals(DANA)).toList();
      assertThat(resent).hasSize(1);
      assertThat(session.data()).doesNotContainKey(stamp + resent.getFirst().turnId());
      assertThatThrownBy(
              () -> live.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "second"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("no author stamp");
      assertThatThrownBy(() -> live.eraseRecords(OWNER, CHANNEL, "tom", Optional.empty(), "tom"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("no author stamp");
    }
  }

  private MemoryChatMemoryStore liveStore(Memory live, Clock clock) {
    return MemoryChatMemoryProvider.builder()
        .sessions(live.sessions())
        .scopes(scopes)
        .clock(clock)
        .executor(Runnable::run)
        .speaker(hook)
        .build()
        .chatMemoryStore();
  }

  private static String stampOf(Memory live, Clock clock, String text) {
    var session = live.sessions().get(SESSION, clock.instant()).orElseThrow();
    var stamp = com.integrallis.memory.core.WorkingMemorySessions.TURN_AUTHOR_PREFIX + "author.";
    return session.messages().stream()
        .filter(turn -> turn.content().equals(text))
        .map(turn -> session.data().get(stamp + turn.turnId()))
        .findFirst()
        .orElse("absent");
  }

  /**
   * #843 rr7, a documented limit pinned as it is. An application that keeps its own copy of the
   * history and re-saves it after an erasure (here [T1, D1, T2] through {@code updateMessages})
   * re-sends the erased D1 in a window that continues what is stored, so D1 is stamped as the
   * speaker now configured. Erased words are not fingerprinted (owner decision); an application
   * holding its own history must drop erased turns from it.
   */
  @Test
  void anApplicationReSavingItsOwnHistoryAfterErasureReStampsTheErasedTurnDocumentedLimit() {
    var clock = new Ticking();
    try (var live =
        Memory.builder().embedder(EMBEDDER).clock(clock).purgeScheduling(false).build()) {
      var store = liveStore(live, clock);
      speaking.set("tom");
      store.updateMessages("chat-1", List.of(UserMessage.from("Tom T1")));
      speaking.set("dana");
      store.updateMessages("chat-1", List.of(UserMessage.from("Tom T1"), UserMessage.from(DANA)));
      live.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "first");
      assertThat(stampOf(live, clock, DANA)).isEqualTo("absent");
      speaking.set("tom");
      store.updateMessages(
          "chat-1",
          List.of(UserMessage.from("Tom T1"), UserMessage.from(DANA), UserMessage.from("Tom T2")));
      assertThat(stampOf(live, clock, DANA)).isEqualTo("tom");
    }
  }

  /**
   * #843 rr7: LangChain4j's own window memory does not re-send an erased turn: after Dana's erasure
   * it reads the stored transcript and saves its window from that, so her words are gone.
   */
  @Test
  void aFrameworkWindowMemoryDoesNotReSendAnErasedTurn() {
    var clock = new Ticking();
    try (var live =
        Memory.builder().embedder(EMBEDDER).clock(clock).purgeScheduling(false).build()) {
      var chat =
          MessageWindowChatMemory.builder()
              .id("chat-1")
              .maxMessages(20)
              .chatMemoryStore(liveStore(live, clock))
              .build();
      speaking.set("tom");
      chat.add(UserMessage.from("Tom T1"));
      speaking.set("dana");
      chat.add(UserMessage.from(DANA));
      live.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "first");
      speaking.set("tom");
      chat.add(UserMessage.from("Tom T2"));
      assertThat(stampOf(live, clock, DANA)).isEqualTo("absent");
      assertThat(stampOf(live, clock, "Tom T2")).isEqualTo("tom");
    }
  }

  /** A turn whose secret is redacted on write keeps the speaker its original message named. */
  @Test
  void aRedactedTurnIsStillStamped() {
    var secret = "Dana's key AKIA" + "QX4M2N7RT5Y3W8ZB is in the vault.";
    speaking.set("dana");
    store().updateMessages("chat-1", List.of(UserMessage.from(secret)));
    assertThat(transcript()).noneMatch(text -> text.contains("QX4M2N7RT5Y3W8ZB"));
    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana")).hasSize(1);
  }

  /**
   * A capture listener built on a provider takes the provider's speaker for the turns it writes
   * itself: here an AI Service that keeps no chat memory, so the memory never sees the question.
   */
  @Test
  void aListenerOnAProviderStampsWithTheProvidersSpeaker() {
    var provider = provider();
    var capture =
        ConversationCaptureListener.builder()
            .chatMemory(provider)
            .clock(CLOCK)
            .executor(Runnable::run)
            .build();
    var assistant =
        dev.langchain4j.service.AiServices.builder(Stateless.class)
            .chatModel(new Answering())
            .registerListeners(capture.listeners())
            .build();
    speaking.set("dana");
    assistant.chat(DANA);
    var captured = CHANNEL.withSession("default");
    assertThat(memory.sessions().get(captured, T0).orElseThrow().messages())
        .extracting(MemoryMessage::content)
        .contains(DANA);
    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana")).hasSize(1);
  }

  /** An AI Service that keeps no chat memory: the provider's memory never sees its questions. */
  interface Stateless {
    String chat(@dev.langchain4j.service.UserMessage String text);
  }

  private static final class Answering implements dev.langchain4j.model.chat.ChatModel {
    @Override
    public dev.langchain4j.model.chat.response.ChatResponse doChat(
        dev.langchain4j.model.chat.request.ChatRequest request) {
      return dev.langchain4j.model.chat.response.ChatResponse.builder()
          .aiMessage(AiMessage.from("Noted."))
          .build();
    }
  }

  @Test
  void aProviderGivenAHookAndTheDeclarationIsRefused() {
    assertThatThrownBy(
            () ->
                MemoryChatMemoryProvider.builder()
                    .sessions(memory.sessions())
                    .scopes(scopes)
                    .speaker(hook)
                    .speakerIsScopeSubject()
                    .build())
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void aSpeakerOfAnotherTenantIsRefusedAndNothingIsStored() {
    var store =
        new MemoryChatMemoryStore(
            memory.sessions(),
            scopes,
            CLOCK,
            Runnable::run,
            Trust.REPORTED,
            (memoryId, message) -> Principal.user("dana", "globex"));
    assertThatThrownBy(() -> store.updateMessages("chat-1", List.of(UserMessage.from(DANA))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("globex");
    assertThat(memory.sessions().get(SESSION, T0)).isEmpty();
  }
}
