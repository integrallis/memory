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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Construction;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.provenance.ServerConstruction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #55 through the server's own assembly: a data directory served by one extractor, restarted under
 * another, holds two scopes that report two constructions — the realistic way a configuration
 * changes, and the one a per-process report alone could never show.
 */
class ConstructionRestartTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope RILEY = MemoryScope.of("acme", "riley");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder TOY =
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

  /** An extractor that names itself, so two of them are two models. */
  private static FactExtractor extractor(String modelId, String instruction) {
    return new FactExtractor() {
      @Override
      public List<Fact> extract(String text) {
        return List.of();
      }

      @Override
      public String modelId() {
        return modelId;
      }

      @Override
      public Map<String, String> promptHashes() {
        return Map.of("extractor", Construction.sha256(instruction));
      }
    };
  }

  private static Memory boot(Path dir, FactExtractor extractor, String vocabularyFile) {
    var memory = Memory.builder().embedder(TOY).persistentIn(dir).build();
    memory
        .engine()
        .construction(
            ServerConstruction.of(
                memory, extractor, PredicateResolver.morphologyOnly(), vocabularyFile, TOY));
    return memory;
  }

  private static void remember(Memory memory, MemoryScope scope, String id) {
    memory.remember(
        Principal.user(scope.scopeId(), scope.tenantId()),
        MemoryRecord.create(
            id, scope, "semantic", "content " + id, Map.of("authority", "AGENT"), T0));
  }

  @Test
  @DisplayName("two scopes built under different extractors report different constructions")
  void restartUnderAnotherExtractor(@TempDir Path dir) {
    var hosted = extractor("gpt-4o-mini-2024-07-18", "instruction one");
    var local = extractor("modeljars:org.example:extractor:1.0.0", "instruction two");
    try (var memory = boot(dir, hosted, "")) {
      remember(memory, JORDAN, "j1");
    }
    try (var memory = boot(dir, local, "")) {
      remember(memory, RILEY, "r1");

      var jordan = memory.engine().constructionOf(JORDAN).orElseThrow().construction();
      var riley = memory.engine().constructionOf(RILEY).orElseThrow().construction();
      assertThat(jordan.extractorModel()).isEqualTo("gpt-4o-mini-2024-07-18");
      assertThat(riley.extractorModel()).isEqualTo("modeljars:org.example:extractor:1.0.0");
      assertThat(jordan.fingerprint()).isNotEqualTo(riley.fingerprint());
      // Only the extractor moved, and the record says so rather than "something changed".
      assertThat(jordan.differences(riley)).containsExactly("extractor.model", "prompt.extractor");
      assertThat(memory.engine().constructionCensus()).hasSize(2);
    }
  }

  @Test
  @DisplayName("the record is assembled from the installed objects")
  void assembledFromTheEngine(@TempDir Path dir) {
    try (var memory = boot(dir, FactExtractor.none(), "")) {
      var construction = memory.engine().construction().orElseThrow();
      assertThat(construction.extractorModel()).isEqualTo("none");
      assertThat(construction.promptHashes()).isEmpty();
      assertThat(construction.vocabulary()).isEqualTo("none");
      assertThat(construction.predicateKeying()).isEqualTo("predicates=canon+vocabulary");
      assertThat(construction.index()).isEqualTo("BruteForceVectorIndex");
      assertThat(construction.chunking())
          .containsEntry("documents", "client")
          .containsEntry("longTextPolicy", "split-and-pool");
      assertThat(construction.embedder())
          .containsEntry("identity", "none")
          .containsEntry("dimension", "8");
      assertThat(construction.schema()).containsEntry("record", "v3").containsEntry("journal", "1");
      assertThat(construction.build()).containsKeys("version", "commit");
      // The build task writes the commit as a resource the test classpath carries too.
      assertThat(construction.build().get("commit")).matches("[0-9a-f]{40}|unknown");
    }
  }

  @Test
  @DisplayName("an edited vocabulary file at the same path is a different construction")
  void vocabularyIsHashedByContent(@TempDir Path dir) throws Exception {
    var file = dir.resolve("vocabulary.tsv");
    Files.writeString(file, "married\tspouse\tone\tspouse\n");
    var before = ServerConstruction.vocabularyHash(file.toString());
    Files.writeString(file, "married\tspouse\tmany\tspouse\n");
    var after = ServerConstruction.vocabularyHash(file.toString());
    assertThat(before).matches("[0-9a-f]{64}").isNotEqualTo(after);
    assertThat(ServerConstruction.vocabularyHash("")).isEqualTo("none");
  }
}
