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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.dataformat.yaml.YAMLMapper;

/** {@code memory config}: the effective settings, where each came from, and the backend's own. */
class ConfigCommandTest {

  @TempDir Path home;

  @Test
  void defaultsAreReportedWithTheirSource() {
    var run = CliRun.in(home, "config", "--show-source", "-o", "json");

    assertThat(run.exit()).isZero();
    assertThat(run.err()).isEmpty();
    var json = run.json();
    assertThat(json.get("v").asInt()).isEqualTo(1);
    assertThat(json.get("kind").asString()).isEqualTo("config");
    var settings = json.get("settings");
    var sources = json.get("sources");
    assertThat(settings.get("mode").asString()).isEqualTo("embedded");
    assertThat(settings.get("store").asString()).isEqualTo(home.resolve("store").toString());
    assertThat(sources.get("store").asString()).isEqualTo("default");
    assertThat(settings.get("tenant").asString()).isEqualTo("default");
    assertThat(settings.get("user").asString()).isEqualTo("jordan");
    assertThat(sources.get("user").asString()).isEqualTo("default (os user)");
    assertThat(settings.get("output").asString()).isEqualTo("json");
    assertThat(sources.get("output").asString()).isEqualTo("flag");
    assertThat(settings.get("principal").asString()).isEqualTo("user jordan in tenant default");
  }

  @Test
  void sourcesAreOmittedUnlessAsked() {
    var json = CliRun.in(home, "config", "-o", "json").json();
    assertThat(json.has("sources")).isFalse();
    assertThat(json.get("settings").get("mode").asString()).isEqualTo("embedded");
  }

  @Test
  void aFlagBeatsTheEnvironmentWhichBeatsAProfileWhichBeatsTheDefault() {
    assertThat(CliRun.in(home, "--tenant", "proft", "profile", "create", "work").exit()).isZero();
    var env = Map.of("MEMORY_TENANT", "envt", "MEMORY_PROFILE", "work");

    var flag = CliRun.in(home, env, "config", "--show-source", "-o", "json", "--tenant", "flagt");
    assertThat(flag.json().get("settings").get("tenant").asString()).isEqualTo("flagt");
    assertThat(flag.json().get("sources").get("tenant").asString()).isEqualTo("flag");

    var fromEnv = CliRun.in(home, env, "config", "--show-source", "-o", "json").json();
    assertThat(fromEnv.get("settings").get("tenant").asString()).isEqualTo("envt");
    assertThat(fromEnv.get("sources").get("tenant").asString()).isEqualTo("env MEMORY_TENANT");
    assertThat(fromEnv.get("sources").get("profile").asString()).isEqualTo("env MEMORY_PROFILE");

    var fromProfile =
        CliRun.in(home, Map.of("MEMORY_PROFILE", "work"), "config", "--show-source", "-o", "json")
            .json();
    assertThat(fromProfile.get("settings").get("tenant").asString()).isEqualTo("proft");
    assertThat(fromProfile.get("sources").get("tenant").asString()).isEqualTo("profile work");
  }

  @Test
  void theHighestSourceNamingABackendChoosesTheMode() {
    var store = home.resolve("elsewhere").toString();
    assertThat(CliRun.in(home, "--store", store, "profile", "create", "local").exit()).isZero();

    var json =
        CliRun.in(
                home,
                "--profile",
                "local",
                "--server",
                "http://localhost:9",
                "config",
                "--local",
                "--show-source",
                "-o",
                "json")
            .json();

    assertThat(json.get("settings").get("mode").asString()).isEqualTo("remote");
    assertThat(json.get("settings").get("server").asString()).isEqualTo("http://localhost:9");
    assertThat(json.get("settings").get("store").isNull()).isTrue();
    assertThat(json.get("sources").get("store").asString())
        .isEqualTo("overridden: profile local named it, flag named --server");
  }

  @Test
  void twoBackendsAtOneLevelAreAUsageError() {
    var run =
        CliRun.in(home, "--store", home.toString(), "--server", "http://localhost:9", "config");
    assertThat(run.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(run.out()).isEmpty();
    assertThat(run.err()).contains("--store").contains("--server");
  }

  @Test
  void readingTheConfigurationNeverCreatesTheStore() {
    var store = home.resolve("not-yet");
    var json = CliRun.in(home, "--store", store.toString(), "config", "-o", "json").json();

    assertThat(json.get("backend").get("mode").asString()).isEqualTo("embedded");
    assertThat(json.get("backend").get("reported").get("persistence").asString())
        .isEqualTo(store.toString());
    assertThat(json.get("backend").get("reported").get("storeExists").asString())
        .isEqualTo("false");
    assertThat(store).doesNotExist();
  }

  @Test
  void localSkipsTheBackend() {
    var json = CliRun.in(home, "--server", "http://localhost:9", "config", "--local", "-o", "json");
    assertThat(json.exit()).isZero();
    assertThat(json.json().has("backend")).isFalse();
  }

  @Test
  void anUnreachableServerIsAnErrorNamingIt() {
    var run = CliRun.in(home, "--server", "http://127.0.0.1:9", "config");
    assertThat(run.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(run.err()).contains("http://127.0.0.1:9");
  }

  @Test
  void everyOutputFormatCarriesTheSameDocument() throws Exception {
    var json = CliRun.in(home, "config", "-o", "json").json();

    var yaml = CliRun.in(home, "config", "-o", "yaml");
    assertThat(yaml.exit()).isZero();
    var parsed = YAMLMapper.builder().build().readTree(yaml.out());
    assertThat(parsed.get("settings").get("store")).isEqualTo(json.get("settings").get("store"));
    assertThat(parsed.get("v").asInt()).isEqualTo(1);

    var ndjson = CliRun.in(home, "config", "-o", "ndjson");
    assertThat(ndjson.out().strip().lines()).hasSize(1);
    assertThat(ndjson.json().get("settings").get("store"))
        .isEqualTo(json.get("settings").get("store"));

    var human = CliRun.in(home, "config", "--show-source");
    assertThat(human.exit()).isZero();
    assertThat(human.out())
        .contains("mode")
        .contains("embedded")
        .contains(home.resolve("store").toString())
        .contains("default (os user)");
    assertThat(Files.exists(home.resolve("store"))).isFalse();
  }

  @Test
  void invalidValuesAreUsageErrors() {
    assertThat(CliRun.in(home, "config", "-o", "xml").exit()).isEqualTo(2);
    assertThat(CliRun.in(home, "--server", "ftp://x", "config").exit()).isEqualTo(2);
    assertThat(CliRun.in(home, "--tenant", " ", "config").exit()).isEqualTo(2);
    assertThat(CliRun.in(home, Map.of("MEMORY_OUTPUT", "xml"), "config").exit()).isEqualTo(2);
  }

  @Test
  void anAgentPrincipalActsForTheUser() {
    var json = CliRun.in(home, "--agent", "planner", "config", "-o", "json").json();
    assertThat(json.get("settings").get("principal").asString())
        .isEqualTo("agent planner for user jordan in tenant default");
  }
}
