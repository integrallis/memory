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
package com.integrallis.memory.server.access;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The start-up count of records raised above REPORTED with nothing recorded as raising them (#515
 * review): what a store written before raised trust was bound to a credential still holds.
 */
class TrustAuditTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private static void remember(Memory memory, String id, Map<String, String> extra) {
    var metadata = new HashMap<String, String>(Map.of("authority", "HUMAN"));
    metadata.putAll(extra);
    memory.remember(
        SELF, MemoryRecord.create(id, JORDAN, "semantic", "Note " + id + ".", metadata, T0));
  }

  @Test
  void countsOnlyRaisedRecordsWithNothingRecordedAsRaisingThem() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      remember(memory, "legacy", Map.of(Trust.TRUST_KEY, "AUTHORITATIVE"));
      remember(memory, "plain", Map.of());
      remember(
          memory,
          "credentialed",
          Map.of(Trust.TRUST_KEY, "AUTHORITATIVE", Trust.RAISED_BY_KEY, "crm"));
      remember(
          memory,
          "summary",
          Map.of(Trust.TRUST_KEY, "CORROBORATED", Derivation.DERIVED_FROM_KEY, "legacy"));
      assertThat(TrustAudit.of(memory.engine()).raisedWithoutCredential()).isEqualTo(1);

      // A verification by an authenticated verifier records what raised the memory.
      memory.verify(
          Principal.service("auditor", "acme", "jordan"),
          JORDAN,
          "plain",
          new Verification(
              "auditor", T0.plusSeconds(60), Trust.CORROBORATED, java.util.Optional.empty()));
      assertThat(memory.engine().get(JORDAN, "plain").orElseThrow().metadata())
          .containsEntry(Trust.RAISED_BY_KEY, "auditor");
      assertThat(TrustAudit.of(memory.engine()).raisedWithoutCredential()).isEqualTo(1);
    }
  }

  /**
   * #537 item 1: a thread that cannot be created or started leaves the audit {@code failed}, never
   * {@code pending} for ever, and {@link TrustAudit#start} does not throw.
   */
  @Test
  void aThreadThatCannotBeCreatedOrStartedLeavesTheAuditFailed() {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var noThread = TrustAudit.inBackground(memory.engine(), task -> null, count -> {});
      noThread.start();
      assertThat(noThread.report()).isEqualTo(TrustAudit.FAILED);

      var unstartable =
          TrustAudit.inBackground(
              memory.engine(),
              task ->
                  new Thread(task) {
                    @Override
                    public synchronized void start() {
                      throw new OutOfMemoryError("unable to create native thread");
                    }
                  },
              count -> {});
      unstartable.start();
      assertThat(unstartable.report()).isEqualTo(TrustAudit.FAILED);
    }
  }

  /** #537 item 3: a store closed before the count is a failed audit, not a count of 0. */
  @Test
  void aClosedStoreIsReportedFailedNotZero() throws Exception {
    var memory = Memory.builder().embedder(EMBEDDER).build();
    remember(memory, "legacy", Map.of(Trust.TRUST_KEY, "AUTHORITATIVE"));
    memory.close();

    var audit = TrustAudit.inBackground(memory.engine(), Thread.ofVirtual().factory(), c -> {});
    audit.start();
    var deadline = Instant.now().plusSeconds(30);
    while (audit.report().equals(TrustAudit.PENDING) && Instant.now().isBefore(deadline)) {
      Thread.sleep(10);
    }
    assertThat(audit.report()).isEqualTo(TrustAudit.FAILED);
    assertThat(TrustAudit.of(memory.engine()).report()).isEqualTo(TrustAudit.FAILED);
  }

  /** #537 item 1: a failure after the count (the log line throwing) does not discard the count. */
  @Test
  void aFailureAfterTheCountKeepsTheCount() throws Exception {
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      remember(memory, "legacy", Map.of(Trust.TRUST_KEY, "AUTHORITATIVE"));
      var audit =
          TrustAudit.inBackground(
              memory.engine(),
              Thread.ofVirtual().factory(),
              count -> {
                throw new IllegalStateException("log sink broke");
              });
      audit.start();
      var deadline = Instant.now().plusSeconds(30);
      while (audit.report().equals(TrustAudit.PENDING) && Instant.now().isBefore(deadline)) {
        Thread.sleep(10);
      }
      assertThat(audit.report()).isEqualTo("1");
    }
  }
}
