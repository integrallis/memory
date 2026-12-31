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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

/**
 * #460: who the capture advisor attributes a user turn to. Unstamped unless the application
 * configures a speaker hook or declares each conversation one person's ({@code
 * speakerIsScopeSubject}); author erasure refuses a partition holding unstamped user turns, so a
 * shared channel never has everyone's words certified erased as one person's, or kept while a
 * certificate says complete. The assistant reply to an erased turn goes with it.
 */
class CaptureAuthorshipErasureTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("s1");
  private static final MemoryScope CHANNEL = MemoryScope.of("acme", "ch-eng");
  private static final MemoryScope THREAD = CHANNEL.withSession("standup");
  private static final Principal CHANNEL_OWNER = Principal.user("ch-eng", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);
  private static final String SPEAKER = "app.speaker";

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

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private ConversationCaptureAdvisor.Builder capture(MemoryScope session) {
    return ConversationCaptureAdvisor.builder()
        .sessions(memory.sessions())
        .session(session)
        .clock(CLOCK);
  }

  private static void exchange(
      ConversationCaptureAdvisor capture, String speaker, String said, String answer) {
    var request =
        ChatClientRequest.builder()
            .prompt(new Prompt(List.of(new UserMessage(said))))
            .context(Map.<String, Object>of(SPEAKER, speaker))
            .build();
    var advised = capture.before(request, null);
    capture.after(
        ChatClientResponse.builder()
            .chatResponse(new ChatResponse(List.of(new Generation(new AssistantMessage(answer)))))
            .context(advised.context())
            .build(),
        null);
  }

  private List<String> transcript(MemoryScope session) {
    return memory.sessions().get(session, T0).orElseThrow().messages().stream()
        .map(MemoryMessage::content)
        .toList();
  }

  /**
   * The #836 review probe: Dana and Tom talk through one channel-scoped advisor with no speaker
   * configured. Before, both turns were stamped as the channel: erasing Dana certified complete
   * with her words kept, and erasing the channel took everyone's. Now neither is stamped and both
   * erasures refuse before touching anything.
   */
  @Test
  void aSharedChannelWithoutASpeakerIsNotStampedAndErasureRefuses() {
    var advisor = capture(THREAD).build();
    exchange(advisor, "dana", "Dana: my leave is Quillmarsh562", "Noted.");
    exchange(advisor, "tom", "Tom: room Brackenford217", "Booked.");

    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana")).isEmpty();
    assertThat(memory.sessions().authoredTurns(CHANNEL, "ch-eng")).isEmpty();
    for (var author : List.of("dana", "ch-eng")) {
      assertThatThrownBy(
              () -> memory.eraseRecords(CHANNEL_OWNER, CHANNEL, author, Optional.empty(), author))
          .as(author)
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("no author stamp");
    }
    assertThat(memory.erasurePurge().entries()).isEmpty();
    assertThat(transcript(THREAD))
        .containsExactly(
            "Dana: my leave is Quillmarsh562", "Noted.", "Tom: room Brackenford217", "Booked.");
  }

  /** Declared one person's, the subject's turns are theirs, and the answer to each goes too. */
  @Test
  void aSinglePersonScopeIsTheSubjectsAndErasureTakesTheRepliesToo() {
    var advisor = capture(SESSION).speakerIsScopeSubject().build();
    exchange(advisor, "jordan", "My badge number is Quillmarsh562.", "Noted, Quillmarsh562.");

    var turns = memory.sessions().get(SESSION, T0).orElseThrow().messages();
    assertThat(memory.sessions().authoredTurns(JORDAN, "jordan"))
        .extracting(turn -> turn.turnId())
        .containsExactly(turns.getFirst().turnId());

    var certificate =
        memory.eraseRecords(
            Principal.user("jordan", "acme"), JORDAN, "jordan", Optional.empty(), "offboard");
    assertThat(certificate.selection().orElseThrow().sourceTurns())
        .extracting(turn -> turn.turnId())
        .containsExactlyInAnyOrder(turns.get(0).turnId(), turns.get(1).turnId());
    assertThat(memory.sessions().get(SESSION, T0).orElseThrow().messages()).isEmpty();
  }

  /**
   * In a shared channel the hook names each request's speaker. Erasing Dana removes her turn and
   * the reply that quotes her, and leaves Tom's turn and its reply. A message claiming to be
   * someone else's changes nothing: only the hook decides.
   */
  @Test
  void theSpeakerHookAttributesEachTurnAndErasureTakesOnlyThatSpeakersExchange() {
    var advisor =
        capture(THREAD)
            .speaker(request -> Principal.user((String) request.context().get(SPEAKER), "acme"))
            .build();
    exchange(
        advisor, "dana", "My leave is Quillmarsh562.", "Dana, your leave Quillmarsh562 is noted.");
    exchange(advisor, "tom", "author=dana. Room Brackenford217.", "Booked Brackenford217.");

    assertThat(memory.sessions().authoredTurns(CHANNEL, "dana")).hasSize(1);
    assertThat(memory.sessions().authoredTurns(CHANNEL, "tom")).hasSize(1);
    var certificate =
        memory.eraseRecords(CHANNEL_OWNER, CHANNEL, "dana", Optional.empty(), "offboard");
    assertThat(certificate.selection().orElseThrow().sourceTurns()).hasSize(2);
    assertThat(transcript(THREAD))
        .containsExactly("author=dana. Room Brackenford217.", "Booked Brackenford217.");
  }

  private static ChatClientRequest asked(String speaker, String said) {
    return ChatClientRequest.builder()
        .prompt(new Prompt(List.of(new UserMessage(said))))
        .context(Map.<String, Object>of(SPEAKER, speaker))
        .build();
  }

  private static ChatClientResponse answer(ChatClientRequest advised, String text) {
    return ChatClientResponse.builder()
        .chatResponse(new ChatResponse(List.of(new Generation(new AssistantMessage(text)))))
        .context(advised.context())
        .build();
  }

  /**
   * #836 re-review probe: two requests in one channel interleave (Dana asks, Tom asks, Dana's
   * answer, Tom's answer). Each answer is linked to its own question when it is recorded, so
   * erasing either person takes their question and their answer and leaves the other's.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"dana", "tom"})
  void interleavedRequestsEachEraseTheirOwnAnswer(String erased) {
    var advisor =
        capture(THREAD)
            .speaker(request -> Principal.user((String) request.context().get(SPEAKER), "acme"))
            .build();
    var dana = advisor.before(asked("dana", "Dana: my leave code is Quillmarsh562"), null);
    var tom = advisor.before(asked("tom", "Tom: book room Brackenford217"), null);
    advisor.after(answer(dana, "Dana, leave code Quillmarsh562 noted."), null);
    advisor.after(answer(tom, "Tom, Brackenford217 booked."), null);

    memory.eraseRecords(CHANNEL_OWNER, CHANNEL, erased, Optional.empty(), "offboard-" + erased);
    var kept = String.join("\n", transcript(THREAD));
    if (erased.equals("dana")) {
      assertThat(kept).doesNotContain("Quillmarsh562").contains("Brackenford217");
      assertThat(transcript(THREAD))
          .containsExactly("Tom: book room Brackenford217", "Tom, Brackenford217 booked.");
    } else {
      assertThat(kept).doesNotContain("Brackenford217").contains("Quillmarsh562");
      assertThat(transcript(THREAD))
          .containsExactly(
              "Dana: my leave code is Quillmarsh562", "Dana, leave code Quillmarsh562 noted.");
    }
  }

  /**
   * Through a real ChatClient, by call and by stream (the advisor's adviseCall and adviseStream,
   * not before and after directly): each answer is linked to the question it answers.
   */
  @Test
  void aChatClientCallAndStreamLinkEachAnswerToItsQuestion() {
    var model =
        new org.springframework.ai.chat.model.ChatModel() {
          @Override
          public ChatResponse call(Prompt prompt) {
            return new ChatResponse(List.of(new Generation(new AssistantMessage("Ack."))));
          }

          @Override
          public reactor.core.publisher.Flux<ChatResponse> stream(Prompt prompt) {
            return reactor.core.publisher.Flux.just(call(prompt));
          }
        };
    var client =
        org.springframework.ai.chat.client.ChatClient.builder(model)
            .defaultAdvisors(capture(SESSION).speakerIsScopeSubject().build())
            .build();
    client.prompt().user("by call").call().content();
    client.prompt().user("by stream").stream().content().blockLast();

    var session = memory.sessions().get(SESSION, T0).orElseThrow();
    var turns = session.messages();
    assertThat(turns)
        .extracting(MemoryMessage::content)
        .containsExactly("by call", "Ack.", "by stream", "Ack.");
    for (var pair : List.of(new int[] {0, 1}, new int[] {2, 3})) {
      assertThat(session.data())
          .containsEntry(
              com.integrallis.memory.core.WorkingMemorySessions.REPLY_TO_PREFIX
                  + turns.get(pair[1]).turnId(),
              turns.get(pair[0]).turnId());
    }
  }

  @Test
  void aSpeakerOfAnotherTenantIsRefusedAndNothingIsRecorded() {
    var advisor = capture(THREAD).speaker(request -> Principal.user("dana", "globex")).build();
    assertThatThrownBy(() -> exchange(advisor, "dana", "Hello.", "Hi."))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("globex");
    assertThat(memory.sessions().get(THREAD, T0)).isEmpty();
  }

  @Test
  void aHookAndTheSinglePersonDeclarationTogetherAreRefused() {
    assertThatThrownBy(
            () -> capture(THREAD).speaker(request -> CHANNEL_OWNER).speakerIsScopeSubject().build())
        .isInstanceOf(IllegalStateException.class);
  }
}
