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
package com.integrallis.memory.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The scenario helpers must send the caller and partition fields unchanged to HTTP (#457). */
class IdentityQueryStepTest {
  @Test
  void queryHelpersSendThePartitionAndRepresentedPerson() throws Exception {
    var args =
        ServerClient.JSON.readTree(
            """
        {"scope":"channel & one","actingFor":"Dana + Raj","namespace":"acme","id":"m1"}
        """);
    assertThat(ScenarioRunner.query(args, "userId", "namespace", "agentId"))
        .contains("scope=channel+%26+one", "actingFor=Dana+%2B+Raj", "namespace=acme")
        .doesNotContain("userId=", "id=");
  }

  @Test
  void conflictingAliasesReachTheServerInsteadOfBeingSilentlyRewritten() throws Exception {
    var args =
        ServerClient.JSON.readTree(
            """
        {"userId":"old","scope":"new","actingFor":"dana"}
        """);
    assertThat(ScenarioRunner.query(args, "userId", "namespace"))
        .contains("userId=old", "scope=new", "actingFor=dana");
  }

  @Test
  void legacyQueriesAndUnrelatedQueriesRetainTheirShape() throws Exception {
    var args =
        ServerClient.JSON.readTree(
            """
        {"userId":"dana","namespace":"acme","scope":"channel","actingFor":"speaker"}
        """);
    assertThat(ScenarioRunner.query(args, "namespace")).isEqualTo("?namespace=acme");
    var legacy = ServerClient.JSON.readTree("{\"userId\":\"dana\",\"namespace\":\"acme\"}");
    assertThat(ScenarioRunner.query(legacy, "userId", "namespace"))
        .isEqualTo("?userId=dana&namespace=acme");
  }
}
