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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The harness's actors (#458 S1): the principals file it writes and the tokens it hands steps. */
class PrincipalsTest {

  @TempDir Path temp;

  private static Principals read(String yaml) throws Exception {
    var mapper =
        new com.fasterxml.jackson.databind.ObjectMapper(
            new com.fasterxml.jackson.dataformat.yaml.YAMLFactory());
    return Principals.read(mapper.readTree(yaml), Path.of("test.yaml"));
  }

  @Test
  void theFileIsOwnerOnlyAndEachEntryCarriesTheDigestOfItsActorsSecret() throws Exception {
    var principals =
        read(
            """
            alice: {id: alice, type: user, tenants: [acme]}
            gina: {id: gina, type: user, tenants: [globex]}
            """);
    var file = temp.resolve("data").resolve("principals.json");
    principals.write(file);

    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        .isEqualTo("rw-------");
    var written = ServerClient.JSON.readTree(Files.readString(file)).path("principals");
    assertThat(written.size()).isEqualTo(2);
    var alice = principals.token("alice");
    assertThat(alice).startsWith("mem_" + Principals.keyIdOf("alice") + "_");
    assertThat(Principals.keyIdOf("alice")).hasSize(12);
    var secret = alice.substring(("mem_" + Principals.keyIdOf("alice") + "_").length());
    assertThat(written.get(0).path("keyId").asText()).isEqualTo(Principals.keyIdOf("alice"));
    assertThat(written.get(0).path("secretSha256").asText()).isEqualTo(Principals.sha256(secret));
    assertThat(written.get(0).path("tenants").get(0).asText()).isEqualTo("acme");
    assertThat(Files.readString(file)).doesNotContain(secret);
    assertThat(principals.defaultToken()).contains(alice);
    assertThat(principals.token("gina")).isNotEqualTo(alice);
  }

  @Test
  void revokingAnActorRewritesItsEntryRevoked() throws Exception {
    var principals = read("bob: {id: bob, type: user, tenants: [acme]}");
    var file = temp.resolve("principals.json");
    principals.write(file);
    assertThat(
            ServerClient.JSON
                .readTree(Files.readString(file))
                .path("principals")
                .get(0)
                .has("revoked"))
        .isFalse();
    principals.revoke("bob");
    principals.write(file);
    assertThat(
            ServerClient.JSON
                .readTree(Files.readString(file))
                .path("principals")
                .get(0)
                .path("revoked")
                .asBoolean())
        .isTrue();
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        .isEqualTo("rw-------");
  }

  @Test
  void anUnknownActorOrACommittedSecretIsRefused() throws Exception {
    var principals = read("bob: {id: bob, type: user, tenants: [acme]}");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> principals.token("mallory"))
        .withMessageContaining("mallory");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> read("bob: {id: bob, secretSha256: abc}"))
        .withMessageContaining("secretSha256");
    assertThat(Principals.read(null, Path.of("x.yaml")).isEmpty()).isTrue();
  }
}
