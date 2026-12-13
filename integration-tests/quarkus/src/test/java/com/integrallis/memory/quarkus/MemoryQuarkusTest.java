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
package com.integrallis.memory.quarkus;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

@QuarkusTest
class MemoryQuarkusTest {
  @Inject Assistant assistant;
  @Inject Memory memory;
  @Inject ChatMemoryStore history;

  @Test
  void generatedAiServiceCallsCatalogAndPersistsScopedHistory() {
    assertThat(assistant.chat("desk", "Remember my preference")).startsWith("Stored memory ");
    assertThat(memory.engine().records(MemoryScope.of("acme", "alice")))
        .extracting(r -> r.content())
        .contains("Alice prefers tea.");
    assertThat(history.getMessages("desk")).isNotEmpty();
    assertThat(history.getMessages("phone")).isEmpty();
    assertThat(assistant.chat("phone", "Attempt a forged write")).startsWith("Cannot do that:");
    assertThat(memory.engine().records(MemoryScope.of("acme", "bob"))).isEmpty();
    assertThat(history.getMessages("phone")).isNotEmpty();
  }
}
