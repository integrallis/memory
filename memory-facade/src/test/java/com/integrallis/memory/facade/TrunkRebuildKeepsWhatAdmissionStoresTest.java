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
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.temporal.TemporalValidity;
import com.integrallis.memory.core.graph.ClaimGraph;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.core.graph.TrunkStrategy;
import com.integrallis.memory.security.PiiHandling;
import com.integrallis.memory.security.PiiProtector;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * #840, review of #845: a rebuild keeps a stored trunk only when it is what admission would store
 * now. A trunk stored before the PII detector found something in it is re-admitted under the policy
 * (annotated and raised, or redacted), never kept as it was; a trunk with a finding is kept when
 * nothing changed, rather than written again on every rebuild; and each field of the comparison, on
 * its own, decides it.
 */
class TrunkRebuildKeepsWhatAdmissionStoresTest {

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

  private static MemoryRecord claim(
      String id, String subject, String predicate, String object, int second) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(ClaimGraph.SUBJECT_KEY, subject);
    metadata.put(ClaimGraph.PREDICATE_KEY, predicate);
    metadata.put(ClaimGraph.OBJECT_KEY, object);
    metadata.put(WriteAuthority.KEY, WriteAuthority.HUMAN.name());
    return MemoryRecord.create(
        id,
        JORDAN,
        "semantic",
        subject + " " + predicate + " " + object + ".",
        metadata,
        T0.plusSeconds(second));
  }

  private static List<MemoryRecord> currentTrunks(Memory memory) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

  /** A protector that finds "Novgorod" as PII once switched on; nothing before. */
  private static PiiProtector flipping(AtomicBoolean on) {
    return text -> {
      if (!on.get()) {
        return List.of();
      }
      var out = new java.util.ArrayList<PiiProtector.Finding>();
      for (var at = text.indexOf("Novgorod"); at >= 0; at = text.indexOf("Novgorod", at + 1)) {
        out.add(
            new PiiProtector.Finding(
                PiiProtector.PiiType.NATIONAL_ID, at, at + "Novgorod".length()));
      }
      return out;
    };
  }

  /**
   * The PII policy a trunk admission applies must hold for the current trunk after a rebuild, even
   * when the detector found nothing at the trunk's first build (detector upgrade / new protector).
   */
  @Test
  void annotatePolicyAppliesToTheCurrentTrunkAfterADetectorChange() {
    var on = new AtomicBoolean(false);
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .piiProtector(flipping(on))
            .piiHandling(PiiHandling.ANNOTATE)
            .build()) {
      memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      memory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      assertThat(currentTrunks(memory))
          .isNotEmpty()
          .allMatch(t -> !t.metadata().containsKey("pii"));
      on.set(true);
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER.plusSeconds(60));
      var current = currentTrunks(memory);
      assertThat(current).isNotEmpty();
      for (var trunk : current) {
        if (trunk.content().contains("Novgorod")) {
          assertThat(trunk.metadata()).as(trunk.content()).containsKey("pii");
          assertThat(trunk.access().sensitivity()).isEqualTo(Sensitivity.CONFIDENTIAL);
        }
      }
    }
  }

  @Test
  void redactPolicyAppliesToTheCurrentTrunkAfterADetectorChange() {
    var on = new AtomicBoolean(false);
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .piiProtector(flipping(on))
            .piiHandling(PiiHandling.REDACT)
            .build()) {
      memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      memory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      on.set(true);
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER.plusSeconds(60));
      assertThat(currentTrunks(memory))
          .isNotEmpty()
          .extracting(MemoryRecord::content)
          .noneMatch(text -> text.contains("Novgorod"));
    }
  }

  /**
   * A claim whose validity ends between two rebuilds: same derivedFrom, same access, only the
   * narration ("[current]" vs an interval) changes. The second rebuild must not keep the first
   * rendering. Kills a key that drops the content.
   */
  @Test
  void aNarrationThatChangesOnlyWithTimeIsNotKept() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      var ends = LATER.plusSeconds(3600);
      memory.remember(
          SELF,
          claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1)
              .withValidity(TemporalValidity.of(T0, ends, T0.plusSeconds(1), Instant.MAX)));
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      var first = currentTrunks(memory);
      assertThat(first)
          .extracting(MemoryRecord::content)
          .anyMatch(t -> t.contains("Olga of Kiev [current]"));
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, ends.plusSeconds(3600));
      assertThat(currentTrunks(memory))
          .extracting(MemoryRecord::content)
          .noneMatch(t -> t.contains("Olga of Kiev [current]"));
    }
  }

  /** Under ANNOTATE a trunk with a finding is annotated once and then kept, not rewritten. */
  @Test
  void anAnnotatedTrunkIsKeptAcrossRebuildsOverUnchangedClaims() {
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .piiProtector(flipping(new AtomicBoolean(true)))
            .piiHandling(PiiHandling.ANNOTATE)
            .build()) {
      memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      memory.remember(SELF, claim("birth", "igor-of-kiev", "birth-place", "Novgorod", 2));
      var first = memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      assertThat(currentTrunks(memory)).anyMatch(t -> t.metadata().containsKey("pii"));
      var stored = memory.engine().records(JORDAN).size();
      for (var i = 1; i <= 3; i++) {
        assertThat(
                memory.rebuildTrunks(
                    SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER.plusSeconds(60L * i)))
            .containsExactlyElementsOf(first);
      }
      assertThat(memory.engine().records(JORDAN)).hasSize(stored);
    }
  }

  /** A stored trunk from a real rebuild, the base each key-field case varies one field of. */
  private static MemoryRecord storedTrunk() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.remember(SELF, claim("spouse", "igor-of-kiev", "spouse", "Olga of Kiev", 1));
      memory.rebuildTrunks(SELF, JORDAN, TrunkStrategy.fixed(3), 3, 40, LATER);
      return currentTrunks(memory).getFirst();
    }
  }

  @Test
  void theNarrationAloneDecidesTheComparison() {
    var trunk = storedTrunk();
    assertThat(Memory.sameTrunkKey(trunk.withContent(trunk.content() + " ")))
        .isNotEqualTo(Memory.sameTrunkKey(trunk));
  }

  @Test
  void theAccessAloneDecidesTheComparison() {
    var trunk = storedTrunk();
    var raised =
        trunk.withAccess(
            new com.integrallis.memory.api.security.AccessPolicy(
                trunk.access().visibility(),
                Sensitivity.CONFIDENTIAL,
                trunk.access().ownerId(),
                trunk.access().grants()));
    assertThat(raised.access()).isNotEqualTo(trunk.access());
    assertThat(Memory.sameTrunkKey(raised)).isNotEqualTo(Memory.sameTrunkKey(trunk));
  }

  @Test
  void aMetadataValueAloneDecidesTheComparison() {
    var trunk = storedTrunk();
    assertThat(Memory.sameTrunkKey(trunk.withMetadata("pii", "NATIONAL_ID")))
        .isNotEqualTo(Memory.sameTrunkKey(trunk));
    assertThat(
            Memory.sameTrunkKey(
                trunk.withMetadata(
                    com.integrallis.memory.api.provenance.EngineProvenance.RESTATES_AGENTS,
                    "agent-x")))
        .isNotEqualTo(Memory.sameTrunkKey(trunk));
  }

  @Test
  void theWriterIdAndValidityDoNotDecideIt() {
    var trunk = storedTrunk();
    var rewritten =
        new MemoryRecord(
                "trunk-other",
                trunk.scope(),
                trunk.typeId(),
                trunk.content(),
                trunk.metadata(),
                trunk.validity(),
                trunk.lastAccessedAt(),
                trunk.accessCount(),
                trunk.importance(),
                trunk.access())
            .withMetadata(com.integrallis.memory.api.provenance.Authorship.WRITER, "someone-else")
            .withValidity(TemporalValidity.of(LATER, Instant.MAX, LATER, Instant.MAX));
    assertThat(Memory.sameTrunkKey(rewritten)).isEqualTo(Memory.sameTrunkKey(trunk));
  }
}
