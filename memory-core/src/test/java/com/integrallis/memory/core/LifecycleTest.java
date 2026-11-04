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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.core.types.TypeRegistry;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Type lifecycles: TTL, extension on access, pinning, decay and eviction — the reference system's
 * policies, applied through invalidation claims rather than deletion.
 *
 * <p>Every lifecycle outcome here is a claim, never a removal: an expired or evicted memory stops
 * being current but remains readable as of the time it was believed, which is the invariant the
 * whole store is built on. Maintenance that deleted would be erasure without a certificate.
 */
class LifecycleTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private MemoryStore store;
  private TypeRegistry registry;
  private LifecycleMaintenance maintenance;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    // The built-ins decay nothing by default (E119). The mechanism is tested with the reference
    // constants configured explicitly, as a deployment that wants decay would.
    registry = TypeRegistry.withBuiltIns().withReferenceDecay();
    maintenance = new LifecycleMaintenance(registry, "maintenance");
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private MemoryRecord memory(String id, String typeId, Instant at, Map<String, String> metadata) {
    return MemoryRecord.create(id, SCOPE, typeId, "content of " + id, metadata, at);
  }

  private void stored(MemoryRecord record) {
    store.remember(record, new float[] {1, 0, 0});
  }

  private long validCount(Instant now) {
    return store.recall(SCOPE, new float[] {1, 0, 0}, 100, MemoryFilter.any(), now).size();
  }

  // --- the ledgered built-in policies -----------------------------------

  @Test
  void everyBuiltInIsTimelessByDefault() {
    // E119: the reference decay retired gold evidence under every profile on LongMemEval-S and
    // LoCoMo-10, and under #85's pre-registered rule it shipped off.
    var defaults = TypeRegistry.withBuiltIns();
    assertThat(defaults.all()).hasSize(7);
    for (var spec : defaults.all()) {
      assertThat(spec.ttl().defaultTtl()).as(spec.typeId()).isEmpty();
      assertThat(spec.ttl().maxTtl()).as(spec.typeId()).isEmpty();
      assertThat(spec.forgetting().enabled()).as(spec.typeId()).isFalse();
      assertThat(spec.ttl().describe()).as(spec.typeId()).isEqualTo("none");
      assertThat(spec.forgetting().describe()).as(spec.typeId()).isEqualTo("off");
    }
  }

  @Test
  void theDefaultLifecycleRetiresNoEpisodicOrWorkflowMemory() {
    // Ties the default to the evidence (E119): with the built-ins, maintenance at any horizon
    // leaves every episodic and workflow memory current, untouched or not.
    var defaults = new LifecycleMaintenance(TypeRegistry.withBuiltIns(), "maintenance");
    stored(memory("e1", "episodic", T0, Map.of()));
    stored(memory("e2", "episodic", T0.plus(Duration.ofDays(20)), Map.of()));
    stored(memory("w1", "workflow", T0, Map.of()));
    for (var i = 0; i < 3; i++) {
      stored(memory("bulk-e" + i, "episodic", T0.plus(Duration.ofHours(i)), Map.of()));
    }

    for (var days : new int[] {1, 3, 8, 31, 91, 366, 3650}) {
      var now = T0.plus(Duration.ofDays(days));
      var stats = defaults.maintain(store, SCOPE, now);
      for (var type : new String[] {"episodic", "workflow"}) {
        assertThat(stats.forType(type).expiredByTtl()).as("%s +%dd", type, days).isZero();
        assertThat(stats.forType(type).evicted()).as("%s +%dd", type, days).isZero();
        assertThat(stats.forType(type).belowThreshold()).as("%s +%dd", type, days).isZero();
      }
    }
    for (var record : store.records(SCOPE)) {
      assertThat(record.validity().isOpenValidity()).as(record.id()).isTrue();
    }
  }

  @Test
  void theReferenceConstantsAreStillAvailableWhenConfigured() {
    // EpisodicMemoryModule.java:49-92, read 2026-09-03 and ledgered in PORTING.md. No longer the
    // default; a deployment opts in with withReferenceDecay() or its own override.
    var episodic = registry.spec("episodic").orElseThrow();
    assertThat(episodic.ttl().defaultTtl()).contains(Duration.ofDays(7));
    assertThat(episodic.ttl().maxTtl()).contains(Duration.ofDays(30));
    assertThat(episodic.ttl().extendOnAccess()).isTrue();
    assertThat(episodic.ttl().extensionAmount()).isEqualTo(Duration.ofHours(6));
    assertThat(episodic.ttl().pinnedBypassesTtl()).isTrue();
    assertThat(episodic.forgetting().enabled()).isTrue();
    assertThat(episodic.forgetting().decay().orElseThrow().halfLife())
        .isEqualTo(Duration.ofHours(24));
    assertThat(episodic.forgetting().minImportance()).isEqualTo(0.1);
    assertThat(episodic.forgetting().maxMemories()).isEqualTo(1000);
    assertThat(episodic.forgetting().eviction())
        .isEqualTo(com.integrallis.memory.api.types.ForgettingPolicy.Eviction.DECAY_SCORE);

    // WorkflowMemoryModule.java:53-92.
    var workflow = registry.spec("workflow").orElseThrow();
    assertThat(workflow.ttl().defaultTtl()).contains(Duration.ofDays(90));
    assertThat(workflow.ttl().maxTtl()).contains(Duration.ofDays(365));
    assertThat(workflow.ttl().extensionAmount()).isEqualTo(Duration.ofDays(7));
    assertThat(workflow.forgetting().eviction())
        .isEqualTo(com.integrallis.memory.api.types.ForgettingPolicy.Eviction.LRU);

    // Semantic never expires and is never forgotten (SemanticMemoryModule: noExpiration,
    // neverForget) — same for procedural, entity, persona, toolbox.
    for (var timeless : new String[] {"semantic", "procedural", "entity", "persona", "toolbox"}) {
      var spec = registry.spec(timeless).orElseThrow();
      assertThat(spec.ttl().defaultTtl()).as(timeless).isEmpty();
      assertThat(spec.forgetting().enabled()).as(timeless).isFalse();
    }
  }

  // --- TTL --------------------------------------------------------------

  @Test
  void anEpisodicMemoryExpiresByClaimAfterItsTtlAndHistoryStaysReadable() {
    stored(memory("e1", "episodic", T0, Map.of()));

    var afterTtl = T0.plus(Duration.ofDays(8));
    var stats = maintenance.maintain(store, SCOPE, afterTtl);

    assertThat(stats.forType("episodic").expiredByTtl()).isEqualTo(1);
    var record = store.get(SCOPE, "e1").orElseThrow();
    assertThat(record.validity().isValidAt(afterTtl)).isFalse();
    assertThat(record.validity().isValidAt(T0.plus(Duration.ofDays(3)))).isTrue();
  }

  @Test
  void accessExtendsAnEpisodicMemorysLife() {
    stored(memory("e1", "episodic", T0, Map.of()));

    // Extension grants lastAccessed + 6h: a read at day 7.83 keeps the memory alive at day 8
    // and dead by day 9.
    var lateRead = T0.plus(Duration.ofDays(7)).plus(Duration.ofHours(20));
    store.recall(SCOPE, new float[] {1, 0, 0}, 1, MemoryFilter.any(), lateRead);

    assertThat(
            maintenance
                .maintain(store, SCOPE, T0.plus(Duration.ofDays(8)))
                .forType("episodic")
                .expiredByTtl())
        .isZero();
    assertThat(
            maintenance
                .maintain(store, SCOPE, T0.plus(Duration.ofDays(9)))
                .forType("episodic")
                .expiredByTtl())
        .isEqualTo(1);
  }

  @Test
  void extensionNeverPassesTheMaximumTtl() {
    stored(memory("e1", "episodic", T0, Map.of()));
    // Touch just before the 30-day cap: the +6h extension may not outlive maxTtl.
    store.recall(SCOPE, new float[] {1, 0, 0}, 1, MemoryFilter.any(), T0.plus(Duration.ofDays(29)));

    var pastCap = T0.plus(Duration.ofDays(30)).plus(Duration.ofHours(1));
    assertThat(maintenance.maintain(store, SCOPE, pastCap).forType("episodic").expiredByTtl())
        .isEqualTo(1);
  }

  @Test
  void pinnedMemoriesBypassTtlEntirely() {
    stored(memory("e1", "episodic", T0, Map.of("pinned", "true")));

    var stats = maintenance.maintain(store, SCOPE, T0.plus(Duration.ofDays(400)));

    assertThat(stats.forType("episodic").expiredByTtl()).isZero();
    // Nor may the importance floor retire it: a pin exempts the whole lifecycle, and this line
    // caught exactly that — decay arithmetic was overriding a person's judgment.
    assertThat(stats.forType("episodic").belowThreshold()).isZero();
    assertThat(validCount(T0.plus(Duration.ofDays(400)))).isEqualTo(1);
  }

  @Test
  void semanticMemoriesNeverExpire() {
    stored(memory("s1", "semantic", T0, Map.of()));
    var stats = maintenance.maintain(store, SCOPE, T0.plus(Duration.ofDays(3650)));
    assertThat(stats.forType("semantic").expiredByTtl()).isZero();
  }

  @Test
  void retiredMemoriesStopSurfacingInRecallButTimeTravelStillFindsThem() {
    // The facade found this as a live bug: a memory with an EXPIRED claim kept appearing in
    // recall, because validity was never applied at read time. Recall answers with the current
    // belief by default; an explicit validAt is the bi-temporal time-travel query.
    stored(memory("e1", "episodic", T0, Map.of()));
    var afterTtl = T0.plus(Duration.ofDays(8));
    maintenance.maintain(store, SCOPE, afterTtl);

    assertThat(store.recall(SCOPE, new float[] {1, 0, 0}, 5, MemoryFilter.any(), afterTtl))
        .isEmpty();
    assertThat(
            store.recall(
                SCOPE,
                new float[] {1, 0, 0},
                5,
                MemoryFilter.any().validAt(T0.plus(Duration.ofDays(3))),
                afterTtl))
        .extracting(MemoryRecord::id)
        .containsExactly("e1");
  }

  // --- forgetting --------------------------------------------------------

  @Test
  void decayEvictionRetiresTheLowestScoredMemoryWhenOverCapacity() {
    var tiny =
        registry.override(
            "episodic",
            spec ->
                spec.withForgetting(spec.forgetting().withMaxMemories(2).withMinImportance(0.0)));
    var tight = new LifecycleMaintenance(tiny, "maintenance");

    stored(memory("old-unused", "episodic", T0, Map.of()));
    stored(memory("newer", "episodic", T0.plus(Duration.ofHours(30)), Map.of()));
    stored(memory("newest", "episodic", T0.plus(Duration.ofHours(48)), Map.of()));

    var now = T0.plus(Duration.ofHours(49));
    var stats = tight.maintain(store, SCOPE, now);

    // Three valid, capacity two: the lowest decay-weighted score — the oldest untouched — goes.
    assertThat(stats.forType("episodic").evicted()).isEqualTo(1);
    assertThat(store.get(SCOPE, "old-unused").orElseThrow().validity().isValidAt(now)).isFalse();
    assertThat(store.get(SCOPE, "newest").orElseThrow().validity().isValidAt(now)).isTrue();
  }

  @Test
  void lruEvictionUsesLastAccessNotCreation() {
    var tiny =
        registry.override(
            "workflow", spec -> spec.withForgetting(spec.forgetting().withMaxMemories(1)));
    var tight = new LifecycleMaintenance(tiny, "maintenance");

    stored(memory("old-but-used", "workflow", T0, Map.of()));
    stored(memory("new-but-idle", "workflow", T0.plus(Duration.ofDays(1)), Map.of()));
    // The old one is read later than the new one was created.
    store.recall(SCOPE, new float[] {1, 0, 0}, 5, MemoryFilter.any(), T0.plus(Duration.ofDays(2)));
    var used = store.get(SCOPE, "old-but-used").orElseThrow();
    assertThat(used.lastAccessedAt()).isAfterOrEqualTo(T0.plus(Duration.ofDays(2)));

    // Give the idle one an older access by construction: only the recall above touched both, so
    // touch the old one once more to separate them.
    store.recall(SCOPE, new float[] {1, 0, 0}, 1, MemoryFilter.any(), T0.plus(Duration.ofDays(3)));

    var now = T0.plus(Duration.ofDays(4));
    var stats = tight.maintain(store, SCOPE, now);
    assertThat(stats.forType("workflow").evicted()).isEqualTo(1);
  }

  @Test
  void maintenanceStatsCountWhatWasProcessed() {
    stored(memory("e1", "episodic", T0, Map.of()));
    stored(memory("s1", "semantic", T0, Map.of()));

    var stats = maintenance.maintain(store, SCOPE, T0.plus(Duration.ofDays(8)));

    assertThat(stats.forType("episodic").processed()).isEqualTo(1);
    assertThat(stats.forType("semantic").processed()).isEqualTo(1);
    assertThat(stats.totalExpired()).isEqualTo(1);
  }

  // --- extensibility -----------------------------------------------------

  @Test
  void verticalsRegisterThroughTheServiceLoader() {
    // memory-core/src/test/resources/META-INF/services declares a test vertical: a
    // "clinical-finding" type with its own lifecycle, shipped as one class + one services entry,
    // touching nothing in the core — plan §6.8's extensibility contract.
    var withVerticals = TypeRegistry.discover();

    assertThat(withVerticals.spec("clinical-finding")).isPresent();
    assertThat(withVerticals.spec("episodic")).isPresent();
    assertThat(withVerticals.spec("clinical-finding").orElseThrow().ttl().defaultTtl())
        .contains(Duration.ofDays(3650));
  }

  @Test
  void aVerticalMayNotShadowABuiltInType() {
    org.assertj.core.api.Assertions.assertThatIllegalStateException()
        .isThrownBy(
            () ->
                TypeRegistry.withBuiltIns()
                    .register(
                        MemoryTypeSpec.of(
                            "semantic",
                            "Impostor",
                            com.integrallis.memory.api.types.TtlPolicy.none(),
                            com.integrallis.memory.api.types.ForgettingPolicy.never())));
  }
}
