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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.TrustPolicy;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Parsing and deciding with {@code memory.server.trust.credentials} (#504 review). */
class TrustCredentialsTest {

  /** SHA-256 of "e2e-priya-secret" and "e2e-verifier-secret". */
  private static final String PRIYA =
      "a92bb1de59345c3db743a32bb4aec9a453759093824cfc077bbb9073d24df995";

  private static final String VERIFIER =
      "4ca29f640853d931951ad67069b763066884f6c420839f6659d4307962ac6697";

  private static final TrustPolicy POLICY =
      TrustPolicy.of(
          Map.of(
              "slack:priya", Trust.AUTHORITATIVE,
              "auditor", Trust.CORROBORATED,
              "web", Trust.UNTRUSTED));

  private final TrustCredentials credentials =
      TrustCredentials.parse(
          PRIYA + ":source:acme:slack:priya, " + VERIFIER + ":verifier|operator:*:auditor");

  @Test
  void anIdMayHoldAColonAndATenantBindsTheCredential() {
    var priya = credentials.authenticate("e2e-priya-secret").orElseThrow();
    assertThat(priya.id()).isEqualTo("slack:priya");
    assertThat(priya.tenant()).contains("acme");
    assertThat(priya.admits("acme")).isTrue();
    assertThat(priya.admits("globex")).isFalse();
    assertThat(credentials.authenticate("not-a-secret")).isEmpty();
    assertThat(credentials.size()).isEqualTo(2);
  }

  @Test
  void aSourceCredentialWritesAtItsTrustAndNothingElseRaisesIt() {
    var granted = credentials.trustFor(POLICY, "acme", Optional.empty(), "u", "e2e-priya-secret");
    assertThat(granted.trust()).isEqualTo(Trust.AUTHORITATIVE);
    assertThat(granted.raisedBy()).contains("slack:priya");
    assertThatThrownBy(
            () -> credentials.trustFor(POLICY, "acme", Optional.of("slack:priya"), "u", null))
        .isInstanceOf(TrustCredentials.Refused.class);
    assertThatThrownBy(
            () ->
                credentials.trustFor(
                    POLICY, "acme", Optional.of("auditor"), "u", "e2e-priya-secret"))
        .as("a source credential writes only as its own source")
        .isInstanceOf(TrustCredentials.Refused.class);
    assertThatThrownBy(
            () -> credentials.trustFor(POLICY, "globex", Optional.empty(), "u", "e2e-priya-secret"))
        .as("outside its tenant")
        .isInstanceOf(TrustCredentials.Refused.class);
    assertThat(credentials.trustFor(POLICY, "acme", Optional.of("web"), "u", null).trust())
        .isEqualTo(Trust.UNTRUSTED);
    var plain = credentials.trustFor(POLICY, "acme", Optional.empty(), "u", null);
    assertThat(plain.trust()).isEqualTo(Trust.REPORTED);
    assertThat(plain.raisedBy()).isEmpty();
  }

  @Test
  void aVerifierConfersAtMostItsOwnTrust() {
    assertThat(credentials.verifier(POLICY, "acme", Trust.CORROBORATED, "e2e-verifier-secret").id())
        .isEqualTo("auditor");
    assertThatThrownBy(
            () -> credentials.verifier(POLICY, "acme", Trust.AUTHORITATIVE, "e2e-verifier-secret"))
        .isInstanceOf(TrustCredentials.Refused.class);
    assertThatThrownBy(() -> credentials.verifier(POLICY, "acme", Trust.REPORTED, null))
        .isInstanceOf(TrustCredentials.Refused.class);
    assertThatThrownBy(
            () -> credentials.verifier(POLICY, "acme", Trust.REPORTED, "e2e-priya-secret"))
        .as("a source credential has no verifier role")
        .isInstanceOf(TrustCredentials.Refused.class);
  }

  @Test
  void aMalformedEntryRefusesToStart() {
    assertThatThrownBy(() -> TrustCredentials.parse("abc:source:*:x"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> TrustCredentials.parse(PRIYA + ":writer:*:x"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> TrustCredentials.parse(PRIYA + ":source:*"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> TrustCredentials.parse(PRIYA + ":source:*:x," + PRIYA + ":source:*:x"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> TrustCredentials.parse(PRIYA + ":source:*:x," + PRIYA + ":verifier:*:y"))
        .as("two entries sharing a digest")
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(TrustCredentials.parse("").size()).isZero();
  }
}
