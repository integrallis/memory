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
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.AccessGrant;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Permission;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.security.Visibility;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The enforcement point: what each caller may see, write, and never do.
 *
 * <p>The rules under test are the enterprise foundations, pinned before any serving surface exists:
 * tenant walls that no grant can cross, visibility levels, clearance over sensitivity, explicit
 * grants, and PII handled at admission so nothing sensitive reaches the store unmarked.
 */
class SecuredMemoryStoreTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-02T00:00:00Z");

  private static final Principal JORDAN_SELF = Principal.user("jordan", "acme");
  private static final Principal ACME_ASSISTANT = Principal.agent("helper-1", "acme", "jordan");
  private static final Principal ACME_OTHER_USER = Principal.user("kim", "acme");
  private static final Principal GLOBEX_ADMIN =
      Principal.user("mallory", "globex").withClearance(Sensitivity.RESTRICTED);

  private MemoryStore engine;
  private SecuredMemoryStore store;

  @BeforeEach
  void setUp() {
    engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    store = SecuredMemoryStore.withDefaults(engine);
  }

  @AfterEach
  void tearDown() {
    engine.close();
  }

  private MemoryRecord memory(String id, String content, AccessPolicy policy) {
    return MemoryRecord.create(id, JORDAN, MemoryType.SEMANTIC, content, Map.of(), T0)
        .withAccess(policy);
  }

  private void stored(MemoryRecord record) {
    engine.remember(record, new float[] {1, 0, 0});
  }

  // --- the tenant wall ------------------------------------------------------

  @Test
  void noClearanceOrGrantCrossesTheTenantWall() {
    var grantToMallory =
        AccessPolicy.defaults().withGrant(new AccessGrant("mallory", Set.of(Permission.READ)));
    stored(memory("m1", "Acme quarterly numbers.", grantToMallory));

    // Highest clearance, an explicit grant naming them — and still refused at the wall.
    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> store.get(GLOBEX_ADMIN, JORDAN, "m1"));
    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(
            () ->
                store.recall(
                    GLOBEX_ADMIN, JORDAN, new float[] {1, 0, 0}, 5, MemoryFilter.any(), T1));
  }

  // --- visibility -----------------------------------------------------------

  @Test
  void segmentVisibilityAdmitsTheSubjectAndTheirAgentsButNotOtherUsers() {
    // A memory the caller may not read answers as a missing one (#469 review, superseding the
    // refusal #83 raised), so get() does not tell an id that exists from one that does not.
    stored(memory("m1", "Jordan prefers email.", AccessPolicy.defaults()));

    assertThat(store.get(JORDAN_SELF, JORDAN, "m1")).isPresent();
    assertThat(store.get(ACME_ASSISTANT, JORDAN, "m1")).isPresent();
    assertThat(store.get(ACME_OTHER_USER, JORDAN, "m1")).isEmpty();
  }

  @Test
  void privateVisibilityAdmitsOnlyTheOwner() {
    stored(memory("m1", "A private note.", AccessPolicy.ownedBy("jordan")));

    assertThat(store.get(JORDAN_SELF, JORDAN, "m1")).isPresent();
    assertThat(store.get(ACME_ASSISTANT, JORDAN, "m1")).isEmpty();
  }

  @Test
  void tenantVisibilityAdmitsColleagues() {
    stored(
        memory(
            "m1",
            "The deploy runbook lives in the wiki.",
            AccessPolicy.defaults().withVisibility(Visibility.TENANT)));

    assertThat(store.get(ACME_OTHER_USER, JORDAN, "m1")).isPresent();
  }

  @Test
  void sharedVisibilityAdmitsOnlyGrantHolders() {
    stored(
        memory(
            "m1",
            "Shared with Kim alone.",
            AccessPolicy.defaults()
                .withVisibility(Visibility.SHARED)
                .withGrant(new AccessGrant("kim", Set.of(Permission.READ)))));

    assertThat(store.get(ACME_OTHER_USER, JORDAN, "m1")).isPresent();
    assertThat(store.get(ACME_ASSISTANT, JORDAN, "m1")).isEmpty();
  }

  // --- clearance ------------------------------------------------------------

  @Test
  void clearanceGatesEveryoneExceptTheDataSubjectThemselves() {
    stored(
        memory(
            "m1",
            "Restricted finding about Jordan.",
            AccessPolicy.defaults()
                .withVisibility(Visibility.TENANT)
                .withSensitivity(Sensitivity.RESTRICTED)));

    // The subject reads memories about them regardless of sensitivity — found live when PII
    // annotation (auto-raising sensitivity to CONFIDENTIAL) locked a user out of the memory
    // they had just stored. Sensitivity exists to gate other principals, not the subject.
    assertThat(store.get(JORDAN_SELF, JORDAN, "m1")).isPresent();
    // Everyone else is gated as before: a colleague admitted by TENANT visibility but below
    // the record's sensitivity, and the subject's own agent without clearance.
    assertThat(store.get(ACME_OTHER_USER, JORDAN, "m1")).isEmpty();
    assertThat(store.get(ACME_ASSISTANT, JORDAN, "m1")).isEmpty();
    assertThat(store.get(ACME_ASSISTANT.withClearance(Sensitivity.RESTRICTED), JORDAN, "m1"))
        .isPresent();
  }

  // --- recall filters, point reads refuse -----------------------------------

  @Test
  void recallReturnsOnlyWhatThePrincipalMaySee() {
    stored(memory("mine", "Jordan's note.", AccessPolicy.defaults()));
    stored(memory("private", "Owner-only note.", AccessPolicy.ownedBy("jordan")));
    stored(
        memory(
            "secret",
            "Restricted note.",
            AccessPolicy.defaults().withSensitivity(Sensitivity.RESTRICTED)));

    var seen =
        store
            .recall(ACME_ASSISTANT, JORDAN, new float[] {1, 0, 0}, 10, MemoryFilter.any(), T1)
            .stream()
            .map(MemoryRecord::id)
            .toList();

    // The assistant acts for Jordan but neither owns the private note nor holds clearance:
    // a search answers with what the caller may know, silently.
    assertThat(seen).containsExactly("mine");
  }

  // --- PII at admission -----------------------------------------------------

  private AdmissionDecision admitAs(Principal principal, String content) {
    return store.admit(
        principal,
        MemoryRecord.create(
            "p1", JORDAN, MemoryType.SEMANTIC, content, Map.of("authority", "HUMAN"), T0),
        text -> new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1);
  }

  @Test
  void piiIsAnnotatedAndTheRecordBecomesConfidentialByDefault() {
    var decision = admitAs(JORDAN_SELF, "Reach me at jordan@example.com after five.");

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    var storedRecord = engine.get(JORDAN, "p1").orElseThrow();
    assertThat(storedRecord.metadata()).containsEntry(SecuredMemoryStore.PII_METADATA_KEY, "EMAIL");
    assertThat(storedRecord.access().sensitivity()).isEqualTo(Sensitivity.CONFIDENTIAL);
    // Content intact under ANNOTATE — nothing is lost, the finding travels with the memory.
    assertThat(storedRecord.content()).contains("jordan@example.com");
  }

  @Test
  void aSensitivityRaiseByPiiIsRecordedOnTheRecord() {
    // #462: the raise is what hides a record from agents, so it is never silent.
    admitAs(JORDAN_SELF, "Reach me at jordan@example.com after five.");

    assertThat(engine.get(JORDAN, "p1").orElseThrow().metadata())
        .containsEntry("piiSensitivity", "INTERNAL->CONFIDENTIAL (EMAIL)");
  }

  @Test
  void anUpdateRecomputesPiiNotesInsteadOfCopyingThemForward() {
    // Review of #477: an update starts from the old version's metadata (REST PUT, CLI update), so a
    // copied pii/piiSensitivity note would describe text the update removed. Those surfaces drop
    // the keys only the engine writes (the authorship stamp among them, #460) and keep the rest.
    admitAs(JORDAN_SELF, "Reach me at jordan@example.com after five.");
    var old = engine.get(JORDAN, "p1").orElseThrow();
    var replacement =
        MemoryRecord.create(
            "p2",
            JORDAN,
            MemoryType.SEMANTIC,
            "Jordan prefers the shared inbox now.",
            com.integrallis.memory.api.provenance.EngineProvenance.withoutReserved(old.metadata()),
            T1);

    store.supersede(
        JORDAN_SELF,
        JORDAN,
        "p1",
        null,
        replacement,
        text -> new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1);

    var updated = engine.get(JORDAN, "p2").orElseThrow();
    assertThat(updated.metadata()).doesNotContainKeys("pii", "piiSensitivity");
    assertThat(updated.access().sensitivity()).isEqualTo(Sensitivity.INTERNAL);
  }

  @Test
  void aFindingNeverLowersARecordAlreadyAboveConfidential() {
    store.admit(
        JORDAN_SELF,
        MemoryRecord.create(
                "p1",
                JORDAN,
                MemoryType.SEMANTIC,
                "Reach me at jordan@example.com after five.",
                Map.of("authority", "HUMAN"),
                T0)
            .withAccess(
                com.integrallis.memory.api.security.AccessPolicy.defaults()
                    .withSensitivity(Sensitivity.RESTRICTED)),
        text -> new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1);

    var stored = engine.get(JORDAN, "p1").orElseThrow();
    assertThat(stored.access().sensitivity()).isEqualTo(Sensitivity.RESTRICTED);
    assertThat(stored.metadata()).doesNotContainKey("piiSensitivity");
  }

  @Test
  void piiAnnotatedMemoryRemainsReadableByItsSubject() {
    // The end-to-end regression for the live lockout: annotate raises sensitivity, and the
    // subject who stored the memory must still be able to read it back.
    admitAs(JORDAN_SELF, "Reach me at jordan@example.com after five.");

    assertThat(store.get(JORDAN_SELF, JORDAN, "p1")).isPresent();
  }

  @Test
  void redactionRemovesThePiiBeforeTheVectorIsComputed() {
    var redacting =
        new SecuredMemoryStore(
            engine, new PolicyAccessEvaluator(), new RegexPiiProtector(), PiiHandling.REDACT);
    var embedded = new java.util.concurrent.atomic.AtomicReference<String>();

    redacting.admit(
        JORDAN_SELF,
        MemoryRecord.create(
            "p1",
            JORDAN,
            MemoryType.SEMANTIC,
            "Card 4111 1111 1111 1111 on file.",
            Map.of("authority", "HUMAN"),
            T0),
        text -> {
          embedded.set(text);
          return new float[] {0, 1, 0};
        },
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1);

    var storedRecord = engine.get(JORDAN, "p1").orElseThrow();
    assertThat(storedRecord.content()).doesNotContain("4111").contains("[CREDIT_CARD]");
    // The embedding saw the redacted text: the vector cannot leak what the text no longer says.
    assertThat(embedded.get()).doesNotContain("4111");
  }

  @Test
  void rejectionRefusesPiiOutright() {
    var rejecting =
        new SecuredMemoryStore(
            engine, new PolicyAccessEvaluator(), new RegexPiiProtector(), PiiHandling.REJECT);

    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(
            () ->
                rejecting.admit(
                    JORDAN_SELF,
                    MemoryRecord.create(
                        "p1",
                        JORDAN,
                        MemoryType.SEMANTIC,
                        "SSN 123-45-6789.",
                        Map.of("authority", "HUMAN"),
                        T0),
                    text -> new float[] {0, 1, 0},
                    AdmissionSettings.defaults(),
                    MemoryGovernor.none(),
                    T1));
    assertThat(engine.get(JORDAN, "p1")).isEmpty();
  }

  @Test
  void summaryTextAndProducerLabelsAreSubjectToPiiRejection() {
    var rejecting =
        new SecuredMemoryStore(
            engine, new PolicyAccessEvaluator(), new RegexPiiProtector(), PiiHandling.REJECT);
    for (var field :
        java.util.List.of(
            "contextSummary.text", "contextSummary.model", "contextSummary.promptVersion")) {
      var record = summaryWithEmail(field);
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(
              () ->
                  rejecting.admit(
                      JORDAN_SELF,
                      record,
                      text -> {
                        throw new AssertionError("must reject before embedding");
                      },
                      AdmissionSettings.defaults(),
                      MemoryGovernor.none(),
                      T1));
      assertThat(engine.get(JORDAN, record.id())).isEmpty();
    }
  }

  @Test
  void summaryPiiRaisesTheWholeRecordBeforeAReaderCanSeeIt() {
    for (var field :
        java.util.List.of(
            "contextSummary.text", "contextSummary.model", "contextSummary.promptVersion")) {
      var record = summaryWithEmail(field);
      store.admit(
          JORDAN_SELF,
          record,
          text -> new float[] {1, 0, 0},
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          T1);
      var written = engine.get(JORDAN, record.id()).orElseThrow();
      assertThat(written.access().sensitivity()).isEqualTo(Sensitivity.CONFIDENTIAL);
      assertThat(written.metadata().get("pii")).contains("EMAIL");
      assertThat(store.get(ACME_ASSISTANT, JORDAN, record.id())).isEmpty();
    }
  }

  @Test
  void redactionDiscardsTheEntireSummaryWithoutRebindingAnAlteredSource() {
    var redacting =
        new SecuredMemoryStore(
            engine, new PolicyAccessEvaluator(), new RegexPiiProtector(), PiiHandling.REDACT);
    for (var field :
        java.util.List.of(
            "contextSummary.text",
            "contextSummary.model",
            "contextSummary.promptVersion",
            "source")) {
      var record = summaryWithEmail(field);
      redacting.admit(
          JORDAN_SELF,
          record,
          text -> new float[] {1, 0, 0},
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          T1);
      var written = engine.get(JORDAN, record.id()).orElseThrow();
      assertThat(written.content()).doesNotContain("person@example.com");
      assertThat(written.metadata())
          .doesNotContainKeys(
              com.integrallis.memory.api.packing.StoredContextSummary.KEYS.toArray(String[]::new));
      assertThat(written.access().sensitivity()).isEqualTo(Sensitivity.CONFIDENTIAL);
    }
  }

  private MemoryRecord summaryWithEmail(String field) {
    String source =
        field.equals("source") ? "Contact person@example.com" : "Public guide for " + field;
    var summary =
        new com.integrallis.memory.api.packing.StoredContextSummary(
            "Short guide",
            com.integrallis.memory.api.packing.StoredContextSummary.sourceHash(source),
            "fixture",
            "v1");
    var metadata = new java.util.HashMap<>(summary.metadata());
    if (!field.equals("source")) metadata.put(field, "person@example.com");
    metadata.put("authority", "HUMAN");
    return MemoryRecord.create(field, JORDAN, MemoryType.SEMANTIC, source, metadata, T0);
  }

  // --- write authority (#22) -------------------------------------------------

  @Test
  void aWriteWithoutAnAuthorityIsRefusedAtTheSurfaceNotGivenADefault() {
    assertThatExceptionOfType(SecuredMemoryStore.MissingWriteAuthorityException.class)
        .isThrownBy(
            () ->
                store.admit(
                    JORDAN_SELF,
                    MemoryRecord.create(
                        "p1", JORDAN, MemoryType.SEMANTIC, "Jordan prefers email.", Map.of(), T0),
                    text -> new float[] {0, 1, 0},
                    AdmissionSettings.defaults(),
                    MemoryGovernor.none(),
                    T1))
        .withMessageContaining("authority");
    assertThat(engine.get(JORDAN, "p1")).isEmpty();
  }

  @Test
  void aWriteCarryingAnAuthorityIsAdmittedAndKeepsIt() {
    var decision = admitAs(JORDAN_SELF, "Jordan prefers email.");

    assertThat(decision).isInstanceOf(AdmissionDecision.Admitted.class);
    assertThat(decision.authority())
        .contains(com.integrallis.memory.api.provenance.WriteAuthority.HUMAN);
  }
}
