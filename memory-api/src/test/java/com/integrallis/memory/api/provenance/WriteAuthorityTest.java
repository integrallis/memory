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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.WritePolicy;
import java.util.EnumSet;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** #22: who a write carries the authority of, read from the record like trust is. */
class WriteAuthorityTest {

  @Test
  void anAuthorityIsReadFromTheRecordsMetadataInAnyCase() {
    assertThat(WriteAuthority.of(Map.of("authority", "agent_tool")))
        .contains(WriteAuthority.AGENT_TOOL);
    assertThat(WriteAuthority.of(Map.of("authority", "HUMAN"))).contains(WriteAuthority.HUMAN);
  }

  @Test
  void anAbsentAuthorityIsEmptyNotADefault() {
    assertThat(WriteAuthority.of(Map.of())).isEmpty();
    assertThat(WriteAuthority.of(null)).isEmpty();
    assertThat(WriteAuthority.of(Map.of("authority", " "))).isEmpty();
  }

  @Test
  void aMisspelledAuthorityIsRefusedRatherThanReadAsAbsentOrAsAnother() {
    assertThatThrownBy(() -> WriteAuthority.of(Map.of("authority", "admin")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("admin");
  }

  @Test
  void theNineAuthoritiesTheIssueNamesExist() {
    assertThat(EnumSet.allOf(WriteAuthority.class))
        .extracting(Enum::name)
        .containsExactlyInAnyOrder(
            "HUMAN",
            "HOOK",
            "VERIFIER",
            "AGENT",
            "AGENT_TOOL",
            "FILE_EDIT",
            "PIPELINE",
            "IMPORT",
            "CONSOLIDATION");
  }

  @Test
  void aPermissivePolicyAllowsEveryAuthorityToAdmitAndSupersede() {
    var policy = WritePolicy.permissive();
    for (var authority : WriteAuthority.values()) {
      assertThat(policy.mayAdmit(authority)).isTrue();
      assertThat(policy.maySupersede(authority)).isTrue();
    }
    assertThat(policy.describe()).isEqualTo("admit=ALL supersede=ALL");
  }

  @Test
  void aPolicyParsesFromListsAndDescribesItselfInTheSameTerms() {
    var policy = WritePolicy.of("HUMAN,PIPELINE,AGENT", "HUMAN,PIPELINE");
    assertThat(policy.mayAdmit(WriteAuthority.AGENT)).isTrue();
    assertThat(policy.maySupersede(WriteAuthority.AGENT)).isFalse();
    assertThat(policy.mayAdmit(WriteAuthority.IMPORT)).isFalse();
    assertThat(policy.describe()).isEqualTo("admit=HUMAN,AGENT,PIPELINE supersede=HUMAN,PIPELINE");
    assertThat(WritePolicy.of("ALL", "")).isEqualTo(WritePolicy.of("ALL", "NONE"));
    assertThat(WritePolicy.of("ALL", "").maySupersede(WriteAuthority.HUMAN)).isFalse();
  }

  @Test
  void anUnknownNameInAPolicyIsRefused() {
    assertThatThrownBy(() -> WritePolicy.of("HUMAN,ROOT", "ALL"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ROOT");
  }

  @Test
  void perScopePoliciesParseFromOneSettingAndRoundTripThroughDescribe() {
    var policies =
        com.integrallis.memory.api.admission.WritePolicies.parse(
            "ALL", "HUMAN,PIPELINE", "acme/jordan=HUMAN/HUMAN; acme/riley=AGENT,HUMAN/NONE");
    var jordan = com.integrallis.memory.api.model.MemoryScope.of("acme", "jordan");
    assertThat(policies.forScope(jordan).mayAdmit(WriteAuthority.AGENT)).isFalse();
    assertThat(policies.defaults().maySupersede(WriteAuthority.AGENT)).isFalse();
    assertThat(policies.byScope()).containsKeys(jordan.segmentKey());
    assertThat(policies.describe()).startsWith("default: admit=ALL supersede=HUMAN,PIPELINE; ");
    assertThat(com.integrallis.memory.api.admission.WritePolicies.parse("ALL", "ALL", "").byScope())
        .isEmpty();
  }

  @Test
  void aMalformedScopeEntryIsRefused() {
    assertThatThrownBy(
            () ->
                com.integrallis.memory.api.admission.WritePolicies.parse(
                    "ALL", "ALL", "acme/jordan=HUMAN"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("acme/jordan=HUMAN");
  }
}
