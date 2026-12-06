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
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Secrets are redacted on write through the LangChain4j adapter (#463): {@link
 * MemoryChatMemoryStore} over the facade's sessions stores a typed placeholder in place of a pasted
 * key, and the next window LangChain4j saves, which still carries the unredacted turn, is matched
 * to the stored turn rather than stored again. The key is invented and assembled from pieces.
 */
class SecretRedactionLangChain4jTest {

  private static final String KEY = "AKIA" + "QX4M2N7RT5Y3W8ZB";
  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("chat-1");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private final Memory memory = Memory.builder().embedder(EMBEDDER).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  @Test
  void aKeyInASavedWindowIsStoredRedactedOnceAndTheNextWindowMatchesIt() {
    var store =
        new MemoryChatMemoryStore(
            memory.sessions(), MemoryChatMemoryStore.defaultScopes("acme", "jordan"));
    var question = UserMessage.from("my key is " + KEY);

    store.updateMessages("chat-1", List.of(question));
    store.updateMessages("chat-1", List.of(question, AiMessage.from("Noted.")));

    assertThat(memory.sessions().get(SESSION, Instant.now()).orElseThrow().messages())
        .extracting(MemoryMessage::content)
        .containsExactly("my key is [REDACTED:aws-key]", "Noted.");
    assertThat(memory.secured().secretsRedacted()).isEqualTo(1);
  }
}
