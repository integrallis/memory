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
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #460: an attachment (a large message part kept out of the session document) is linked to the turn
 * it was put for, so author erasure deletes it once every turn linked to it is erased and keeps it
 * while another speaker's turn still links it. An attachment put with no turn (an older build's, or
 * a caller's) has no provenance, and the erasure keeps refusing the partition.
 */
class AttachmentErasureTest {

  private static final MemoryScope CHANNEL = MemoryScope.of("acme", "ch-launch");
  private static final MemoryScope SESSION = CHANNEL.withSession("chat-1");
  private static final Principal OWNER = Principal.user("ch-launch", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

  /** Larger than the inline limit, so each is kept as an attachment. */
  private static final String DANA_IMAGE = image(1);

  private static final String TOM_IMAGE = image(2);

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

  private final InMemoryDocumentStore documents = new InMemoryDocumentStore();
  private final Memory memory =
      Memory.builder()
          .embedder(EMBEDDER)
          .clock(CLOCK)
          .sessionStore(documents)
          .purgeScheduling(false)
          .build();
  private final AtomicReference<String> speaking = new AtomicReference<>();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private static String image(int fill) {
    var bytes = new byte[ContentParts.INLINE_LIMIT];
    java.util.Arrays.fill(bytes, (byte) fill);
    return java.util.Base64.getEncoder().encodeToString(bytes);
  }

  private MemoryChatMemory chat() {
    return (MemoryChatMemory)
        MemoryChatMemoryProvider.builder()
            .sessions(memory.sessions())
            .scopes(MemoryChatMemoryStore.defaultScopes("acme", "ch-launch"))
            .clock(CLOCK)
            .executor(Runnable::run)
            .speaker((memoryId, message) -> Principal.user(speaking.get(), "acme"))
            .build()
            .get("chat-1");
  }

  private static UserMessage showing(String words, String image) {
    return UserMessage.from(TextContent.from(words), ImageContent.from(image, "image/png"));
  }

  private boolean kept(String image) {
    return memory
        .sessions()
        .attachment(SESSION, WorkingMemorySessions.attachmentId(image))
        .isPresent();
  }

  private boolean stored(String image) {
    var id = WorkingMemorySessions.attachmentId(image);
    return documents.keysWithPrefix("").stream()
        .anyMatch(key -> key.startsWith("wm-attachment") && key.endsWith(id));
  }

  enum Path {
    /** {@link MemoryChatMemory#add}: appendTurn. */
    ADD,
    /** {@link MemoryChatMemory#set} replacing a shown message: update (insertAfter). */
    SET
  }

  private void converse(Path path, String danaImage, String tomImage) {
    var chat = chat();
    if (path == Path.SET) {
      speaking.set("tom");
      chat.add(UserMessage.from("placeholder"));
      chat.add(AiMessage.from("Hi."));
      var shown = chat.messages();
      speaking.set("dana");
      chat.set(List.<ChatMessage>of(showing("Dana's badge photo.", danaImage), shown.get(1)));
    } else {
      speaking.set("dana");
      chat.add(showing("Dana's badge photo.", danaImage));
    }
    speaking.set("tom");
    chat.add(showing("Tom's desk photo.", tomImage));
  }

  @ParameterizedTest
  @EnumSource(Path.class)
  void anAttachmentGoesWithTheLastTurnLinkedToIt(Path path) {
    converse(path, DANA_IMAGE, TOM_IMAGE);
    assertThat(stored(DANA_IMAGE)).isTrue();
    assertThat(stored(TOM_IMAGE)).isTrue();

    memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard-" + path);

    assertThat(stored(DANA_IMAGE)).isFalse();
    assertThat(kept(DANA_IMAGE)).isFalse();
    assertThat(stored(TOM_IMAGE)).isTrue();
    assertThat(kept(TOM_IMAGE)).isTrue();
    // Tom's turn still rebuilds with its image.
    var rebuilt = chat().messages();
    assertThat(rebuilt)
        .anySatisfy(
            message ->
                assertThat(message)
                    .isInstanceOfSatisfying(
                        UserMessage.class,
                        user ->
                            assertThat(user.contents())
                                .anySatisfy(
                                    part ->
                                        assertThat(part)
                                            .isInstanceOfSatisfying(
                                                ImageContent.class,
                                                image ->
                                                    assertThat(image.image().base64Data())
                                                        .isEqualTo(TOM_IMAGE)))));
  }

  @ParameterizedTest
  @EnumSource(Path.class)
  void anAttachmentAnotherSpeakersTurnStillLinksStays(Path path) {
    converse(path, DANA_IMAGE, DANA_IMAGE);

    memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard-" + path);

    assertThat(stored(DANA_IMAGE)).isTrue();
    assertThat(kept(DANA_IMAGE)).isTrue();

    memory.eraseRecords(OWNER, CHANNEL, "tom", Optional.empty(), "offboard-tom-" + path);

    assertThat(stored(DANA_IMAGE)).isFalse();
    assertThat(kept(DANA_IMAGE)).isFalse();
  }

  /**
   * The later speaker's put adds a link and keeps the earlier one: erasing Tom first keeps it. (On
   * the set path Tom's placeholder question is followed by Dana's turn, so whose answer "Hi." is
   * cannot be told and erasing Tom refuses; the add path shows the link merge.)
   */
  @Test
  void aSharedAttachmentStaysWhicheverSpeakerIsErasedFirst() {
    converse(Path.ADD, DANA_IMAGE, DANA_IMAGE);

    memory.eraseRecords(OWNER, CHANNEL, "tom", Optional.empty(), "offboard-tom");

    assertThat(stored(DANA_IMAGE)).isTrue();
    assertThat(kept(DANA_IMAGE)).isTrue();
  }

  @Test
  void anAttachmentPutWithNoTurnKeepsRefusing() {
    converse(Path.ADD, DANA_IMAGE, TOM_IMAGE);
    // An attachment an earlier build wrote: linked to no turn.
    var content = "an older build's image, linked to no turn";
    documents.put(
        String.join(
            "\u001f",
            "wm-attachment",
            SESSION.segmentKey(),
            SESSION.sessionId().orElseThrow(),
            WorkingMemorySessions.attachmentId(content)),
        content);

    assertThatThrownBy(
            () -> memory.eraseRecords(OWNER, CHANNEL, "dana", Optional.empty(), "offboard"))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("attachments");
    assertThat(stored(DANA_IMAGE)).isTrue();
    assertThat(kept(DANA_IMAGE)).isTrue();
  }
}
