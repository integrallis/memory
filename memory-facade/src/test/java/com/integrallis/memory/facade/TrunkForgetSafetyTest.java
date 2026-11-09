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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.erasure.ForgetSelector;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.graph.ClaimGraph;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.core.graph.TrunkStrategy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #267, E128 arm (d), owner decision 2026-11-09: a claim removed through the facade, by {@link
 * Memory#invalidate} with {@code RETRACTED} (a {@code DELETE}) or by {@link Memory#forgetApply},
 * leaves no current trunk citing or narrating it. Every trunk that cited it is retired and written
 * again under the same anchor from its remaining claims, so the claims beside it stay covered. A
 * claim whose replacement was removed stays closed and is narrated without an end time. An erased
 * segment keeps no trunk at all.
 *
 * <p>Trunks are stored here the way the server's {@code POST /trunks} stores them; every assertion
 * reads the stored trunks' ids, {@code derivedFrom} and text.
 */
class TrunkForgetSafetyTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant LATER = T0.plusSeconds(86_400);

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[256];
          for (var word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              vector[Math.floorMod(word.hashCode(), 256)] += 1;
            }
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 256;
        }
      };

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(LATER, ZoneOffset.UTC)).build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private void claim(String id, String subject, String predicate, String object, int second) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(ClaimGraph.SUBJECT_KEY, subject);
    metadata.put(ClaimGraph.PREDICATE_KEY, predicate);
    metadata.put(ClaimGraph.OBJECT_KEY, object);
    metadata.put(WriteAuthority.KEY, WriteAuthority.HUMAN.name());
    memory.remember(
        SELF,
        MemoryRecord.create(
            id,
            JORDAN,
            "semantic",
            subject + " " + predicate + " " + object + ".",
            metadata,
            T0.plusSeconds(second)));
  }

  /** The family the trunks are built over: Igor's spouse, her death place, Igor's birth place. */
  private void family() {
    claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1);
    claim("death", "olga-of-kiev", "death-place", "Rodez", 2);
    claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 3);
  }

  /** Compacts and stores the segment's trunks as {@code POST /trunks} does. */
  private List<String> storeTrunks() {
    var written = new ArrayList<String>();
    for (var trunk :
        ClaimTrunk.compact(memory.engine(), JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER)) {
      var metadata = new LinkedHashMap<String, String>();
      metadata.put(Derivation.DERIVED_FROM_KEY, String.join(",", trunk.sourceIds()));
      metadata.put(ClaimTrunk.ANCHOR_KEY, trunk.anchor());
      metadata.put(WriteAuthority.KEY, WriteAuthority.CONSOLIDATION.name());
      var id = "trunk-" + UUID.randomUUID();
      memory.remember(
          SELF,
          MemoryRecord.create(
              id, JORDAN, ClaimTrunk.TRUNK_TYPE, trunk.narrative(), metadata, LATER),
          AdmissionSettings.defaults().withoutSemanticDedup());
      written.add(id);
    }
    return written;
  }

  private List<MemoryRecord> currentTrunks() {
    return memory.engine().records(JORDAN).stream()
        .filter(record -> ClaimTrunk.TRUNK_TYPE.equals(record.typeId()))
        .filter(record -> record.validity().isValidAt(LATER.plusSeconds(1)))
        .toList();
  }

  /** No current trunk cites the claim or states its triple on one line; the others stay covered. */
  private void assertForgetSafe(
      List<String> before, String removedId, String subject, String predicate, String object) {
    var current = currentTrunks();
    assertThat(current).isNotEmpty();
    var cited = new java.util.HashSet<String>();
    for (var trunk : current) {
      cited.addAll(Derivation.sourceIdsOf(trunk));
      assertThat(
              states(
                  trunk.content(),
                  trunk.metadata().get(ClaimTrunk.ANCHOR_KEY),
                  subject,
                  predicate,
                  object))
          .as("current trunk %s narrates %s", trunk.id(), removedId)
          .isFalse();
    }
    assertThat(cited).doesNotContain(removedId);
    assertThat(cited)
        .as("still-current claims each covered")
        .containsAll(Set.of("spouse", "birth"));
    // The trunks that cited it were retired and re-written: none of the stored ids is current.
    assertThat(current).extracting(MemoryRecord::id).doesNotContainAnyElementsOf(before);
    // Re-written under the same anchors.
    assertThat(current)
        .extracting(trunk -> trunk.metadata().get(ClaimTrunk.ANCHOR_KEY))
        .contains("igor-of-kiev");
  }

  @Test
  void aDeletedClaimLeavesNoCurrentTrunkCitingOrNarratingIt() {
    family();
    var before = storeTrunks();
    assertThat(currentTrunks())
        .anyMatch(trunk -> Derivation.sourceIdsOf(trunk).contains("death"))
        .anyMatch(trunk -> trunk.content().contains("death-place: Rodez"));

    assertThat(memory.invalidate(SELF, JORDAN, "death", InvalidationReason.RETRACTED)).isTrue();

    assertForgetSafe(before, "death", "olga-of-kiev", "death-place", "Rodez");
  }

  @Test
  void aForgottenClaimLeavesNoCurrentTrunkCitingOrNarratingIt() {
    family();
    var before = storeTrunks();

    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofPredicate("death-place"));
    assertThat(preview.ids()).containsExactly("death");
    memory.forgetApply(SELF, JORDAN, preview.previewId(), null, WriteAuthority.HUMAN, null);

    assertForgetSafe(before, "death", "olga-of-kiev", "death-place", "Rodez");
  }

  @Test
  void aClaimWhoseReplacementWasDeletedIsNarratedWithoutAnEndTime() {
    claim("olga", "igor-of-kiev", "spouse", "Olga of Kiev", 1);
    claim("nadia", "igor-of-kiev", "spouse", "Nadia of Kiev", 2);
    storeTrunks();
    assertThat(currentTrunks())
        .extracting(MemoryRecord::content)
        .anyMatch(text -> text.contains("Olga of Kiev [until 2026-03-01T00:00:02Z]"));

    memory.invalidate(SELF, JORDAN, "nadia", InvalidationReason.RETRACTED);

    var igor =
        currentTrunks().stream()
            .filter(t -> "igor-of-kiev".equals(t.metadata().get(ClaimTrunk.ANCHOR_KEY)))
            .findFirst()
            .orElseThrow();
    assertThat(igor.content())
        .contains("spouse: Olga of Kiev [not current]")
        .doesNotContain("[until", "Nadia");
    assertThat(Derivation.sourceIdsOf(igor)).containsExactly("olga");
    assertThat(memory.engine().get(JORDAN, "olga").orElseThrow().validity().isValidAt(LATER))
        .as("the earlier claim stays closed")
        .isFalse();
  }

  @Test
  void aClaimWhoseReplacementStandsKeepsItsEndTimeAfterAnotherDeletion() {
    claim("olga", "igor-of-kiev", "spouse", "Olga of Kiev", 1);
    claim("nadia", "igor-of-kiev", "spouse", "Nadia of Kiev", 2);
    claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 3);
    storeTrunks();

    memory.invalidate(SELF, JORDAN, "birth", InvalidationReason.RETRACTED);

    assertThat(currentTrunks())
        .extracting(MemoryRecord::content)
        .anyMatch(
            text ->
                text.contains(
                    "spouse: Olga of Kiev [until 2026-03-01T00:00:02Z], then Nadia of Kiev"
                        + " [current]"))
        .noneMatch(text -> text.contains("Novgorod"));
  }

  @Test
  void anErasedSegmentKeepsNoTrunk() {
    family();
    storeTrunks();

    memory.erase(SELF, JORDAN, "DSAR-267");

    assertThat(memory.engine().records(JORDAN)).isEmpty();
  }

  /** E128's strict check: a property line with this subject and predicate carries the object. */
  static boolean states(
      String narrative, String anchor, String subject, String predicate, String object) {
    var lines = narrative.split("\n");
    for (var i = 1; i < lines.length; i++) {
      var line = lines[i];
      if (!line.startsWith("  ") || !line.contains(": ")) {
        continue;
      }
      var body = line.substring(2);
      var head = body.substring(0, body.indexOf(": "));
      var space = head.lastIndexOf(' ');
      var lineSubject =
          space < 0 ? anchor : head.substring(0, space).toLowerCase(Locale.ROOT).replace(' ', '-');
      var linePredicate = space < 0 ? head : head.substring(space + 1);
      if (!lineSubject.equals(subject) || !linePredicate.equals(predicate)) {
        continue;
      }
      for (var value : body.substring(body.indexOf(": ") + 2).split(", then ", -1)) {
        if (value.replaceFirst(" \\[[^\\]]*\\]$", "").equals(object)) {
          return true;
        }
      }
    }
    return false;
  }
}
