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
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.security.Visibility;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.core.graph.TrunkStrategy;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A trunk restates the claims it narrates, so it is readable only as widely as the narrowest of
 * them (PR #451 final check, the rule #477 applies to summaries): the highest sensitivity and the
 * most restrictive visibility of its claims. Before this, a trunk was written with the default
 * policy, so a CONFIDENTIAL claim's text landed in a trunk any agent acting for the user could
 * read.
 */
class TrunkInheritsItsClaimsAccessTest {

  static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  static final Principal USER = Principal.user("jordan", "acme");
  static final Principal AGENT = Principal.agent("helper", "acme", "jordan");
  static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  static final Embedder EMBEDDER =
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

  private static MemoryRecord claim(String id, String text, String predicate, String object) {
    return MemoryRecord.create(
        id,
        JORDAN,
        "semantic",
        text,
        Map.of("authority", "AGENT", "subject", "acme", "predicate", predicate, "object", object),
        T0);
  }

  @Test
  void aTrunkOverAConfidentialClaimIsConfidentialAndAnUnclearedAgentCannotReadIt() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(USER, claim("open", "Acme is based in Leeds.", "based-in", "Leeds"));
      memory.remember(
          USER,
          claim("secret", "Acme is negotiating to acquire Globex.", "acquiring", "Globex")
              .withAccess(AccessPolicy.defaults().withSensitivity(Sensitivity.CONFIDENTIAL)));

      var written = memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, T0);
      assertThat(written).isNotEmpty();

      var trunks =
          memory.engine().records(JORDAN).stream()
              .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
              .filter(r -> r.content().contains("Globex"))
              .toList();
      assertThat(trunks).isNotEmpty();
      for (var trunk : trunks) {
        assertThat(trunk.access().sensitivity()).isEqualTo(Sensitivity.CONFIDENTIAL);
        assertThat(trunk.access().visibility()).isEqualTo(Visibility.SEGMENT);
        // Unreadable reads as absent (owner decision on the #469 review, superseding #83's
        // refusal).
        assertThat(memory.get(AGENT, JORDAN, trunk.id())).isEmpty();
        assertThat(memory.get(USER, JORDAN, trunk.id())).isPresent();
      }
    }
  }

  @Test
  void aTrunkOverDefaultClaimsKeepsTheDefaultPolicy() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(USER, claim("a", "Acme is based in Leeds.", "based-in", "Leeds"));
      memory.remember(USER, claim("b", "Acme employs Bob.", "employs", "Bob"));
      memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, T0);
      var trunks =
          memory.engine().records(JORDAN).stream()
              .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
              .toList();
      assertThat(trunks).isNotEmpty();
      trunks.forEach(t -> assertThat(t.access()).isEqualTo(AccessPolicy.defaults()));
    }
  }

  @Test
  void claimsWhoseAccessMeetsInNobodyAreNotNarratedTogether() {
    // #628: kim's PRIVATE claim and a segment claim meet in a policy no one can read (kim may be
    // an agent acting for someone else, who cannot read the segment claim). A trunk over both
    // would be invisible to every reader, so the rebuild narrates neither into it.
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(USER, claim("open", "Acme is based in Leeds.", "based-in", "Leeds"));
      memory.remember(
          Principal.agent("kim", "acme", "jordan"),
          claim("mine", "Acme is negotiating to acquire Globex.", "acquiring", "Globex")
              .withAccess(AccessPolicy.ownedBy("kim")));

      memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, T0);

      var trunks =
          memory.engine().records(JORDAN).stream()
              .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
              .toList();
      assertThat(trunks).noneMatch(trunk -> trunk.access().admitsNoOne());
      assertThat(trunks)
          .noneMatch(
              trunk ->
                  com.integrallis.memory.api.model.Derivation.sourceIdsOf(trunk).contains("mine")
                      && com.integrallis.memory.api.model.Derivation.sourceIdsOf(trunk)
                          .contains("open"));
    }
  }

  private static List<MemoryRecord> currentTrunks(Memory memory, java.time.Instant at) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
        .filter(r -> r.validity().isValidAt(at))
        .toList();
  }

  private static List<String> sources(MemoryRecord trunk) {
    return com.integrallis.memory.api.model.Derivation.sourceIdsOf(trunk);
  }

  @Test
  void oneRestrictedClaimDoesNotDropTheEntitysOpenClaimsFromTheirTrunk() {
    // Review of #630 (F2): claims are partitioned by access before they are narrated, as the tier
    // splits by access, so kim's private claim gets a trunk of its own (if the curator may write
    // it) and the open claims about the same entity keep theirs, readable by the segment.
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(USER, claim("open", "Acme is based in Leeds.", "based-in", "Leeds"));
      memory.remember(USER, claim("open2", "Acme employs Bob.", "employs", "Bob"));
      memory.remember(
          Principal.agent("kim", "acme", "jordan"),
          claim("mine", "Acme is negotiating to acquire Globex.", "acquiring", "Globex")
              .withAccess(AccessPolicy.ownedBy("kim")));

      memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, T0);

      var trunks = currentTrunks(memory, T0);
      assertThat(trunks)
          .anySatisfy(
              trunk -> {
                assertThat(sources(trunk)).contains("open", "open2").doesNotContain("mine");
                assertThat(trunk.access()).isEqualTo(AccessPolicy.defaults());
              });
      assertThat(trunks)
          .allSatisfy(
              trunk ->
                  assertThat(
                          sources(trunk).stream()
                              .map(id -> memory.engine().get(JORDAN, id).orElseThrow().access())
                              .distinct())
                      .hasSize(1));
    }
  }

  @Test
  void aTrunkTheCuratorMayNotWriteIsSkippedAndTheRebuildCompletes() {
    // Review of #630 (F4): all of an entity's claims are kim's, so its trunk is readable (by kim)
    // but the curator may not write it. The rebuild used to throw at that trunk after retiring the
    // others, leaving them retired with no replacement.
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var kim = Principal.agent("kim", "acme", "jordan");
      memory.remember(
          USER,
          MemoryRecord.create(
              "w1",
              JORDAN,
              "semantic",
              "Widgets are blue.",
              Map.of(
                  "authority",
                  "AGENT",
                  "subject",
                  "widgets",
                  "predicate",
                  "color",
                  "object",
                  "blue"),
              T0));
      memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, T0);
      memory.remember(
          kim,
          claim("k1", "Acme is acquiring Globex.", "acquiring", "Globex")
              .withAccess(AccessPolicy.ownedBy("kim")));
      var later = T0.plusSeconds(10);

      memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, later);

      var trunks = currentTrunks(memory, later.plusSeconds(1));
      assertThat(trunks).anySatisfy(trunk -> assertThat(sources(trunk)).containsExactly("w1"));
      assertThat(trunks).noneMatch(trunk -> sources(trunk).contains("k1"));
    }
  }

  /** A trunk written straight to the engine, as an earlier rebuild or main's meet left it. */
  private static void legacyTrunk(
      Memory memory, List<String> sources, AccessPolicy access, String id) {
    var template =
        memory.engine().records(JORDAN).stream()
            .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
            .findFirst()
            .orElseThrow();
    var metadata = new java.util.LinkedHashMap<>(template.metadata());
    metadata.put(
        com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, String.join(",", sources));
    var record =
        MemoryRecord.create(
                id,
                JORDAN,
                ClaimTrunk.TRUNK_TYPE,
                template.content() + " " + id,
                metadata,
                T0.plusSeconds(1))
            .withAccess(access);
    memory
        .engine()
        .admit(
            record,
            EMBEDDER.embed(record.content()),
            com.integrallis.memory.api.admission.AdmissionSettings.defaults()
                .withoutSemanticDedup(),
            com.integrallis.memory.api.admission.MemoryGovernor.none(),
            T0.plusSeconds(1),
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system("test: a legacy trunk"));
  }

  @Test
  void
      aRebuildLeavesATrunkTheCuratorReadsButMayNotWriteCurrentAndRetiresNothingWithoutAReplacement() {
    // Review 2 of #630 (F3): the retirement loop ran before any write check, and retiring a trunk
    // the curator reads (through a grant) but may not write threw, after the open trunk was
    // already retired with no replacement.
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(USER, claim("open", "Acme is based in Leeds.", "based-in", "Leeds"));
      memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, T0);
      var access =
          new AccessPolicy(
              Visibility.PRIVATE,
              Sensitivity.INTERNAL,
              java.util.Optional.of("kim"),
              List.of(
                  new com.integrallis.memory.api.security.AccessGrant(
                      "jordan",
                      java.util.Set.of(com.integrallis.memory.api.security.Permission.READ))));
      memory.remember(
          Principal.agent("kim", "acme", "jordan"),
          claim("k1", "Acme is acquiring Globex.", "acquiring", "Globex").withAccess(access));
      legacyTrunk(memory, List.of("k1"), access, "trunk-kim");
      var later = T0.plusSeconds(10);

      memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, later);

      var trunks = currentTrunks(memory, later.plusSeconds(1));
      assertThat(trunks).anySatisfy(trunk -> assertThat(sources(trunk)).containsExactly("open"));
      assertThat(trunks).extracting(MemoryRecord::id).contains("trunk-kim");
    }
  }

  @Test
  void deletingAClaimALegacyMixedTrunkCitesNeverThrowsAndReDerivesWhatTheCallerMayWrite() {
    // Review 2 of #630 (F3): rederiveCiting had no write check, so the replacement for kim's group
    // of a trunk main's meet wrote over open claims and kim's threw at the caller's admission,
    // after the caller's own deletion had succeeded.
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(USER, claim("open", "Acme is based in Leeds.", "based-in", "Leeds"));
      memory.remember(USER, claim("open2", "Acme employs Bob.", "employs", "Bob"));
      memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, T0);
      memory.remember(
          Principal.agent("kim", "acme", "jordan"),
          claim("k1", "Acme is acquiring Globex.", "acquiring", "Globex")
              .withAccess(AccessPolicy.ownedBy("kim")));
      legacyTrunk(memory, List.of("open", "open2", "k1"), AccessPolicy.ownedBy("kim"), "trunk-old");

      assertThat(
              memory.invalidate(
                  USER,
                  JORDAN,
                  "open",
                  com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED))
          .isTrue();

      var trunks = currentTrunks(memory, java.time.Instant.now().plusSeconds(60));
      assertThat(trunks).noneMatch(trunk -> sources(trunk).contains("open"));
      assertThat(trunks).anySatisfy(trunk -> assertThat(sources(trunk)).containsExactly("open2"));
    }
  }

  @Test
  void supersedingAClaimALegacyMixedTrunkCitesNeverThrows() {
    // Review of #645: the supersede path re-derived a trunk over open claims and kim's PRIVATE one
    // as one record, so the caller's admission threw after its own write had committed, and the
    // legacy trunk was already retired with no replacement. A trunk the caller may not rewrite in
    // full is left current, never retired part way.
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(USER, claim("open", "Acme is based in Leeds.", "based-in", "Leeds"));
      memory.remember(USER, claim("open2", "Acme employs Bob.", "employs", "Bob"));
      memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, T0);
      memory.remember(
          Principal.agent("kim", "acme", "jordan"),
          claim("k1", "Acme is acquiring Globex.", "acquiring", "Globex")
              .withAccess(AccessPolicy.ownedBy("kim")));
      legacyTrunk(memory, List.of("open", "open2", "k1"), AccessPolicy.ownedBy("kim"), "trunk-old");

      var decision =
          memory.supersede(
              USER,
              JORDAN,
              "open",
              null,
              claim("open-v2", "Acme moved to York.", "based-in", "York"));

      assertThat(decision)
          .isNotInstanceOf(com.integrallis.memory.api.admission.AdmissionDecision.Refused.class);
      var trunks = currentTrunks(memory, java.time.Instant.now().plusSeconds(60));
      assertThat(trunks).extracting(MemoryRecord::id).contains("trunk-old");
      assertThat(trunks)
          .anySatisfy(trunk -> assertThat(sources(trunk)).contains("open-v2", "open2"));
    }
  }

  @Test
  void aLegacyMixedTrunkTheCallerMayNotRewriteInFullIsNeverRetiredPartWay() {
    // Review of #645: with the legacy trunk the only one over the open claims, its open group's
    // replacement would be admitted, and retiring it would drop kim's claim from every trunk. It
    // stays current, and nothing is written for it.
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(USER, claim("open", "Acme is based in Leeds.", "based-in", "Leeds"));
      memory.remember(USER, claim("open2", "Acme employs Bob.", "employs", "Bob"));
      memory.rebuildTrunks(USER, JORDAN, TrunkStrategy.fixed(1), 1, 50, T0);
      memory.remember(
          Principal.agent("kim", "acme", "jordan"),
          claim("k1", "Acme is acquiring Globex.", "acquiring", "Globex")
              .withAccess(AccessPolicy.ownedBy("kim")));
      legacyTrunk(memory, List.of("open", "open2", "k1"), AccessPolicy.ownedBy("kim"), "trunk-old");
      for (var trunk : currentTrunks(memory, T0.plusSeconds(2))) {
        if (!trunk.id().equals("trunk-old")) {
          memory
              .engine()
              .invalidate(
                  JORDAN,
                  trunk.id(),
                  com.integrallis.memory.api.temporal.InvalidationClaim.of(
                      T0.plusSeconds(2),
                      com.integrallis.memory.api.temporal.InvalidationReason.SOURCE_RETIRED,
                      "test",
                      T0.plusSeconds(2)));
        }
      }

      memory.supersede(
          USER, JORDAN, "open", null, claim("open-v2", "Acme moved to York.", "based-in", "York"));

      var trunks = currentTrunks(memory, java.time.Instant.now().plusSeconds(60));
      assertThat(trunks).extracting(MemoryRecord::id).containsExactly("trunk-old");
    }
  }
}
