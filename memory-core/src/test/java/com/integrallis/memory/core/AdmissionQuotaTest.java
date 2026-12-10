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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionQuota;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Admission quota bounds how many records a writer may add (#56), a defence against a compromised
 * identity flooding the store.
 */
class AdmissionQuotaTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant NOW = Instant.now();
  private static final AdmissionSettings SETTINGS = AdmissionSettings.defaults();
  private static final MemoryGovernor GOVERNOR = MemoryGovernor.none();

  private MemoryStore store() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(3),
        null,
        RetrievalSettings.defaults().semanticOnly());
  }

  private static MemoryRecord record(WriteAuthority authority, String content) {
    return MemoryRecord.create(
        java.util.UUID.randomUUID().toString(),
        SCOPE,
        MemoryType.SEMANTIC,
        content,
        Map.of("authority", authority.name()),
        NOW);
  }

  @Test
  void admitsUpToTheLimitThenRefuses() {
    try (var store = store()) {
      var quota = new InMemoryAdmissionQuota(2);
      store.admissionQuota(quota);

      var r1 =
          store.admit(
              record(WriteAuthority.HUMAN, "first"),
              new float[] {1, 0, 0},
              SETTINGS,
              GOVERNOR,
              NOW,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: writes the engine directly"));
      var r2 =
          store.admit(
              record(WriteAuthority.HUMAN, "second"),
              new float[] {0, 1, 0},
              SETTINGS,
              GOVERNOR,
              NOW,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: writes the engine directly"));
      var r3 =
          store.admit(
              record(WriteAuthority.HUMAN, "third"),
              new float[] {0, 0, 1},
              SETTINGS,
              GOVERNOR,
              NOW,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: writes the engine directly"));

      assertThat(r1).isInstanceOf(AdmissionDecision.Admitted.class);
      assertThat(r2).isInstanceOf(AdmissionDecision.Admitted.class);
      assertThat(r3)
          .isInstanceOf(AdmissionDecision.Refused.class)
          .satisfies(d -> assertThat(d.toString()).contains("quota exceeded"));

      assertThat(quota.count(AdmissionQuota.writerOf(SCOPE), SCOPE)).isEqualTo(2);
    }
  }

  @Test
  void theAuthorityAWriteClaimsDoesNotSplitTheWritersCounter() {
    // Per writer, not per role (#456 review): naming another authority is the same writer.
    try (var store = store()) {
      var quota = new InMemoryAdmissionQuota(1);
      store.admissionQuota(quota);

      var human =
          store.admit(
              record(WriteAuthority.HUMAN, "a"),
              new float[] {1, 0, 0},
              SETTINGS,
              GOVERNOR,
              NOW,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: writes the engine directly"));
      var agent =
          store.admit(
              record(WriteAuthority.AGENT, "b"),
              new float[] {0, 1, 0},
              SETTINGS,
              GOVERNOR,
              NOW,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: writes the engine directly"));

      assertThat(human).isInstanceOf(AdmissionDecision.Admitted.class);
      assertThat(agent).isInstanceOf(AdmissionDecision.Refused.class);
      assertThat(quota.count(AdmissionQuota.writerOf(SCOPE), SCOPE)).isEqualTo(1);
    }
  }

  @Test
  void eachSegmentHasItsOwnCounter() {
    try (var store = store()) {
      var quota = new InMemoryAdmissionQuota(1);
      store.admissionQuota(quota);

      var scope1 = MemoryScope.of("acme", "alice");
      var scope2 = MemoryScope.of("acme", "bob");
      var r1 =
          store.admit(
              MemoryRecord.create(
                  "a", scope1, MemoryType.SEMANTIC, "x", Map.of("authority", "HUMAN"), NOW),
              new float[] {1, 0, 0},
              SETTINGS,
              GOVERNOR,
              NOW,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: writes the engine directly"));
      var r2 =
          store.admit(
              MemoryRecord.create(
                  "b", scope1, MemoryType.SEMANTIC, "y", Map.of("authority", "HUMAN"), NOW),
              new float[] {0, 1, 0},
              SETTINGS,
              GOVERNOR,
              NOW,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: writes the engine directly"));
      var r3 =
          store.admit(
              MemoryRecord.create(
                  "c", scope2, MemoryType.SEMANTIC, "z", Map.of("authority", "HUMAN"), NOW),
              new float[] {0, 0, 1},
              SETTINGS,
              GOVERNOR,
              NOW,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: writes the engine directly"));

      assertThat(r1).isInstanceOf(AdmissionDecision.Admitted.class);
      assertThat(r2).isInstanceOf(AdmissionDecision.Refused.class);
      assertThat(r3).isInstanceOf(AdmissionDecision.Admitted.class);
    }
  }

  @Test
  void zeroLimitRefusesEveryAdmission() {
    try (var store = store()) {
      store.admissionQuota(new InMemoryAdmissionQuota(0));

      var r1 =
          store.admit(
              record(WriteAuthority.HUMAN, "first"),
              new float[] {1, 0, 0},
              SETTINGS,
              GOVERNOR,
              NOW,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: writes the engine directly"));

      assertThat(r1)
          .isInstanceOf(AdmissionDecision.Refused.class)
          .satisfies(d -> assertThat(d.toString()).contains("quota exceeded"));
    }
  }

  @Test
  void writersAndSegmentsThatConcatenateAlikeKeepSeparateCounts() {
    // Review of #477: the counter was keyed on writer + "|" + segmentKey, so writer "w|t1" in
    // tenant "x" and writer "w" in tenant "t1|x" shared a count.
    var quota = new InMemoryAdmissionQuota(5);
    var first = com.integrallis.memory.api.model.MemoryScope.of("x", "u");
    var second = com.integrallis.memory.api.model.MemoryScope.of("t1|x", "u");

    quota.record("w|t1", first);

    org.assertj.core.api.Assertions.assertThat(quota.count("w|t1", first)).isEqualTo(1);
    org.assertj.core.api.Assertions.assertThat(quota.count("w", second)).isZero();
  }

  @Test
  void concurrentDuplicatesAndNewTextShareOneQuota() throws Exception {
    try (var store = store();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
      var quota = new InMemoryAdmissionQuota(50);
      store.admissionQuota(quota);
      var seed = record(WriteAuthority.HUMAN, "held");
      store.remember(seed, new float[] {1, 0, 0});
      var start = new java.util.concurrent.CountDownLatch(1);
      var futures = new java.util.ArrayList<java.util.concurrent.Future<AdmissionDecision>>();
      for (var i = 0; i < 200; i++) {
        var index = i;
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return index % 2 == 0
                      ? store.countDuplicateAgainstQuota(
                          new AdmissionDecision.ExactDuplicate(seed, seed.id()))
                      : store.admit(
                          record(WriteAuthority.HUMAN, "new-" + index),
                          new float[] {0, 1, 0},
                          SETTINGS.withoutSemanticDedup(),
                          GOVERNOR,
                          NOW,
                          MemoryStore.CandidateAccess.system("test: concurrent quota accounting"));
                }));
      }
      start.countDown();
      var admitted = 0;
      for (var future : futures) {
        var decision = future.get(10, java.util.concurrent.TimeUnit.SECONDS);
        if (!(decision instanceof AdmissionDecision.Refused)) {
          admitted++;
        }
      }
      assertThat(admitted).isEqualTo(50);
      assertThat(quota.count(AdmissionQuota.writerOf(SCOPE), SCOPE)).isEqualTo(50);
    }
  }
}
