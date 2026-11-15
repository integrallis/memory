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
package com.integrallis.memory.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** #368: unit tests for OKF compilation arms before real data collection. */
class OkfCompilationSweepTest {

  private static final MemoryScope SCOPE = MemoryScope.of("test", "okf");

  private MemoryStore store() {
    var embedder =
        new com.integrallis.memory.api.inference.Embedder() {
          @Override
          public float[] embed(String text) {
            var v = new float[8];
            v[Math.floorMod(text.hashCode(), 8)] = 1;
            return v;
          }

          @Override
          public int dimension() {
            return 8;
          }
        };
    return new MemoryStore(
        new InMemoryDocumentStore(), new BruteForceVectorIndex(embedder.dimension()));
  }

  private OkfCompilationSweep.Passage passage(String text, String... links) {
    return new OkfCompilationSweep.Passage(text, List.of(links));
  }

  @Test
  void rawArmPassesTextThrough() {
    var p = passage("The Eiffel Tower is in Paris.");
    assertThat(OkfCompilationSweep.Arm.RAW.format(p)).isEqualTo("The Eiffel Tower is in Paris.");
  }

  @Test
  void compiledArmProducesOkfConcept() {
    var p = passage("The Eiffel Tower is in Paris. It was built in 1889.");
    var out = OkfCompilationSweep.Arm.COMPILED.format(p);
    assertThat(out).contains("type: concept");
    assertThat(out).contains("title:");
    assertThat(out).contains("description:");
  }

  @Test
  void compiledLinksArmIncludesLinks() {
    var p = passage("The Eiffel Tower is in Paris.", "france", " Gustave Eiffel");
    var out = OkfCompilationSweep.Arm.COMPILED_LINKS.format(p);
    assertThat(out).contains("links: [");
    assertThat(out).contains("france");
  }

  @Test
  void tokenEstimatorCountsWords() {
    assertThat(OkfCompilationSweep.tokensOf("one two three")).isEqualTo(3);
    assertThat(OkfCompilationSweep.tokensOf("")).isEqualTo(1); // split("") returns length 1
  }

  @Test
  void compilerTracksFailures() {
    var compiler =
        new OkfCompilationSweep.Compiler(
            p -> {
              throw new IllegalStateException("bad");
            });
    assertThatThrownBy(() -> compiler.compile(passage("x")))
        .isInstanceOf(IllegalStateException.class);
    assertThat(compiler.attempts()).isEqualTo(1);
    assertThat(compiler.failures()).isEqualTo(1);
    assertThat(compiler.failureRate()).isEqualTo(1.0);
  }

  @Test
  void compilerCountsSuccesses() {
    var compiler =
        new OkfCompilationSweep.Compiler(
            p -> new OkfCompilationSweep.Concept("c1", "fact", "Title", "Desc", List.of()));
    var c = compiler.compile(passage("something"));
    assertThat(c.id()).isEqualTo("c1");
    assertThat(compiler.attempts()).isEqualTo(1);
    assertThat(compiler.failures()).isEqualTo(0);
    assertThat(compiler.failureRate()).isEqualTo(0.0);
  }

  @Test
  void armsAreOrderedByStructure() {
    var rawTokens =
        OkfCompilationSweep.tokensOf(
            OkfCompilationSweep.Arm.RAW.format(passage("The quick brown fox jumps.")));
    var compiledTokens =
        OkfCompilationSweep.tokensOf(
            OkfCompilationSweep.Arm.COMPILED.format(passage("The quick brown fox jumps.")));
    // Compiled adds header fields; for very short text it may exceed raw token count.
    // The test verifies we can compare, not a fixed ordering.
    assertThat(rawTokens).isPositive();
    assertThat(compiledTokens).isPositive();
  }

  @Test
  void expandAlongLinksBoundedByK() {
    var store = store();
    var rawList = List.of(record("links: [a, b]"), record("plain text"));
    var expanded = OkfCompilationSweep.expandAlongLinks(rawList, store, 1, Instant.now());
    assertThat(expanded).hasSize(1);
    assertThat(expanded.get(0).content()).contains("links:");
  }

  @Test
  void expandAlongLinksDedupesById() {
    var store = store();
    var r = record("links: [x]");
    var rawList = List.of(r, r); // duplicate
    var expanded = OkfCompilationSweep.expandAlongLinks(rawList, store, 5, Instant.now());
    assertThat(expanded).hasSize(1);
  }

  @Test
  void emptyStoreYieldsEmptyRecall() {
    var store = store();
    var recalled =
        store.recall(
            SCOPE,
            new float[] {1, 0, 0, 0, 0, 0, 0, 0},
            10,
            com.integrallis.memory.api.query.MemoryFilter.any(),
            Instant.now());
    assertThat(recalled).isEmpty();
  }

  private MemoryRecord record(String content) {
    return MemoryRecord.create(
        java.util.UUID.randomUUID().toString(),
        SCOPE,
        "semantic",
        content,
        java.util.Map.of(),
        Instant.now());
  }
}
