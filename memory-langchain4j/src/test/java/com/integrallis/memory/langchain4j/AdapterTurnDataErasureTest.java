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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #460: the data a framework adapter keeps about one turn (LangChain4j's content parts and tool
 * calls, registered as turn data and keyed by the turn's id) is that turn's, so author erasure
 * removes it with the turn. Before, it was opaque session data and the erasure refused the
 * partition.
 */
class AdapterTurnDataErasureTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("chat-1");
  private static final Principal OWNER = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);
  private static final String IMAGE = java.util.Base64.getEncoder().encodeToString(new byte[64]);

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

  @Test
  void aTurnsContentPartsAndToolCallsAreErasedWithIt() {
    var provider =
        MemoryChatMemoryProvider.builder()
            .sessions(memory.sessions())
            .scopes(MemoryChatMemoryStore.defaultScopes("acme", "jordan"))
            .clock(CLOCK)
            .executor(Runnable::run)
            .speakerIsScopeSubject()
            .build();
    var chat = provider.get("chat-1");
    chat.add(
        UserMessage.from(
            TextContent.from("What is in Quillmarsh562.png?"),
            ImageContent.from(IMAGE, "image/png")));
    chat.add(
        AiMessage.from(
            List.of(
                ToolExecutionRequest.builder()
                    .id("call-1")
                    .name("lookup")
                    .arguments("{\"file\":\"Quillmarsh562.png\"}")
                    .build())));
    // The round trip completes: a reply is erased only as a whole tool round trip (rr #861).
    chat.add(
        dev.langchain4j.data.message.ToolExecutionResultMessage.from(
            "call-1", "lookup", "Quillmarsh562 is a badge"));
    chat.add(AiMessage.from("It is the Quillmarsh562 badge."));

    var before = memory.sessions().get(SESSION, T0).orElseThrow().data();
    assertThat(before.keySet()).anyMatch(key -> key.startsWith(ContentParts.PREFIX));
    assertThat(before.keySet()).anyMatch(key -> key.startsWith(ToolCalls.PREFIX));

    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "offboard");

    var after = memory.sessions().get(SESSION, T0).orElseThrow();
    assertThat(after.messages()).isEmpty();
    assertThat(after.data().keySet())
        .noneMatch(key -> key.startsWith(ContentParts.PREFIX) || key.startsWith(ToolCalls.PREFIX));
    assertThat(after.data().values()).noneMatch(value -> value.contains("Quillmarsh562"));
  }
}
