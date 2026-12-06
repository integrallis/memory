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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Construction;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.projection.Projection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #55: the projection a server serves (REST and MCP read {@link Memory#projection}) names the
 * scope's construction exactly as the projection rendered to disk does, so one scope never has two
 * different {@code index.md} files depending on the route that produced it.
 */
class ProjectionConstructionTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal JORDAN_SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[4];
          v[Math.floorMod(text.hashCode(), 4)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private static final Construction BUILT =
      new Construction(
          "gpt-4o-mini-2024-07-18",
          Map.of("extractor", Construction.sha256("instruction")),
          "none",
          "predicates=canon+vocabulary",
          Map.of("documents", "client-supplied"),
          Map.of("tier", "toy"),
          "BruteForceVectorIndex",
          Map.of("version", "test", "commit", "unknown"),
          Map.of("record", "v3", "journal", "1"));

  @TempDir Path dir;

  @Test
  void theServedIndexNamesTheConstructionLikeTheRenderedOne() throws Exception {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build()) {
      memory.engine().construction(BUILT);
      memory.remember(
          JORDAN_SELF,
          MemoryRecord.create(
              "standup", JORDAN, "semantic", "Standup is at 9.", Map.of("authority", "HUMAN"), T0));

      var served = memory.projection(JORDAN_SELF, JORDAN).get("index.md");
      Projection.render(memory.engine(), JORDAN, dir);
      var rendered = Files.readString(dir.resolve("index.md"));

      assertThat(served)
          .contains("memory.construction.fingerprint: \"" + BUILT.fingerprint() + "\"");
      assertThat(served).isEqualTo(rendered);
    }
  }

  /**
   * Review of #606 after #594: the write path's re-render ({@link Memory#syncProjection}) writes
   * the same {@code index.md} as {@link Memory#projection} serves, construction keys included, on
   * the first sync and on one that admitted an edit.
   */
  @Test
  void aSyncsReRenderWritesTheIndexTheServedProjectionHas() throws Exception {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build()) {
      memory.engine().construction(BUILT);
      memory.remember(
          JORDAN_SELF,
          MemoryRecord.create(
              "standup", JORDAN, "semantic", "Standup is at 9.", Map.of("authority", "HUMAN"), T0));
      var synced = dir.resolve(".memory");

      memory.syncProjection(JORDAN_SELF, JORDAN, synced);
      var first = Files.readString(synced.resolve("index.md"));
      assertThat(first)
          .contains("memory.construction.fingerprint: \"" + BUILT.fingerprint() + "\"")
          .isEqualTo(memory.projection(JORDAN_SELF, JORDAN).get("index.md"));

      var file = synced.resolve("standup.md");
      Files.writeString(file, Files.readString(file).replace("at 9.", "at 9:30."));
      var report = memory.syncProjection(JORDAN_SELF, JORDAN, synced);

      assertThat(report.changes()).isNotEmpty();
      assertThat(Files.readString(synced.resolve("index.md")))
          .isEqualTo(memory.projection(JORDAN_SELF, JORDAN).get("index.md"));
    }
  }
}
