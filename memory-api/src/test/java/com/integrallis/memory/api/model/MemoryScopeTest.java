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
package com.integrallis.memory.api.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import org.junit.jupiter.api.Test;

/**
 * Specification for {@link MemoryScope}. The segment — {@code (tenant, scope)} — is the partition
 * identity, so its key must be stable and unambiguous.
 */
class MemoryScopeTest {

  @Test
  void of_requiresTenantAndScope_andLeavesAgentAndSessionUnset() {
    var scope = MemoryScope.of("acme", "jordan");

    assertThat(scope.tenantId()).isEqualTo("acme");
    assertThat(scope.scopeId()).isEqualTo("jordan");
    assertThat(scope.agentId()).isEmpty();
    assertThat(scope.sessionId()).isEmpty();
  }

  @Test
  void withAgentAndSession_refineWithoutChangingTheSegment() {
    var base = MemoryScope.of("acme", "jordan");

    var refined = base.withAgent("support-bot").withSession("run-42");

    assertThat(refined.agentId()).contains("support-bot");
    assertThat(refined.sessionId()).contains("run-42");
    // The segment is what partitions storage; an agent or session never splits it.
    assertThat(refined.segmentKey()).isEqualTo(base.segmentKey());
    assertThat(base.agentId()).isEmpty(); // original unchanged
  }

  @Test
  void segmentKey_isDerivedFromTenantAndScopeOnly() {
    var jordan = MemoryScope.of("acme", "jordan");
    var sam = MemoryScope.of("acme", "sam");
    var otherTenant = MemoryScope.of("globex", "jordan");

    assertThat(jordan.segmentKey()).isNotEqualTo(sam.segmentKey());
    assertThat(jordan.segmentKey()).isNotEqualTo(otherTenant.segmentKey());
  }

  @Test
  void segmentKey_isUnambiguousAcrossPartBoundaries() {
    // Tenant "a:b" + scope "c" must not collide with tenant "a" + scope "b:c".
    var first = MemoryScope.of("a:b", "c");
    var second = MemoryScope.of("a", "b:c");

    assertThat(first.segmentKey()).isNotEqualTo(second.segmentKey());
  }

  @Test
  void sameSegment_recognisesScopesThatSharePartitioning() {
    var one = MemoryScope.of("acme", "jordan").withAgent("bot-a");
    var two = MemoryScope.of("acme", "jordan").withAgent("bot-b");
    var elsewhere = MemoryScope.of("acme", "sam");

    // Two agents serving the same user share a segment — that is what lets them see each
    // other's memories without a cross-partition read.
    assertThat(one.sameSegment(two)).isTrue();
    assertThat(one.sameSegment(elsewhere)).isFalse();
  }

  @Test
  void segment_dropsAgentAndSessionNarrowing() {
    var narrowed = MemoryScope.of("acme", "jordan").withAgent("bot").withSession("run-1");

    var segment = narrowed.segment();

    assertThat(segment.agentId()).isEmpty();
    assertThat(segment.sessionId()).isEmpty();
    assertThat(segment.segmentKey()).isEqualTo(narrowed.segmentKey());
  }

  @Test
  void segment_ofAnAlreadyUnnarrowedScopeReturnsItself() {
    var plain = MemoryScope.of("acme", "jordan");

    assertThat(plain.segment()).isSameAs(plain);
  }

  @Test
  void construction_rejectsBlankTenantOrScope() {
    assertThatIllegalArgumentException().isThrownBy(() -> MemoryScope.of(" ", "jordan"));
    assertThatIllegalArgumentException().isThrownBy(() -> MemoryScope.of("acme", " "));
  }

  @Test
  void refinements_rejectBlankValues() {
    var scope = MemoryScope.of("acme", "jordan");

    assertThatIllegalArgumentException().isThrownBy(() -> scope.withAgent(" "));
    assertThatIllegalArgumentException().isThrownBy(() -> scope.withSession(" "));
  }

  @Test
  void construction_rejectsNulls() {
    assertThatNullPointerException().isThrownBy(() -> MemoryScope.of(null, "jordan"));
    assertThatNullPointerException().isThrownBy(() -> MemoryScope.of("acme", null));
    assertThatNullPointerException()
        .isThrownBy(() -> MemoryScope.of("acme", "jordan").withAgent(null));
  }

  @Test
  void valueEqualityAndHashCode() {
    var a = MemoryScope.of("acme", "jordan").withAgent("bot");
    var b = MemoryScope.of("acme", "jordan").withAgent("bot");

    assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
  }
}
