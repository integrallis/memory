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
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The principals file's entries (#458 S1), read from real files: what is refused at start, and
 * which presented tokens resolve.
 */
class PrincipalsFileTest {

  private static final String SECRET = "a-secret-of-enough-length-0123456789";
  private static final Clock NOW =
      Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC);

  @TempDir Path temp;

  private static String digest() {
    return HexFormat.of().formatHex(PrincipalsFile.sha256(SECRET));
  }

  private Path file(String entries) throws Exception {
    var file = temp.resolve("principals.json");
    Files.deleteIfExists(file);
    Files.createFile(
        file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    Files.writeString(file, "{\"principals\": [" + entries + "]}");
    return file;
  }

  private static String entry(String keyId, String extra) {
    return "{\"keyId\": \""
        + keyId
        + "\", \"secretSha256\": \""
        + digest()
        + "\", \"id\": \"ann\", \"type\": \"user\", \"tenants\": [\"acme\"]"
        + extra
        + "}";
  }

  @Test
  void aLiveEntrysTokenResolvesToItsBindingAndNothingElseDoes() throws Exception {
    var table = PrincipalsFile.open(file(entry("annKey000001", "")), NOW);
    var binding = table.authenticate("mem_annKey000001_" + SECRET);
    assertThat(binding).isPresent();
    assertThat(binding.get().principal()).contains("ann");
    assertThat(binding.get().tenants()).containsExactly("acme");
    assertThat(binding.get().asserted()).isFalse();

    assertThat(table.authenticate("mem_annKey000001_" + SECRET + "x")).isEmpty();
    assertThat(table.authenticate("mem_otherKey0001_" + SECRET)).isEmpty();
    assertThat(table.authenticate("bearer-without-prefix")).isEmpty();
    assertThat(table.authenticate("mem_annKey000001" + SECRET)).isEmpty();
    assertThat(table.authenticate(null)).isEmpty();
  }

  @Test
  void anEntryOutsideItsWindowOrRevokedDoesNotResolve() throws Exception {
    var table =
        PrincipalsFile.open(
            file(
                entry("earlyKey0001", ", \"notBefore\": \"2026-07-01T00:00:00Z\"")
                    + ","
                    + entry("lateKey00001", ", \"notAfter\": \"2026-05-01T00:00:00Z\"")
                    + ","
                    + entry("goneKey00001", ", \"revoked\": true")),
            NOW);
    assertThat(table.authenticate("mem_earlyKey0001_" + SECRET)).isEmpty();
    assertThat(table.authenticate("mem_lateKey00001_" + SECRET)).isEmpty();
    assertThat(table.authenticate("mem_goneKey00001_" + SECRET)).isEmpty();
  }

  @Test
  void aMalformedFileIsRefusedAtStart() throws Exception {
    assertThatIllegalStateException()
        .isThrownBy(
            () -> PrincipalsFile.open(file(entry("annKey000001", ", \"revokd\": true")), NOW))
        .withMessageContaining("unknown field 'revokd'");
    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                PrincipalsFile.open(
                    file(entry("annKey000001", "") + "," + entry("annKey000001", "")), NOW))
        .withMessageContaining("appears twice");
    assertThatIllegalStateException()
        .isThrownBy(() -> PrincipalsFile.open(file(entry("short", "")), NOW))
        .withMessageContaining("keyId");
    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                PrincipalsFile.open(
                    file(entry("annKey000001", ", \"authorities\": [\"WIZARD\"]")), NOW))
        .withMessageContaining("WIZARD");
    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                PrincipalsFile.open(
                    file(
                        "{\"keyId\": \"annKey000001\", \"secretSha256\": \""
                            + digest()
                            + "\", \"id\": \"ann\", \"type\": \"user\"}"),
                    NOW))
        .withMessageContaining("tenants");
    assertThatIllegalStateException()
        .isThrownBy(() -> PrincipalsFile.open(temp.resolve("absent.json"), NOW))
        .withMessageContaining("does not exist");
  }

  @Test
  void partitionPrefixesMatchOnlyWhatTheyName() throws Exception {
    var table =
        PrincipalsFile.open(
            file(entry("annKey000001", ", \"partitions\": [\"ch-*\", \"ops\"]")), NOW);
    var binding = table.authenticate("mem_annKey000001_" + SECRET).orElseThrow();
    assertThat(binding.allowsPartition("ch-general")).isTrue();
    assertThat(binding.allowsPartition("ops")).isTrue();
    assertThat(binding.allowsPartition("opsx")).isFalse();
    assertThat(binding.allowsPartition("leadership")).isFalse();
  }
}
