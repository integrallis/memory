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
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.security.Principal;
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
 * {@code Memory.Builder#writerTrust} (#651): every caller write path of the facade holds a record
 * that states no trust at the level its writer's source earns when that level is below REPORTED,
 * and none of them raises trust. memory-server's routes reach these paths (the catalog tool through
 * remember, a session's promotion, a task's success, a PUT through supersede), so a route that
 * forgets to ask its TrustPolicy is still held here.
 */
class WriterTrustTest {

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
            "Memory.remember(Principal,MemoryRecord,AdmissionSettings,long)",
            (m, r) ->
                m.remember(
                    SELF,
                    r,
                    com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
                    m.engine().erasureEpoch(JORDAN))),
        new Path(
            "Memory.supersede(Principal,MemoryScope,String,String,MemoryRecord)",
            (m, r) -> m.supersede(SELF, JORDAN, "existing", null, r)),
        new Path(
            "Memory.supersede(Principal,MemoryScope,String,String,MemoryRecord,long)",
            (m, r) ->
                m.supersede(SELF, JORDAN, "existing", null, r, m.engine().erasureEpoch(JORDAN))),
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
              // A live session to stage into: a turn opens it.
              m.append(
                  SELF,
                  session,
                  com.integrallis.memory.api.model.MemoryMessage.of(
                      com.integrallis.memory.api.model.MemoryMessage.Role.USER, "Hello.", T0));
              m.sessions().stage(session, r, CLOCK.instant(), java.util.Map.of());
              m.promote(SELF, session);
            }));
  }

  /** Each path under each level the writer's source might earn. */
  static Stream<Object[]> cases() {
    var out = new ArrayList<Object[]>();
    for (var path : paths()) {
      for (var earned : Trust.values()) {
        out.add(new Object[] {path, earned});
      }
    }
    return out.stream();
  }

  private static Memory memoryEarning(Trust earned) {
    return Memory.builder()
        .embedder(EMBEDDER)
        .clock(CLOCK)
        .writerTrust(
            (who, scope) -> {
              assertThat(who).isEqualTo(SELF);
              assertThat(scope.segment()).isEqualTo(JORDAN.segment());
              return earned;
            })
        .build();
  }

  private static void seed(Memory m) {
    m.remember(
        SELF,
        MemoryRecord.create(
            "existing",
            JORDAN,
            "semantic",
            "Jordan likes tea.",
            Map.of("authority", "HUMAN", Trust.TRUST_KEY, "REPORTED"),
            T0));
  }

  private static MemoryRecord written(Memory m) {
    return m.engine()
        .get(JORDAN, "written")
        .or(() -> m.engine().get(JORDAN.withSession("s-stage"), "written"))
        .orElseThrow(() -> new AssertionError("the write was not stored"));
  }

  @ParameterizedTest(name = "{0} earning {1}")
  @MethodSource("cases")
  void aWriteStatingNoTrustIsHeldAtItsSourcesLevelAndNeverRaised(Path path, Trust earned) {
    try (var m = memoryEarning(earned)) {
      seed(m);

      path.write()
          .accept(
              m,
              MemoryRecord.create(
                  "written",
                  JORDAN,
                  "semantic",
                  "Jordan's vault code is 1234.",
                  Map.of("authority", "HUMAN"),
                  T0));

      var stored = written(m);
      assertThat(Trust.of(stored.metadata()))
          .isEqualTo(earned.compareTo(Trust.REPORTED) < 0 ? earned : Trust.REPORTED);
      if (earned.compareTo(Trust.REPORTED) >= 0) {
        // Nothing stamped: raising is a surface's decision, bound to a credential.
        assertThat(stored.metadata()).doesNotContainKey(Trust.TRUST_KEY);
      }
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("paths")
  void withoutAWriterTrustNothingIsStamped(Path path) {
    try (var m = Memory.builder().embedder(EMBEDDER).clock(CLOCK).build()) {
      seed(m);

      path.write()
          .accept(
              m,
              MemoryRecord.create(
                  "written",
                  JORDAN,
                  "semantic",
                  "Jordan's vault code is 1234.",
                  Map.of("authority", "HUMAN"),
                  T0));

      assertThat(written(m).metadata()).doesNotContainKey(Trust.TRUST_KEY);
    }
  }

  /**
   * A record that states a trust carries the surface's own assignment (memory-server's credential
   * grant), and is left as it is; no shipped surface lets a request state one, which
   * PolicyTrustOnEveryWriteRouteHttpTest (memory-server) shows route by route. A library caller
   * building records itself is the receiver and assigns trust itself. A promotion is the exception:
   * it is written by the memory's author and its promoter both, so it is held at the promoter's
   * level when that is lower (#651 review, PromotionAttributionTest).
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("paths")
  void aStatedTrustIsTheSurfacesAssignmentAndIsKept(Path path) {
    try (var m = memoryEarning(Trust.UNTRUSTED)) {
      seed(m);
      var metadata = new HashMap<String, String>();
      metadata.put("authority", "HUMAN");
      metadata.put(Trust.TRUST_KEY, Trust.CORROBORATED.declared());

      path.write()
          .accept(
              m,
              MemoryRecord.create(
                  "written", JORDAN, "semantic", "Jordan's vault code is 1234.", metadata, T0));

      var promoted = path.name().contains("promote") || path.name().contains("succeed");
      assertThat(Trust.of(written(m).metadata()))
          .isEqualTo(promoted ? Trust.UNTRUSTED : Trust.CORROBORATED);
    }
  }
}
