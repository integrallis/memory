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

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * While any principals resolver is in force, a call outside a request is refused (#458 S1, review
 * of #586): closing one of two resolvers must not turn the other's server fail-open.
 */
class IdentityResolverTest {

  @TempDir Path temp;

  private PrincipalsFile table() throws Exception {
    var file = temp.resolve("principals.json");
    if (!Files.exists(file)) {
      Files.createFile(
          file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
      Files.writeString(
          file,
          "{\"principals\": [{\"keyId\": \"annKey000001\", \"secretSha256\": \""
              + HexFormat.of().formatHex(PrincipalsFile.sha256("a-secret"))
              + "\", \"id\": \"ann\", \"type\": \"user\", \"tenants\": [\"acme\"]}]}");
    }
    return PrincipalsFile.open(file, Clock.systemUTC());
  }

  @Test
  void closingOneOfTwoPrincipalsResolversKeepsCallsOutsideARequestRefused() throws Exception {
    var one = IdentityResolver.principals(table());
    var two = IdentityResolver.principals(table());
    try {
      assertThatThrownBy(RequestIdentity::current).isInstanceOf(IdentityRefused.class);
      two.close();
      two.close();
      assertThatThrownBy(RequestIdentity::current)
          .as("resolver one is still in force; closing two, twice, does not lift it")
          .isInstanceOf(IdentityRefused.class);
    } finally {
      one.close();
      two.close();
    }
    assertThat(RequestIdentity.current().asserted()).as("none in force").isTrue();
  }
}
