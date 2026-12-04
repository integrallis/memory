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
package com.integrallis.memory.api.erasure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.PrincipalType;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** #474: who an allowed erasure is certified as, and the principal it runs as. */
class ErasureAuthorityTest {

  @Test
  void theSharedSecretApprovesAsItsHolderWhateverTheRequestTyped() {
    var authority = ErasureAuthority.sharedSecret("correct-horse");

    var decision =
        authority.authorize(
            new ErasureAuthority.Request(
                "acme/kade", "DSAR-1", "the-ceo@acme", Optional.of("correct-horse")));

    assertThat(decision)
        .isEqualTo(new ErasureAuthority.Decision.Allowed(ErasureAuthority.SHARED_SECRET_HOLDER));
  }

  @Test
  void theErasureRunsAsTheApproverActingForTheSubjectNeverAsTheSubject() {
    var principal =
        new ErasureAuthority.Decision.Allowed("dpo@acme")
            .principalFor(MemoryScope.of("acme", "kade"));

    assertThat(principal.id()).isEqualTo("dpo@acme");
    assertThat(principal.type()).isEqualTo(PrincipalType.SERVICE);
    assertThat(principal.tenantId()).isEqualTo("acme");
    assertThat(principal.canActFor("kade")).isTrue();
    assertThat(principal.canActFor("lane")).isFalse();
  }

  @Test
  void withoutACredentialTheAuthorityIsNeverAsked() {
    var asked = new java.util.concurrent.atomic.AtomicInteger();
    ErasureAuthority permissive =
        request -> {
          asked.incrementAndGet();
          return new ErasureAuthority.Decision.Allowed("ticket-system");
        };

    for (var credential : java.util.List.of(Optional.<String>empty(), Optional.of("  "))) {
      assertThat(
              ErasureAuthority.decide(
                  permissive, new ErasureAuthority.Request("acme/kade", "D-1", "x", credential)))
          .isEqualTo(new ErasureAuthority.Decision.Denied(ErasureAuthority.CREDENTIAL_REQUIRED));
    }
    assertThat(asked).hasValue(0);

    assertThat(
            ErasureAuthority.decide(
                permissive,
                new ErasureAuthority.Request("acme/kade", "D-1", "x", Optional.of("token"))))
        .isEqualTo(new ErasureAuthority.Decision.Allowed("ticket-system"));
    assertThat(asked).hasValue(1);
  }

  @Test
  void anAuthorityThatThrowsOrAnswersNothingDenies() {
    var request = new ErasureAuthority.Request("acme/kade", "D-1", "x", Optional.of("token"));
    assertThat(
            ErasureAuthority.decide(
                r -> {
                  throw new IllegalStateException("down");
                },
                request))
        .isEqualTo(new ErasureAuthority.Decision.Denied(ErasureAuthority.FAILED));
    assertThat(ErasureAuthority.decide(r -> null, request))
        .isEqualTo(new ErasureAuthority.Decision.Denied(ErasureAuthority.FAILED));
  }

  @Test
  void anApprovalNamingNobodyIsRefused() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new ErasureAuthority.Decision.Allowed(" "));
  }
}
