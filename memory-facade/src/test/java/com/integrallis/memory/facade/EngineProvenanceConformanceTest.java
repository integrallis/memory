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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.EngineProvenance;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.DreamStages;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Review of #467 (third pass), E1 and E2: no caller's write path can state provenance only the
 * engine stamps. Every user-facing surface (REST, MCP, CLI, the Spring AI and LangChain4j adapters)
 * writes through one of the facade paths enumerated here ({@code Memory.remember}, {@code
 * Memory.supersede}) or the secured store's caller paths they call; each is tried with a system
 * authority and with every reserved key, and each must refuse it and write nothing. The REST
 * surface is also tried over HTTP ({@code EngineProvenanceHttpTest}).
 */
class EngineProvenanceConformanceTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Clock CLOCK = Clock.fixed(T0.plusSeconds(86_400), ZoneOffset.UTC);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[16];
          v[Math.floorMod(text.hashCode(), 16)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  /** A caller's write path, given the facade and the record to write. */
  record Path(String name, BiConsumer<Memory, MemoryRecord> write) {
    @Override
    public String toString() {
      return name;
    }
  }

  static List<Path> paths() {
    return List.of(
        new Path("Memory.remember(Principal,MemoryRecord)", (m, r) -> m.remember(SELF, r)),
        new Path(
            "Memory.remember(Principal,MemoryRecord,long)",
            (m, r) -> m.remember(SELF, r, m.engine().erasureEpoch(JORDAN))),
        new Path(
            "Memory.remember(Principal,MemoryRecord,AdmissionSettings)",
            (m, r) ->
                m.remember(
                    SELF, r, com.integrallis.memory.api.admission.AdmissionSettings.defaults())),
        new Path(
            "Memory.supersede(Principal,MemoryScope,String,String,MemoryRecord)",
            (m, r) -> m.supersede(SELF, JORDAN, "existing", null, r)),
        new Path(
            "Memory.remember(Principal,MemoryRecord,AdmissionSettings,long)",
            (m, r) ->
                m.remember(
                    SELF,
                    r,
                    com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
                    m.engine().erasureEpoch(JORDAN))),
        new Path(
            "Memory.supersede(Principal,MemoryScope,String,String,MemoryRecord,long)",
            (m, r) ->
                m.supersede(SELF, JORDAN, "existing", null, r, m.engine().erasureEpoch(JORDAN))),
        // Staging (review of #467, fourth pass): a staged record is promoted on the caller's
        // behalf,
        // so it is a caller's write too, refused when staged.
        new Path(
            "TaskScope.note(MemoryRecord) then succeed",
            (m, r) -> {
              try (var task = m.openTask(SELF, JORDAN, TaskOptions.defaults())) {
                task.note(r);
                task.succeed();
              }
            }),
        new Path(
            "WorkingMemorySessions.stage(MemoryScope,MemoryRecord,Instant,Map) then promote",
            (m, r) -> {
              var session = JORDAN.withSession("s-stage");
              m.sessions().stage(session, r, T0, java.util.Map.of());
              m.promote(SELF, session);
            }),
        new Path(
            "SecuredMemoryStore.admissible(Principal,MemoryRecord)",
            (m, r) -> m.secured().admissible(SELF, r)));
  }

  /** The provenance only the engine stamps: a system authority, then every reserved key. */
  static List<Map<String, String>> forgeries() {
    var out = new ArrayList<Map<String, String>>();
    for (var authority : WriteAuthority.values()) {
      if (EngineProvenance.isSystemAuthority(authority)) {
        out.add(Map.of("authority", authority.name()));
      }
    }
    var keys = new ArrayList<>(EngineProvenance.RESERVED_KEYS);
    keys.add(DreamStages.PATTERN_OF_KEY);
    // The compaction summary marker (#508): a caller stating it would pass its text off as a
    // summary.
    keys.add(com.integrallis.memory.core.Compaction.SUMMARY_KEY);
    // A task revert's own stamps (#558 review): a caller stating them could make a write immune to
    // a later revert, or keep what was derived from a retired record believed.
    keys.add(com.integrallis.memory.core.TaskRevertPlan.TASK_REVERT_KEY);
    keys.add(com.integrallis.memory.core.TaskRevertPlan.REINSTATES_KEY);
    for (var key : keys) {
      out.add(Map.of("authority", "HUMAN", key, "x"));
    }
    return out;
  }

  static Stream<Object[]> cases() {
    var out = new ArrayList<Object[]>();
    for (var path : paths()) {
      for (var forged : forgeries()) {
        out.add(new Object[] {path, forged});
      }
    }
    return out.stream();
  }

  @ParameterizedTest(name = "{0} {1}")
  @MethodSource("cases")
  void noCallerPathStatesEngineProvenance(Path path, Map<String, String> forged) {
    try (var m = Memory.builder().embedder(EMBEDDER).clock(CLOCK).build()) {
      m.remember(
          SELF,
          MemoryRecord.create(
              "existing",
              JORDAN,
              "semantic",
              "Jordan likes tea.",
              Map.of("authority", "HUMAN"),
              T0));
      var metadata = new HashMap<>(forged);
      var record =
          MemoryRecord.create("forged", JORDAN, "semantic", "Jordan likes coffee.", metadata, T0);
      assertThatThrownBy(() -> path.write().accept(m, record))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("only the engine");
      assertThat(m.engine().get(JORDAN, "forged")).isEmpty();
      assertThat(m.engine().get(JORDAN, "existing").orElseThrow().validity().isOpenValidity())
          .isTrue();
    }
  }
}
