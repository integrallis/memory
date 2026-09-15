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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.server.structured.StructuredAccess;
import com.integrallis.memory.server.structured.StructuredServerSettings;
import com.integrallis.memory.server.structured.StructuredSessions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

class StructuredDeploymentTest {
  @TempDir Path directory;

  StructuredServerSettings settings() throws Exception {
    return StructuredServerIntegrationTest.JSON.readValue(
        Files.readString(StructuredServerIntegrationTest.config(directory)),
        StructuredServerSettings.class);
  }

  @Test
  void deploymentRejectsInvalidAndDuplicateCredentialsOrStoragePaths() throws Exception {
    var valid = settings();
    var account = valid.credentials().getFirst();
    assertThatThrownBy(
            () -> new StructuredServerSettings("relative", valid.policies(), valid.credentials()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new StructuredServerSettings(null, valid.policies(), valid.credentials()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new StructuredServerSettings(valid.dataDirectory(), valid.policies(), List.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new StructuredServerSettings(
                    valid.dataDirectory(), valid.policies(), List.of(account, account)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new StructuredServerSettings.Account("not-a-hash", "owner", "tenant", Set.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new StructuredServerSettings.Account(
                    account.tokenSha256(), "owner", "tenant", Set.of(" ")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new StructuredServerSettings.Account(account.tokenSha256(), "", "tenant", Set.of()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void credentialAuthenticationDoesNotTrustExternalIdentityFields() throws Exception {
    var access = new StructuredAccess(settings());
    var principal = access.authenticate("Bearer " + StructuredServerIntegrationTest.OWNER);
    assertThat(principal.id()).isEqualTo("owner");
    assertThat(principal.tenantId()).isEqualTo("tenant");
    assertThat(principal.canActFor("subject")).isTrue();
    assertThat(principal.canActFor("stranger")).isFalse();
    for (String header :
        List.of(
            "",
            "Bearer short",
            "Basic anything",
            "Bearer " + "x".repeat(600),
            "Bearer " + "x".repeat(40))) {
      assertThatThrownBy(() -> access.authenticate(header))
          .isInstanceOf(ResponseStatusException.class);
    }
    assertThatThrownBy(() -> access.authenticate(null)).isInstanceOf(ResponseStatusException.class);
  }

  @Test
  void deploymentPolicyChangesFailAndReleaseTheProcessLock() throws Exception {
    var valid = settings();
    try (var first = new StructuredSessions(valid, text -> new float[] {1, 0})) {
      var who = Principal.agent("owner", "tenant", "subject");
      first
          .session(who, "tenant", "subject")
          .ingestEvents(
              who, List.of(StructuredServerIntegrationTest.event("saved", "Oak", 0, 0, List.of())));
      first.storageFailure();
      assertThatThrownBy(() -> first.session(who, "tenant", "subject"))
          .isInstanceOf(IllegalStateException.class);
    }
    var changed =
        new StructuredServerSettings(
            valid.dataDirectory(),
            Map.of("address", Map.of("writers", List.of("owner"), "cardinality", "many")),
            valid.credentials());
    assertThatThrownBy(() -> new StructuredSessions(changed, text -> new float[] {1, 0}))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("policy changed");
    try (var recovered = new StructuredSessions(valid, text -> new float[] {1, 0})) {
      var who = Principal.agent("owner", "tenant", "subject");
      assertThat(
              (List<?>) recovered.session(who, "tenant", "subject").snapshot(who).get("operations"))
          .hasSize(1);
    }
    Files.writeString(
        Path.of(valid.dataDirectory()).resolve("structured.log"),
        "broken-tail",
        java.nio.file.StandardOpenOption.APPEND);
    assertThatThrownBy(() -> new StructuredSessions(valid, text -> new float[] {1, 0}))
        .isInstanceOf(IllegalStateException.class);
  }
}
