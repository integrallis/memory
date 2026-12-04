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
package com.integrallis.memory.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #23: a per-principal attachment fixes whether a scope is writable, enforced by the store's
 * secured face rather than only by a surface, and the same on every index implementation.
 */
class AttachmentConformanceTest {

  private static final MemoryScope RUNBOOK = MemoryScope.of("acme", "runbook");
  private static final MemoryScope WORK = MemoryScope.of("acme", "work");
  private static final Principal AGENT =
      new Principal(
          "ops-agent",
          com.integrallis.memory.api.security.PrincipalType.AGENT,
          "acme",
          java.util.Set.of("runbook", "work"),
          com.integrallis.memory.api.security.Sensitivity.INTERNAL);
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  static Stream<Arguments> stores() {
    Supplier<MemoryStore> embedded =
        () ->
            new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(3),
                null,
                RetrievalSettings.defaults().semanticOnly());
    Supplier<MemoryStore> vectors =
        () ->
            new MemoryStore(
                new InMemoryDocumentStore(),
                VectorCollectionIndex.inMemory(3),
                null,
                RetrievalSettings.defaults().semanticOnly());
    return Stream.of(Arguments.of("embedded", embedded), Arguments.of("vectors", vectors));
  }

  private static MemoryRecord record(MemoryScope scope, String id, String content) {
    return MemoryRecord.create(
        id, scope, MemoryType.SEMANTIC, content, Map.of("authority", "AGENT"), T0);
  }

  private static AdmissionDecision admit(SecuredMemoryStore store, MemoryRecord record) {
    return store.admit(
        AGENT,
        record,
        t -> new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stores")
  void aReadOnlyAttachmentRefusesEveryWriteAtTheStore(String name, Supplier<MemoryStore> factory) {
    try (var engine = factory.get()) {
      engine.remember(
          record(RUNBOOK, "r1", "Restart the queue before the cache."), new float[] {1, 0, 0});
      var store = SecuredMemoryStore.withDefaults(engine);
      store.attach(AGENT, RUNBOOK, AccessMode.READ_ONLY);

      assertThatExceptionOfType(SecuredMemoryStore.ReadOnlyAttachmentException.class)
          .isThrownBy(() -> admit(store, record(RUNBOOK, "r2", "Skip the cache.")));
      assertThatExceptionOfType(SecuredMemoryStore.ReadOnlyAttachmentException.class)
          .isThrownBy(
              () ->
                  store.supersede(
                      AGENT,
                      RUNBOOK,
                      "r1",
                      null,
                      record(RUNBOOK, "r3", "x"),
                      t -> new float[] {1, 0, 0},
                      AdmissionSettings.defaults(),
                      MemoryGovernor.none(),
                      T1));
      assertThatExceptionOfType(SecuredMemoryStore.ReadOnlyAttachmentException.class)
          .isThrownBy(
              () ->
                  store.invalidate(
                      AGENT,
                      RUNBOOK,
                      "r1",
                      com.integrallis.memory.api.temporal.InvalidationClaim.of(
                          T1, InvalidationReason.RETRACTED, "ops-agent", T1)));
      assertThat(engine.get(RUNBOOK, "r2")).isEmpty();
      assertThat(engine.get(RUNBOOK, "r1").orElseThrow().validity().isValidAt(T1))
          .as("still current")
          .isTrue();
      assertThat(store.get(AGENT, RUNBOOK, "r1")).as("reads are unaffected").isPresent();
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stores")
  void aReadWriteAttachmentToASecondScopeIsIndependent(String name, Supplier<MemoryStore> factory) {
    try (var engine = factory.get()) {
      var store = SecuredMemoryStore.withDefaults(engine);
      store.attach(AGENT, RUNBOOK, AccessMode.READ_ONLY);
      store.attach(AGENT, WORK, AccessMode.READ_WRITE);

      assertThat(admit(store, record(WORK, "w1", "Queue restarted at 09:00.")))
          .isInstanceOf(AdmissionDecision.Admitted.class);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("stores")
  void aReadOnlyAttachmentCannotBeWidenedByALaterCallButCanBeNarrowed(
      String name, Supplier<MemoryStore> factory) {
    try (var engine = factory.get()) {
      var store = SecuredMemoryStore.withDefaults(engine);
      store.attach(AGENT, RUNBOOK, AccessMode.READ_ONLY);

      assertThatExceptionOfType(SecuredMemoryStore.AttachmentWideningException.class)
          .isThrownBy(() -> store.attach(AGENT, RUNBOOK, AccessMode.READ_WRITE));
      assertThat(store.attachments().modeFor(AGENT, RUNBOOK)).contains(AccessMode.READ_ONLY);

      store.attach(AGENT, WORK, AccessMode.READ_WRITE);
      store.attach(AGENT, WORK, AccessMode.READ_ONLY);
      assertThat(store.attachments().modeFor(AGENT, WORK)).contains(AccessMode.READ_ONLY);
      assertThat(store.attachments().describeFor(AGENT))
          .contains("acme/ops-agent -> acme/runbook: READ_ONLY");
    }
  }
}
