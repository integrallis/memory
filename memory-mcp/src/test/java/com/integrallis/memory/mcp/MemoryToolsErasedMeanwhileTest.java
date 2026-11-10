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
package com.integrallis.memory.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #317: an erasure racing a derivation is said honestly through the tools. A follow-on derivation
 * the erasure refused never fails a tool whose own write succeeded, and a refused derived write
 * reads "Erased meanwhile ... Retry", never "Cannot do that", which means a malformed call.
 */
class MemoryToolsErasedMeanwhileTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal WHO = Principal.user("jordan", "acme");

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

  private final Memory memory = Memory.builder().embedder(EMBEDDER).purgeScheduling(false).build();
  private final MemoryTools tools = new MemoryTools(memory, "acme");

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private static MemoryRecord note(String id, String text) {
    return MemoryRecord.create(
        id,
        JORDAN,
        MemoryType.SEMANTIC.id(),
        text,
        Map.of("subject", id, "predicate", "note", "authority", "HUMAN"),
        Instant.now());
  }

  @Test
  void aRefusedDerivedWriteReadsErasedMeanwhileNotCannotDoThat() {
    memory.remember(WHO, note("holder", "Ravenmoor31 keeps the vault key"));
    var readEpoch = memory.engine().erasureEpoch(JORDAN);
    memory.erase(WHO, JORDAN, "E1");

    var said =
        MemoryTools.guarded(
            () -> {
              memory.remember(WHO, note("summary-1", "a summary"), readEpoch);
              return "stored";
            });

    assertThat(said).isEqualTo(MemoryTools.ERASED_MEANWHILE).doesNotStartWith("Cannot do that");
  }

  @Test
  void memoryDeleteSucceedsWhenTheReDerivationItTriggersIsRefused() {
    var armed = new AtomicBoolean();
    Summarizer erasingMidCall =
        (texts, instruction) -> {
          if (armed.getAndSet(false)) {
            memory.erase(WHO, JORDAN, "E1");
          }
          return String.join(" | ", texts);
        };
    var tier = memory.consolidation(WHO, JORDAN, erasingMidCall, 2, 2);
    for (var i = 0; i < 4; i++) {
      tier.onAdmission(memory.remember(WHO, note("b" + i, "note b" + i)), Instant.now());
    }
    armed.set(true);

    var said =
        tools
            .tool("memory_delete")
            .orElseThrow()
            .call(Map.of("memoryId", "b0", "userId", "jordan"));

    assertThat(armed).as("the re-derivation ran and met the erasure").isFalse();
    assertThat(said).doesNotStartWith("Cannot do that").doesNotStartWith("Not permitted");
    assertThat(tier.derivationsDroppedByErasure()).isEqualTo(1);
  }
}
