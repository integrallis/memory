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
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Review of #454: an OKF import as one agent must not close another agent's private reading of the
 * same concept. OkfImport.importOne reads the concept's history segment-wide (MemoryStore.history
 * uses scope.segment()) and supersedes every prior through the engine, while the secured check
 * (SecuredMemoryStore.admissible) only sees the new record.
 */
class ReviewOkfIsolationTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope PLANNER_SCOPE = JORDAN.withAgent("planner");
  private static final MemoryScope CODER_SCOPE = JORDAN.withAgent("coder");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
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

  private static Path bundle(String body) throws Exception {
    var dir = Files.createTempDirectory("okf-review-");
    Files.writeString(
        dir.resolve("note.md"), "---\ntype: Note\ntitle: Note\n---\n\n" + body + "\n");
    return dir;
  }

  @Test
  void anotherAgentsImportDoesNotCloseThePlannersPrivateReading() throws Exception {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build()) {
      memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      var first = memory.importOkf(PLANNER, PLANNER_SCOPE, bundle("Planner: release is Friday."));
      var plannerId = first.items().getFirst().recordId();
      assertThat(memory.engine().get(JORDAN, plannerId)).isPresent();

      var second = memory.importOkf(CODER, CODER_SCOPE, bundle("Coder: release is Monday."));

      var plannerRecord = memory.engine().get(JORDAN, plannerId).orElseThrow();
      assertThat(plannerRecord.validity().isOpenValidity())
          .as("planner's private reading after coder's import; coder's report: " + second.fields())
          .isTrue();
    }
  }

  /** Importing a guess of the planner's private text must not confirm it (DUPLICATE + its id). */
  @Test
  void anotherAgentsImportIsNotAnOracleForThePlannersPrivateText() throws Exception {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build()) {
      memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      var first = memory.importOkf(PLANNER, PLANNER_SCOPE, bundle("Planner: release is Friday."));
      var plannerId = first.items().getFirst().recordId();
      var probe = memory.importOkf(CODER, CODER_SCOPE, bundle("Planner: release is Friday."));
      assertThat(probe.fields().toString())
          .as("coder's report must not name the planner's record")
          .doesNotContain(plannerId);
    }
  }
}
