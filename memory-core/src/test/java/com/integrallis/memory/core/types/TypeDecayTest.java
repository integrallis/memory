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
package com.integrallis.memory.core.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.types.ForgettingPolicy;
import com.integrallis.memory.api.types.TtlPolicy;
import com.integrallis.memory.core.LifecycleMaintenance;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #85, owner decision "all three": per-type decay as one setting a profile (or the server property
 * it stands in for) carries. Empty is the default and changes nothing; a named type gets the
 * reference constants or its own; every other type keeps its constants. The switch is observable:
 * maintenance retires the configured type and only it.
 */
class TypeDecayTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");
  private static final float[] VECTOR = {1, 0, 0};

  @Test
  void emptyIsTheDefaultAndLeavesEveryTypeTimeless() {
    var registry = TypeRegistry.withBuiltIns();

    assertThat(TypeDecay.parse("").isEmpty()).isTrue();
    assertThat(TypeDecay.parse("  ").describe()).isEmpty();
    assertThat(TypeDecay.none().applyTo(registry).all()).isEqualTo(registry.all());
  }

  @Test
  void referenceGivesANamedTypeTheReferenceConstantsAndNoOtherType() {
    var registry = TypeDecay.parse("episodic=reference").applyTo(TypeRegistry.withBuiltIns());

    var episodic = registry.spec("episodic").orElseThrow();
    assertThat(episodic.ttl()).isEqualTo(TypeRegistry.referenceEpisodicTtl());
    assertThat(episodic.forgetting()).isEqualTo(TypeRegistry.referenceEpisodicForgetting());
    var workflow = registry.spec("workflow").orElseThrow();
    assertThat(workflow.ttl()).isEqualTo(TtlPolicy.none());
    assertThat(workflow.forgetting()).isEqualTo(ForgettingPolicy.never());
  }

  @Test
  void ownConstantsSetAFixedLifetimeAndAHalfLifeWithAFloor() {
    var registry =
        TypeDecay.parse("semantic=ttl:P7D; episodic=half-life:PT24H,floor:0.1")
            .applyTo(TypeRegistry.withBuiltIns());

    var semantic = registry.spec("semantic").orElseThrow();
    assertThat(semantic.ttl().defaultTtl()).contains(Duration.ofDays(7));
    assertThat(semantic.ttl().maxTtl()).contains(Duration.ofDays(7));
    assertThat(semantic.ttl().extendOnAccess()).isFalse();
    assertThat(semantic.forgetting()).isEqualTo(ForgettingPolicy.never());
    var episodic = registry.spec("episodic").orElseThrow();
    assertThat(episodic.ttl()).isEqualTo(TtlPolicy.none());
    assertThat(episodic.forgetting().enabled()).isTrue();
    assertThat(episodic.forgetting().eviction()).isEqualTo(ForgettingPolicy.Eviction.DECAY_SCORE);
    assertThat(episodic.forgetting().decay().orElseThrow().halfLife())
        .isEqualTo(Duration.ofHours(24));
    assertThat(episodic.forgetting().minImportance()).isEqualTo(0.1);
  }

  @Test
  void theDescriptionIsCanonicalAndParsesBackToItself() {
    var decay = TypeDecay.parse(" workflow = reference ;semantic=ttl:P7D ");

    // Durations are canonical (Duration#toString), so two spellings of one lifetime are one value.
    assertThat(decay.describe()).isEqualTo("semantic=ttl:PT168H;workflow=reference");
    assertThat(TypeDecay.parse("semantic=ttl:PT168H;workflow=reference")).isEqualTo(decay);
    assertThat(TypeDecay.parse(decay.describe())).isEqualTo(decay);
  }

  @Test
  void aTypoStopsInsteadOfDecayingNothing() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> TypeDecay.parse("episodic=half-life:PT24H,flor:0.1"))
        .withMessageContaining("flor");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> TypeDecay.parse("episodic"))
        .withMessageContaining("type=");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> TypeDecay.parse("episodic=ttl:seven days"))
        .withMessageContaining("ttl");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> TypeDecay.parse("episodic=floor:0.1"))
        .withMessageContaining("half-life");
    // A half-life with no floor would retire nothing (maintenance retires only below a positive
    // floor) while /config reported a decay: refused rather than silently inert (review of #601).
    assertThatIllegalArgumentException()
        .isThrownBy(() -> TypeDecay.parse("episodic=half-life:PT1H"))
        .withMessageContaining("floor");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> TypeDecay.parse("episodic=half-life:PT1H,floor:0"))
        .withMessageContaining("floor");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> TypeDecay.parse("episodic=reference;episodic=ttl:P1D"))
        .withMessageContaining("twice");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> TypeDecay.parse("semantic=reference"))
        .withMessageContaining("episodic, workflow");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> TypeDecay.parse("ticket=ttl:P1D").applyTo(TypeRegistry.withBuiltIns()))
        .withMessageContaining("ticket");
  }

  /**
   * The issue's LifecycleTest: per-type decay changes recall eligibility only for the configured
   * types, and with the setting empty nothing changes (the AblationTest: the switch is observable).
   */
  @Test
  void decayChangesRecallEligibilityOnlyForTheConfiguredType() {
    var later = T0.plus(Duration.ofDays(8));

    assertThat(survivorsAfterMaintenance(TypeDecay.parse("episodic=ttl:P7D"), later))
        .containsExactly("fact");
    assertThat(survivorsAfterMaintenance(TypeDecay.none(), later))
        .containsExactlyInAnyOrder("episode", "fact");
    // Before the lifetime ends nothing is retired, setting or not.
    assertThat(survivorsAfterMaintenance(TypeDecay.parse("episodic=ttl:P7D"), T0.plusSeconds(60)))
        .containsExactlyInAnyOrder("episode", "fact");
  }

  private static List<String> survivorsAfterMaintenance(TypeDecay decay, Instant now) {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
      store.remember(
          MemoryRecord.create(
              "episode", SCOPE, "episodic", "Lunch with Kim.", Map.of("authority", "HUMAN"), T0),
          VECTOR);
      store.remember(
          MemoryRecord.create(
              "fact", SCOPE, "semantic", "Kim works at Acme.", Map.of("authority", "HUMAN"), T0),
          VECTOR);
      new LifecycleMaintenance(decay.applyTo(TypeRegistry.withBuiltIns()), "maintenance")
          .maintain(store, SCOPE, now);
      return store.recall(SCOPE, VECTOR, 10, MemoryFilter.any(), now).stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }
}
