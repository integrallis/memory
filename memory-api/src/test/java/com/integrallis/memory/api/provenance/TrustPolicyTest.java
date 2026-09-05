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
package com.integrallis.memory.api.provenance;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Trust is assigned by the receiver; a sender's claim about itself is worth nothing. */
class TrustPolicyTest {

  @Test
  void aCallerCannotDeclareItsOwnTrust() {
    // The property the whole mechanism rests on. Honouring a payload's declared level would be an
    // elaborate way of asking a hostile party how much to believe them, and it walks straight past
    // the supersession gate that the level exists to enforce.
    var claimed = new LinkedHashMap<String, String>();
    claimed.put(Trust.TRUST_KEY, "AUTHORITATIVE");
    claimed.put("subject", "acme-payroll");

    var cleaned = TrustPolicy.stripDeclaredTrust(claimed);

    assertThat(cleaned).doesNotContainKey(Trust.TRUST_KEY);
    assertThat(cleaned).containsEntry("subject", "acme-payroll"); // nothing else is disturbed
    assertThat(Trust.of(cleaned)).isEqualTo(Trust.REPORTED);
  }

  @Test
  void anUnconfiguredDeploymentTrustsEverythingEqually() {
    // Which makes the supersession gate inert, and that is correct: a gate firing without anyone
    // having declared a system of record would refuse corrections on the strength of a guess.
    var policy = TrustPolicy.uniform();

    assertThat(policy.trustFor("acme", "payroll")).isEqualTo(Trust.REPORTED);
    assertThat(policy.trustFor("acme", "some-scraper")).isEqualTo(Trust.REPORTED);
  }

  @Test
  void namedWritersGetTheirLevelAndEveryoneElseIsReported() {
    var policy =
        TrustPolicy.of(
            Map.of(
                "payroll", Trust.AUTHORITATIVE,
                "web-scraper", Trust.UNTRUSTED));

    assertThat(policy.trustFor("acme", "payroll")).isEqualTo(Trust.AUTHORITATIVE);
    assertThat(policy.trustFor("acme", "web-scraper")).isEqualTo(Trust.UNTRUSTED);
    assertThat(policy.trustFor("acme", "jordan")).isEqualTo(Trust.REPORTED);
  }

  @Test
  void aRuleCanBeScopedToOneTenant() {
    // "payroll" in one tenant is not the same system of record as "payroll" in another, and a
    // shared deployment must be able to say so.
    var policy =
        TrustPolicy.of(
            Map.of(
                "acme/payroll", Trust.AUTHORITATIVE,
                "payroll", Trust.REPORTED));

    assertThat(policy.trustFor("acme", "payroll")).isEqualTo(Trust.AUTHORITATIVE);
    assertThat(policy.trustFor("other-tenant", "payroll")).isEqualTo(Trust.REPORTED);
  }

  @Test
  void caseAndSpacingDoNotDecideHowMuchSomethingIsBelieved() {
    var policy = TrustPolicy.of(Map.of("  PayRoll ", Trust.AUTHORITATIVE));

    assertThat(policy.trustFor("acme", "payroll")).isEqualTo(Trust.AUTHORITATIVE);
    assertThat(policy.trustFor("ACME", "PAYROLL")).isEqualTo(Trust.AUTHORITATIVE);
  }

  @Test
  void metadataWithoutADeclarationIsLeftAlone() {
    var untouched = Map.of("subject", "acme-payroll");
    assertThat(TrustPolicy.stripDeclaredTrust(untouched)).isSameAs(untouched);
    assertThat(TrustPolicy.stripDeclaredTrust(null)).isNull();
  }
}
