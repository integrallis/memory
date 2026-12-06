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
package com.integrallis.memory.core.types;

import static com.integrallis.memory.core.types.AgentTypesFixture.SCOPE;
import static com.integrallis.memory.core.types.AgentTypesFixture.admit;
import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.core.MemoryStore;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #40: identity is slow-changing and validated before use. A statement nobody has checked, one
 * whose latest check refuted it or could not resolve it, and two statements competing for one
 * aspect are all withheld, each with its reason visible.
 */
class IdentityProfileTest {

  private static final Instant T0 = Instant.parse("2026-05-01T09:00:00Z");
  private static final Instant T1 = Instant.parse("2026-05-02T09:00:00Z");
  private static final Instant T2 = Instant.parse("2026-05-03T09:00:00Z");
  private static final Instant NOW = Instant.parse("2026-05-04T09:00:00Z");

  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store = AgentTypesFixture.store();
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void identity(String id, String statement, String aspect) {
    admit(store, id, AgentTypes.IDENTITY, statement, Map.of("aspect", aspect), T0);
  }

  private void verify(String id, Instant at, Trust trust, String note) {
    store.verify(SCOPE, id, new Verification("riley", at, trust, Optional.ofNullable(note)));
  }

  @Test
  void onlyValidatedStatementsAreUsable() {
    identity("i-name", "My name is Jordan.", "name");
    identity("i-role", "I lead the storage team.", "role");
    identity("i-tz", "I work in US Central time.", "timezone");
    identity("i-lang", "I write mostly Java.", "language");
    verify("i-name", T1, Trust.CORROBORATED, null);
    verify("i-role", T1, Trust.REPORTED, "looked at it, could not tell");
    verify("i-lang", T1, Trust.AUTHORITATIVE, "CONFIRMED: from the HR system");

    var profile = IdentityProfile.of(store.records(SCOPE), NOW);

    assertThat(profile.validated())
        .extracting(IdentityProfile.Identity::aspect)
        .containsExactly("language", "name");
    assertThat(profile.validated("name").orElseThrow().statement()).isEqualTo("My name is Jordan.");
    assertThat(profile.validated("role")).isEmpty();
    assertThat(standing(profile, "role")).isEqualTo(IdentityProfile.Standing.UNVERIFIED);
    assertThat(standing(profile, "timezone")).isEqualTo(IdentityProfile.Standing.UNVERIFIED);
    assertThat(profile.problems()).isEmpty();
  }

  @Test
  void aLaterRefutationOrUnresolvableCheckWithdrawsAValidatedStatement() {
    identity("i-role", "I lead the storage team.", "role");
    identity("i-tz", "I work in US Central time.", "timezone");
    verify("i-role", T1, Trust.CORROBORATED, null);
    verify("i-tz", T1, Trust.CORROBORATED, null);
    // The recall-path validator (#25) records its outcome as the note's prefix and confers no
    // more trust than the memory already had, so trust alone would still read CORROBORATED.
    verify("i-role", T2, Trust.CORROBORATED, "REFUTED: the org chart says otherwise");
    verify("i-tz", T2, Trust.CORROBORATED, "UNRESOLVABLE: calendar unreachable");

    var profile = IdentityProfile.of(store.records(SCOPE), NOW);

    assertThat(profile.validated()).isEmpty();
    assertThat(standing(profile, "role")).isEqualTo(IdentityProfile.Standing.REFUTED);
    assertThat(standing(profile, "timezone")).isEqualTo(IdentityProfile.Standing.UNRESOLVED);
  }

  @Test
  void aChangeIsASupersessionAndTheNewStatementWaitsForItsOwnValidation() {
    identity("i-role", "I lead the storage team.", "role");
    verify("i-role", T1, Trust.CORROBORATED, null);
    var before = store.get(SCOPE, "i-role").orElseThrow();
    store.supersede(
        SCOPE,
        "i-role",
        before.contentHash(),
        MemoryRecord.create(
            "i-role-2",
            SCOPE,
            AgentTypes.IDENTITY,
            "I lead the query team.",
            Map.of("aspect", "role"),
            T2),
        AgentTypesFixture.vector("i-role-2"),
        AdmissionSettings.defaults(),
        d -> {},
        T2,
        "riley",
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    assertThat(IdentityProfile.of(store.records(SCOPE), NOW).validated("role")).isEmpty();
    // As of before the change the old statement was in use.
    assertThat(IdentityProfile.of(store.records(SCOPE), T1).validated("role"))
        .map(IdentityProfile.Identity::statement)
        .contains("I lead the storage team.");

    verify("i-role-2", NOW, Trust.CORROBORATED, null);
    assertThat(IdentityProfile.of(store.records(SCOPE), NOW).validated("role"))
        .map(IdentityProfile.Identity::statement)
        .contains("I lead the query team.");
  }

  @Test
  void twoStatementsForOneAspectAreBothWithheldAndReported() {
    identity("i-1", "I live in Austin.", "home");
    identity("i-2", "I live in Denver.", "home");
    verify("i-1", T1, Trust.CORROBORATED, null);
    verify("i-2", T1, Trust.CORROBORATED, null);

    var profile = IdentityProfile.of(store.records(SCOPE), NOW);

    assertThat(profile.validated()).isEmpty();
    assertThat(profile.all())
        .extracting(IdentityProfile.Identity::standing)
        .containsOnly(IdentityProfile.Standing.CONFLICTED);
    assertThat(profile.problems())
        .singleElement()
        .satisfies(p -> assertThat(p.reason()).contains("home").contains("i-1").contains("i-2"));
  }

  private static IdentityProfile.Standing standing(IdentityProfile profile, String aspect) {
    return profile.all().stream()
        .filter(i -> i.aspect().equals(aspect))
        .findFirst()
        .orElseThrow()
        .standing();
  }
}
