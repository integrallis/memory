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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.temporal.InvalidationEvent;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #26 through the secured face: an invalidation event closes validity only where the caller could
 * have closed each claim by hand. It is never a way around a read-only attachment (#23), a segment
 * the caller does not act for, a private record, or a clearance, and a refused event closes nothing
 * at all rather than the part the caller happened to be allowed.
 */
class InvalidationEventSecurityTest {

  private static final MemoryScope REPO = MemoryScope.of("acme", "repo");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant MERGED = Instant.parse("2026-03-05T12:00:00Z");
  private static final Instant LATER = Instant.parse("2026-03-10T00:00:00Z");
  private static final Principal CI = Principal.agent("ci-bot", "acme", "repo");

  private MemoryStore engine;
  private SecuredMemoryStore store;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  @BeforeEach
  void setUp() {
    engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    engine.admissionJournal(AdmissionJournal.inMemory(lines));
    store = SecuredMemoryStore.withDefaults(engine);
  }

  @AfterEach
  void tearDown() {
    engine.close();
  }

  private void claim(String id, String predicate, AccessPolicy access) {
    engine.remember(
        MemoryRecord.create(
                id,
                REPO,
                MemoryType.SEMANTIC,
                "Issue 17: " + predicate,
                Map.of("subject", "issue-17", "predicate", predicate, "authority", "AGENT"),
                T0)
            .withAccess(access),
        new float[] {1, 0, 0});
  }

  private static InvalidationEvent merged() {
    return new InvalidationEvent(
        "ci",
        "issue-17",
        "status.*",
        InvalidationReason.CORRECTED,
        MERGED,
        MERGED,
        WriteAuthority.PIPELINE,
        "PR #412 merged");
  }

  private boolean open(String id) {
    return engine.get(REPO, id).orElseThrow().validity().isValidAt(LATER);
  }

  private long retiredLines() {
    return lines.stream().filter(l -> l.outcome() == AdmissionJournal.Outcome.RETIRED).count();
  }

  @Test
  void aPermittedEventClosesTheClaimsAndTheJournalNamesWhoAppliedIt() {
    claim("open", "status.open", AccessPolicy.defaults());
    lines.clear();

    assertThat(store.applyEvent(CI, REPO, merged())).containsExactly("open");

    assertThat(open("open")).isFalse();
    assertThat(lines)
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.RETIRED);
              assertThat(line.detail()).contains("event ci").contains("applied by ci-bot");
              assertThat(line.authority()).contains(WriteAuthority.PIPELINE);
            });
  }

  @Test
  void aReadOnlyAttachmentRefusesTheEvent() {
    claim("open", "status.open", AccessPolicy.defaults());
    store.attach(CI, REPO, AccessMode.READ_ONLY);
    lines.clear();

    assertThatExceptionOfType(SecuredMemoryStore.ReadOnlyAttachmentException.class)
        .isThrownBy(() -> store.applyEvent(CI, REPO, merged()));
    assertThat(open("open")).isTrue();
    assertThat(lines).isEmpty();
  }

  @Test
  void aCallerThatDoesNotActForTheSegmentIsRefused() {
    claim("open", "status.open", AccessPolicy.defaults());
    var stranger = Principal.agent("other-bot", "acme", "someone-else");

    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> store.applyEvent(stranger, REPO, merged()));
    assertThat(open("open")).isTrue();
  }

  @Test
  void anotherOwnersPrivateClaimRefusesTheWholeEventAndClosesNothing() {
    claim("open", "status.open", AccessPolicy.defaults());
    claim("private", "status.workaround", AccessPolicy.ownedBy("riley"));
    lines.clear();

    // invalidate() refuses the private claim by id; the event must not reach it either, and it
    // must not close the claim it could reach while staying silent about the one it could not.
    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> store.applyEvent(CI, REPO, merged()))
        .withMessageContaining("private");
    assertThat(open("open")).as("nothing closed when any match is refused").isTrue();
    assertThat(open("private")).isTrue();
    assertThat(retiredLines()).isZero();
  }

  @Test
  void aClaimAboveTheCallersClearanceRefusesTheEvent() {
    claim("secret", "status.open", AccessPolicy.defaults().withSensitivity(Sensitivity.RESTRICTED));

    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> store.applyEvent(CI, REPO, merged()));
    assertThat(open("secret")).isTrue();
  }

  @Test
  void theSubjectThemselvesMayCloseTheirOwnPrivateClaim() {
    claim("private", "status.open", AccessPolicy.ownedBy("repo"));

    assertThat(store.applyEvent(Principal.user("repo", "acme"), REPO, merged()))
        .containsExactly("private");
    assertThat(open("private")).isFalse();
  }
}
