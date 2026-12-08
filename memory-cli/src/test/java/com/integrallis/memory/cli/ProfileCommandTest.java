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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code memory profile}: named connection settings, saved from the flags given, files 0600. */
class ProfileCommandTest {

  @TempDir Path home;

  @Test
  void createSavesExactlyTheFlagsGivenAndShowReadsThemBack() {
    var created =
        CliRun.in(
            home,
            "--server",
            "http://memory.internal:8080",
            "--tenant",
            "acme",
            "profile",
            "create",
            "work",
            "-o",
            "json");
    assertThat(created.exit()).isZero();
    var json = created.json();
    assertThat(json.get("kind").asString()).isEqualTo("profile");
    assertThat(json.get("name").asString()).isEqualTo("work");
    assertThat(json.get("settings").get("server").asString())
        .isEqualTo("http://memory.internal:8080");
    assertThat(json.get("settings").get("tenant").asString()).isEqualTo("acme");
    // output was a flag too, but it describes this invocation, not a connection
    assertThat(json.get("settings").has("output")).isFalse();
    assertThat(json.get("settings").has("user")).isFalse();

    var shown = CliRun.in(home, "profile", "show", "work", "-o", "json").json();
    assertThat(shown.get("settings")).isEqualTo(json.get("settings"));
  }

  @Test
  void profileFilesAreReadableOnlyByTheirOwner() throws Exception {
    assumeTrue(home.getFileSystem().supportedFileAttributeViews().contains("posix"));
    assertThat(CliRun.in(home, "--tenant", "acme", "profile", "create", "work").exit()).isZero();

    var file = home.resolve("profiles").resolve("work.json");
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        .isEqualTo("rw-------");
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent())))
        .isEqualTo("rwx------");
  }

  @Test
  void useMakesAProfileCurrentAndConfigSaysSo() {
    CliRun.in(home, "--tenant", "acme", "profile", "create", "work");
    var used = CliRun.in(home, "profile", "use", "work");
    assertThat(used.exit()).isZero();

    var config = CliRun.in(home, "config", "--show-source", "--local", "-o", "json").json();
    assertThat(config.get("settings").get("profile").asString()).isEqualTo("work");
    assertThat(config.get("sources").get("profile").asString()).isEqualTo("current profile");
    assertThat(config.get("settings").get("tenant").asString()).isEqualTo("acme");
    assertThat(config.get("sources").get("tenant").asString()).isEqualTo("profile work");

    var shownCurrent = CliRun.in(home, "profile", "show", "-o", "json").json();
    assertThat(shownCurrent.get("name").asString()).isEqualTo("work");
  }

  @Test
  void listIsOneLinePerProfileInNdjsonAndMarksTheCurrentOne() {
    CliRun.in(home, "--tenant", "a", "profile", "create", "alpha");
    CliRun.in(home, "--tenant", "b", "profile", "create", "beta");
    CliRun.in(home, "profile", "use", "beta");

    var ndjson = CliRun.in(home, "profile", "list", "-o", "ndjson");
    assertThat(ndjson.exit()).isZero();
    var lines = ndjson.out().strip().lines().toList();
    assertThat(lines).hasSize(2);
    assertThat(lines.get(0)).contains("\"name\":\"alpha\"").contains("\"current\":false");
    assertThat(lines.get(1)).contains("\"name\":\"beta\"").contains("\"current\":true");
    assertThat(lines).allSatisfy(line -> assertThat(line).contains("\"v\":1"));

    var json = CliRun.in(home, "profile", "list", "-o", "json").json();
    assertThat(json.get("kind").asString()).isEqualTo("profiles");
    assertThat(json.get("items")).hasSize(2);

    var empty = CliRun.in(home.resolve("fresh"), "profile", "list", "-o", "ndjson");
    assertThat(empty.exit()).isZero();
    assertThat(empty.out()).isEmpty();
  }

  @Test
  void anExistingProfileIsAConflictUnlessForced() {
    CliRun.in(home, "--tenant", "a", "profile", "create", "work");

    var again = CliRun.in(home, "--tenant", "b", "profile", "create", "work");
    assertThat(again.exit()).isEqualTo(ExitCode.CONFLICT.code());
    assertThat(
            CliRun.in(home, "profile", "show", "work", "-o", "json")
                .json()
                .get("settings")
                .get("tenant")
                .asString())
        .isEqualTo("a");

    var forced = CliRun.in(home, "--tenant", "b", "profile", "create", "work", "--force");
    assertThat(forced.exit()).isZero();
    assertThat(
            CliRun.in(home, "profile", "show", "work", "-o", "json")
                .json()
                .get("settings")
                .get("tenant")
                .asString())
        .isEqualTo("b");
  }

  @Test
  void missingProfilesAreNotFound() {
    assertThat(CliRun.in(home, "profile", "show", "nope").exit())
        .isEqualTo(ExitCode.NOT_FOUND.code());
    assertThat(CliRun.in(home, "profile", "use", "nope").exit())
        .isEqualTo(ExitCode.NOT_FOUND.code());
    assertThat(CliRun.in(home, "--profile", "nope", "config").exit())
        .isEqualTo(ExitCode.NOT_FOUND.code());
    // no current profile
    assertThat(CliRun.in(home, "profile", "show").exit()).isEqualTo(ExitCode.NOT_FOUND.code());
  }

  @Test
  void badNamesAndTwoBackendsAreUsageErrors() {
    assertThat(CliRun.in(home, "profile", "create", "../escape").exit()).isEqualTo(2);
    assertThat(home.getParent().resolve("escape.json")).doesNotExist();
    assertThat(
            CliRun.in(
                    home,
                    "--store",
                    home.toString(),
                    "--server",
                    "http://localhost:9",
                    "profile",
                    "create",
                    "both")
                .exit())
        .isEqualTo(2);
    assertThat(home.resolve("profiles").resolve("both.json")).doesNotExist();
  }

  @Test
  void aStoreSavedInAProfileIsAbsolute() {
    var created =
        CliRun.in(home, "--store", "relative/dir", "profile", "create", "rel", "-o", "json");
    assertThat(created.exit()).isZero();
    assertThat(Path.of(created.json().get("settings").get("store").asString())).isAbsolute();
  }

  /**
   * #626 item 7: a hand-written profile may give a retrieval setting as a JSON boolean or number,
   * as it would write it in any JSON configuration; it is read as the same setting, and validated
   * as one. Before, {@code "rerank.enabled": true} was refused as "not a string setting".
   */
  @Test
  void aHandWrittenProfileMayGiveBooleansAndNumbersAsJson() throws Exception {
    var profiles = Files.createDirectories(home.resolve("profiles"));
    Files.writeString(
        profiles.resolve("typed.json"),
        "{\"rerank.enabled\": true, \"rerank.difficulty-gate\": 0.5, \"tenant\": \"acme\"}");

    var config = CliRun.in(home, "--profile", "typed", "config", "--local", "-o", "json");
    assertThat(config.exit()).as(config.err()).isZero();
    var settings = config.json().get("settings");
    assertThat(settings.get("rerank.enabled").asString()).isEqualTo("true");
    assertThat(settings.get("rerank.difficulty-gate").asString()).isEqualTo("0.5");
    assertThat(config.json().has("invalid")).isFalse();

    // Still validated: a gate out of range is named, with its profile.
    Files.writeString(profiles.resolve("typed.json"), "{\"rerank.difficulty-gate\": 7}");
    var invalid = CliRun.in(home, "--profile", "typed", "config", "--local", "-o", "json");
    assertThat(invalid.exit()).as(invalid.err()).isZero();
    assertThat(invalid.json().get("invalid").get("rerank.difficulty-gate").asString())
        .contains("profile typed")
        .contains("[0, 1]");

    // A container is still refused: it is no setting.
    Files.writeString(profiles.resolve("typed.json"), "{\"rerank.enabled\": [true]}");
    var refused = CliRun.in(home, "--profile", "typed", "config", "--local");
    assertThat(refused.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(refused.err()).contains("rerank.enabled");
  }
}
