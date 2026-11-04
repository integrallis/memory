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
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The server's API token on disk (#187): generated once with 256 bits from {@code SecureRandom},
 * written owner-only, and read back unchanged on every later start.
 */
class ApiTokensTest {

  @TempDir Path temp;

  @Test
  void theFirstStartGeneratesA256BitTokenWrittenOwnerOnly() throws Exception {
    var file = temp.resolve("data").resolve(ApiTokens.FILE_NAME);

    var resolved = ApiTokens.resolve("", file);

    assertThat(resolved.source()).isEqualTo("generated " + file);
    assertThat(Files.readString(file).strip()).isEqualTo(resolved.token());
    assertThat(Base64.getUrlDecoder().decode(resolved.token())).hasSize(32);
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        .isEqualTo("rw-------");
  }

  @Test
  void aRestartReusesTheTokenOnDisk() {
    var file = temp.resolve(ApiTokens.FILE_NAME);
    var first = ApiTokens.resolve("", file);

    var second = ApiTokens.resolve("", file);

    assertThat(second.token()).isEqualTo(first.token());
    assertThat(second.source()).isEqualTo("file " + file);
  }

  @Test
  void twoInstallsGetDifferentTokens() {
    var a = ApiTokens.resolve("", temp.resolve("a").resolve(ApiTokens.FILE_NAME));
    var b = ApiTokens.resolve("", temp.resolve("b").resolve(ApiTokens.FILE_NAME));

    assertThat(a.token()).isNotEqualTo(b.token());
  }

  @Test
  void anExplicitTokenIsUsedAndNothingIsWritten() {
    var file = temp.resolve(ApiTokens.FILE_NAME);
    var explicit = "x".repeat(ApiTokens.MIN_EXPLICIT_LENGTH);

    var resolved = ApiTokens.resolve(explicit, file);

    assertThat(resolved.token()).isEqualTo(explicit);
    assertThat(resolved.source()).isEqualTo("memory.server.token");
    assertThat(file).doesNotExist();
  }

  @Test
  void aShortOrMalformedExplicitTokenIsAStartupFailure() {
    var file = temp.resolve(ApiTokens.FILE_NAME);
    assertThatThrownBy(() -> ApiTokens.resolve("short", file))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("at least " + ApiTokens.MIN_EXPLICIT_LENGTH)
        .hasMessageNotContaining("short");
    var spaced = "has a space " + "x".repeat(40);
    assertThatThrownBy(() -> ApiTokens.resolve(spaced, file))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining(spaced);
  }

  @Test
  void aTokenFileOthersCanReadIsRefusedRatherThanUsed() throws Exception {
    var file = temp.resolve(ApiTokens.FILE_NAME);
    var token = ApiTokens.resolve("", file).token();
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));

    assertThatThrownBy(() -> ApiTokens.resolve("", file))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("chmod 600")
        .hasMessageNotContaining(token);
  }

  @Test
  void anEmptyTokenFileIsRefused() throws Exception {
    var file = temp.resolve(ApiTokens.FILE_NAME);
    Files.createFile(
        file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));

    assertThatThrownBy(() -> ApiTokens.resolve("", file))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(file.toString());
  }

  @Test
  void theFileLivesInTheDataDirectoryOrUnderTheHomeDotMemory() {
    var home = temp.resolve("home");
    assertThat(ApiTokens.location("/srv/memory", home))
        .isEqualTo(Path.of("/srv/memory", ApiTokens.FILE_NAME));
    assertThat(ApiTokens.location("", home))
        .isEqualTo(home.resolve(".memory").resolve(ApiTokens.FILE_NAME));
    assertThat(ApiTokens.location(null, home))
        .isEqualTo(home.resolve(".memory").resolve(ApiTokens.FILE_NAME));
  }

  @Test
  void aCreatedHomeDirectoryIsOwnerOnlyToo() throws Exception {
    var file = ApiTokens.location("", temp.resolve("home"));

    ApiTokens.resolve("", file);

    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())))
        .isEqualTo("rwx------");
  }

  @Test
  void theResolvedTokenNeverAppearsInItsDescription() {
    var resolved = ApiTokens.resolve("", temp.resolve(ApiTokens.FILE_NAME));
    assertThat(resolved.toString()).doesNotContain(resolved.token());
  }
}
