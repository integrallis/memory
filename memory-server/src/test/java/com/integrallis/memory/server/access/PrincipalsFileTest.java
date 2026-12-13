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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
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
  void aRoleCannotSmuggleASecondRoleThroughTheAuthorshipDelimiter() throws Exception {
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                PrincipalsFile.open(
                    file(entry("annKey000001", ", \"roles\": [\"visitor,vp\"]")), NOW))
        .withMessageContaining("without commas");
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

  /** Longer than the interval between two checks of the file. */
  private static void pastTheCheckInterval() throws InterruptedException {
    Thread.sleep(1_100);
  }

  /** Replaces the file in one rename, as an operator's tooling does, with the given mode. */
  private void swap(Path file, String entries, String mode) throws Exception {
    var partial = temp.resolve("swap.partial");
    Files.deleteIfExists(partial);
    Files.writeString(partial, "{\"principals\": [" + entries + "]}");
    Files.setPosixFilePermissions(partial, PosixFilePermissions.fromString(mode));
    Files.move(
        partial,
        file,
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
  }

  @Test
  void aSwapRefusedForItsPermissionsCanOnlyTakeAwayAndAChmodLoadsIt() throws Exception {
    var file = file(entry("annKey000001", "") + "," + entry("carolKey0001", ""));
    var table = PrincipalsFile.open(file, NOW);
    assertThat(table.authenticate("mem_carolKey0001_" + SECRET)).isPresent();

    // Under the default umask the swapped-in file is 0644: refused, and it revokes Carol and adds
    // Dan. Neither may take effect as a widening: Carol is denied, Dan is not admitted.
    swap(
        file,
        entry("annKey000001", "")
            + ","
            + entry("carolKey0001", ", \"revoked\": true")
            + ","
            + entry("danKey000001", ""),
        "rw-r--r--");
    pastTheCheckInterval();
    assertThat(table.authenticate("mem_carolKey0001_" + SECRET))
        .as("revoked by a refused file")
        .isEmpty();
    assertThat(table.authenticate("mem_danKey000001_" + SECRET))
        .as("added by a refused file")
        .isEmpty();
    assertThat(table.authenticate("mem_annKey000001_" + SECRET))
        .as("unchanged in the refused file")
        .isPresent();

    // chmod changes neither the modification time nor the size.
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    pastTheCheckInterval();
    assertThat(table.authenticate("mem_danKey000001_" + SECRET))
        .as("loaded after chmod")
        .isPresent();
    assertThat(table.authenticate("mem_carolKey0001_" + SECRET)).isEmpty();
  }

  @Test
  void aChangeThatDoesNotParseRefusesEveryTokenUntilOneThatLoads() throws Exception {
    var file = file(entry("annKey000001", ""));
    var table = PrincipalsFile.open(file, NOW);
    Files.writeString(file, "{ not json");
    pastTheCheckInterval();
    assertThat(table.authenticate("mem_annKey000001_" + SECRET))
        .as("an unreadable change may hide a revocation")
        .isEmpty();
    swap(file, entry("annKey000001", ""), "rw-------");
    pastTheCheckInterval();
    assertThat(table.authenticate("mem_annKey000001_" + SECRET)).isPresent();
  }

  @Test
  void revokedAndTheInstantsTakeStrictJsonTypesAndNoKeyTwice() throws Exception {
    for (var loose : java.util.List.of("\"True\"", "\"yes\"", "\"1\"", "1", "\"true\"", "null")) {
      assertThatIllegalStateException()
          .as("revoked: " + loose)
          .isThrownBy(
              () ->
                  PrincipalsFile.open(file(entry("annKey000001", ", \"revoked\": " + loose)), NOW))
          .withMessageContaining("revoked");
    }
    assertThatIllegalStateException()
        .as("a duplicate key")
        .isThrownBy(
            () ->
                PrincipalsFile.open(
                    file(entry("annKey000001", ", \"revoked\": true, \"revoked\": false")), NOW))
        .withMessageContaining("revoked");
    for (var loose : java.util.List.of("1767225600", "\"2026-01-01\"", "true", "null")) {
      assertThatIllegalStateException()
          .as("notAfter: " + loose)
          .isThrownBy(
              () ->
                  PrincipalsFile.open(file(entry("annKey000001", ", \"notAfter\": " + loose)), NOW))
          .withMessageContaining("notAfter");
    }
  }

  @Test
  void aLaterRefusedFileCannotRestoreWhatAnEarlierRefusedFileRevoked() throws Exception {
    var file = file(entry("annKey000001", "") + "," + entry("carolKey0001", ""));
    var table = PrincipalsFile.open(file, NOW);
    swap(
        file,
        entry("annKey000001", "") + "," + entry("carolKey0001", ", \"revoked\": true"),
        "rw-r--r--");
    pastTheCheckInterval();
    assertThat(table.authenticate("mem_carolKey0001_" + SECRET)).isEmpty();

    // A second refused file lists Carol again, unchanged from the last file that loaded.
    swap(file, entry("annKey000001", "") + "," + entry("carolKey0001", ""), "rw-rw-rw-");
    pastTheCheckInterval();
    assertThat(table.authenticate("mem_carolKey0001_" + SECRET))
        .as("until a file loads, the table only shrinks")
        .isEmpty();
    assertThat(table.authenticate("mem_annKey000001_" + SECRET)).isPresent();

    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    pastTheCheckInterval();
    assertThat(table.authenticate("mem_carolKey0001_" + SECRET))
        .as("a file that loads decides")
        .isPresent();
  }
}
