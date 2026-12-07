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

  /** The access of every section the tier derives over two sources, after a flush. */
  private static List<AccessPolicy> sectionsOf(AccessPolicy first, AccessPolicy second) {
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
    tier.flush(T0.plusSeconds(10));
    return backend.records.values().stream()
        .filter(record -> record.typeId().equals(Consolidation.SECTION_TYPE))
        .map(MemoryRecord::access)
        .toList();
  }

  @Test
  void aSummaryOfAnAgentsPrivateRecordsIsPrivateToThatAgent() {
    var sections = sectionsOf(AccessPolicy.ownedBy("planner"), AccessPolicy.ownedBy("planner"));

    assertThat(sections)
        .singleElement()
        .satisfies(
            access -> {
              assertThat(access.visibility()).isEqualTo(Visibility.PRIVATE);
              assertThat(access.ownerId()).contains("planner");
            });
  }

  @Test
  void recordsOfDifferentSensitivityAreCondensedApart() {
    // #630: one access policy per section, so a CONFIDENTIAL record never shares a section with
    // an INTERNAL one; each section carries its own records' sensitivity.
    var sections =
        sectionsOf(
            AccessPolicy.ownedBy("planner"),
            AccessPolicy.ownedBy("planner").withSensitivity(Sensitivity.CONFIDENTIAL));

    assertThat(sections)
        .extracting(AccessPolicy::sensitivity)
        .containsExactlyInAnyOrder(Sensitivity.INTERNAL, Sensitivity.CONFIDENTIAL);
  }

  @Test
  void onePrivateSourceAmongSegmentOnesIsCondensedApartAndEverySectionIsReadable() {
    // #628 made a section over both readable by no one; #630 condenses them apart.
    var sections = sectionsOf(AccessPolicy.defaults(), AccessPolicy.ownedBy("planner"));

    assertThat(sections)
        .containsExactlyInAnyOrder(AccessPolicy.defaults(), AccessPolicy.ownedBy("planner"));
    assertThat(sections).noneMatch(AccessPolicy::admitsNoOne);
  }

  @Test
  void privateSourcesOfTwoOwnersAreCondensedApartEachForItsOwner() {
    var sections = sectionsOf(AccessPolicy.ownedBy("planner"), AccessPolicy.ownedBy("coder"));

    assertThat(sections)
        .containsExactlyInAnyOrder(AccessPolicy.ownedBy("planner"), AccessPolicy.ownedBy("coder"));
  }

  @Test
  void aGrantSurvivesOnlyOnTheSectionOfTheRecordsThatCarryIt() {
    var reader = new AccessGrant("auditor", java.util.Set.of(Permission.READ));
    var both =
        sectionsOf(
            AccessPolicy.ownedBy("planner").withGrant(reader),
            AccessPolicy.ownedBy("planner").withGrant(reader));
    var one =
        sectionsOf(
            AccessPolicy.ownedBy("planner").withGrant(reader), AccessPolicy.ownedBy("planner"));

    assertThat(both)
        .singleElement()
        .satisfies(a -> assertThat(a.grantAllows("auditor", Permission.READ)).isTrue());
    assertThat(one)
        .extracting(a -> a.grantAllows("auditor", Permission.READ))
        .containsExactlyInAnyOrder(true, false);
  }

  @Test
  void sourcesVisibleToTheTenantGiveATenantVisibleSummary() {
    var tenant = AccessPolicy.defaults().withVisibility(Visibility.TENANT);
    assertThat(sectionsOf(tenant, tenant))
        .singleElement()
        .satisfies(a -> assertThat(a.visibility()).isEqualTo(Visibility.TENANT));
    assertThat(sectionsOf(tenant, AccessPolicy.defaults()))
        .extracting(AccessPolicy::visibility)
        .containsExactlyInAnyOrder(Visibility.TENANT, Visibility.SEGMENT);
  }

  @Test
  void oneOwnerPrivateRecordAmongSixtyFourLeavesEverySegmentLevelReadable() {
    // The review of #630's probe: one ownedBy("planner") record at position 9 of 64 made 8 of 9
    // globals readable by no one before the tier split by access. Now no section, arc or global is
    // readable by no one, and the segment's globals stay readable by the segment.
    var backend = new MapBackend();
    var tier =
        new Consolidation(
            backend, (texts, instruction) -> "DIGEST of " + texts.size(), SCOPE, 4, 2, "tier");
    for (var i = 0; i < 64; i++) {
      var id = "src" + i;
      var access = i == 9 ? AccessPolicy.ownedBy("planner") : AccessPolicy.defaults();
      backend.records.put(
          id,
          MemoryRecord.create(
                  id, SCOPE, MemoryType.SEMANTIC, "note " + i, Map.of(), T0.plusSeconds(i))
              .withAccess(access));
      tier.onSourceStored(id, T0.plusSeconds(i));
    }
    tier.flush(T0.plusSeconds(65));

    var summaries =
        backend.records.values().stream()
            .filter(record -> record.typeId().startsWith("summary."))
            .toList();
    assertThat(summaries).isNotEmpty().noneMatch(record -> record.access().admitsNoOne());
    var globals =
        summaries.stream()
            .filter(record -> record.typeId().equals(Consolidation.GLOBAL_TYPE))
            .map(MemoryRecord::access)
            .toList();
    assertThat(globals).contains(AccessPolicy.defaults(), AccessPolicy.ownedBy("planner"));
    assertThat(globals.stream().filter(AccessPolicy.defaults()::equals).count())
        .isGreaterThanOrEqualTo(globals.size() - 1L);
  }
}
