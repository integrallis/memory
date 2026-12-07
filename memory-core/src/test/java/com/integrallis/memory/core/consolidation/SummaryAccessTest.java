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
package com.integrallis.memory.core.consolidation;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.AccessGrant;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Permission;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.security.Visibility;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Review of #477: a summary restates its sources, so it is readable only as widely as the most
 * restrictive of them. It already took their highest sensitivity; it now also takes the narrowest
 * visibility, so a summary of an agent's PRIVATE record is not SEGMENT-visible. At the library
 * level, because the server never sets PRIVATE.
 */
class SummaryAccessTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

  /** A store as a map: what the tier reads and what it writes. */
  private static final class MapBackend implements Consolidation.Backend {
    final Map<String, MemoryRecord> records = new LinkedHashMap<>();

    @Override
    public Optional<MemoryRecord> get(String id) {
      return Optional.ofNullable(records.get(id));
    }

    @Override
    public long erasureEpoch() {
      return 0;
    }

    @Override
    public String admit(MemoryRecord record, long readEpoch) {
      records.put(record.id(), record);
      return record.id();
    }

    @Override
    public void invalidate(String id, InvalidationClaim claim) {}

    @Override
    public List<MemoryRecord> records() {
      return List.copyOf(records.values());
    }
  }

  private static AccessPolicy summaryOf(AccessPolicy first, AccessPolicy second) {
    var backend = new MapBackend();
    var tier =
        new Consolidation(
            backend, (texts, instruction) -> "DIGEST of " + texts.size(), SCOPE, 2, 2, "tier");
    var i = 0;
    for (var access : List.of(first, second)) {
      var id = "src" + i;
      backend.records.put(
          id,
          MemoryRecord.create(
                  id, SCOPE, MemoryType.SEMANTIC, "Source note " + i, Map.of(), T0.plusSeconds(i))
              .withAccess(access));
      tier.onSourceStored(id, T0.plusSeconds(i));
      i++;
    }
    return backend.records.values().stream()
        .filter(record -> record.typeId().equals(Consolidation.SECTION_TYPE))
        .findFirst()
        .orElseThrow()
        .access();
  }

  @Test
  void aSummaryOfAnAgentsPrivateRecordsIsPrivateToThatAgent() {
    var access =
        summaryOf(
            AccessPolicy.ownedBy("planner"),
            AccessPolicy.ownedBy("planner").withSensitivity(Sensitivity.CONFIDENTIAL));

    assertThat(access.visibility()).isEqualTo(Visibility.PRIVATE);
    assertThat(access.ownerId()).contains("planner");
    assertThat(access.sensitivity()).isEqualTo(Sensitivity.CONFIDENTIAL);
  }

  @Test
  void onePrivateSourceAmongSegmentOnesMakesASummaryNoOneCanRead() {
    // #628: PRIVATE to planner was wider than the meet. planner by id need not act for the
    // segment's subject, and an agent named planner acting for someone else could read the
    // segment source's text through the summary. The tier's sections are additive (their sources
    // stay current and readable), so the section is written, readable by no one.
    var access = summaryOf(AccessPolicy.defaults(), AccessPolicy.ownedBy("planner"));

    assertThat(access.admitsNoOne()).isTrue();
  }

  @Test
  void privateSourcesOfTwoOwnersAreReadableByNeither() {
    var access = summaryOf(AccessPolicy.ownedBy("planner"), AccessPolicy.ownedBy("coder"));

    assertThat(access.visibility()).isEqualTo(Visibility.SHARED);
    assertThat(access.grants()).isEmpty();
  }

  @Test
  void aGrantSurvivesOnlyWhenEverySourceCarriesIt() {
    var reader = new AccessGrant("auditor", java.util.Set.of(Permission.READ));
    var both =
        summaryOf(
            AccessPolicy.ownedBy("planner").withGrant(reader),
            AccessPolicy.ownedBy("planner").withGrant(reader));
    var one =
        summaryOf(
            AccessPolicy.ownedBy("planner").withGrant(reader), AccessPolicy.ownedBy("planner"));

    assertThat(both.grantAllows("auditor", Permission.READ)).isTrue();
    assertThat(one.grantAllows("auditor", Permission.READ)).isFalse();
  }

  @Test
  void sourcesVisibleToTheTenantGiveATenantVisibleSummary() {
    var tenant = AccessPolicy.defaults().withVisibility(Visibility.TENANT);
    assertThat(summaryOf(tenant, tenant).visibility()).isEqualTo(Visibility.TENANT);
    assertThat(summaryOf(tenant, AccessPolicy.defaults()).visibility())
        .isEqualTo(Visibility.SEGMENT);
  }
}
