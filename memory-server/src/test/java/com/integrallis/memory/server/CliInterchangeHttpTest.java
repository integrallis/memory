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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.cli.CliEnvironment;
import com.integrallis.memory.cli.EmbedderSource;
import com.integrallis.memory.cli.MemoryCli;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The command line's {@code export}, {@code import}, {@code forget} and {@code erase} against a
 * memory-server on a real port, and across the two modes: a bundle exported from the server and
 * imported into an empty embedded store (and the other way round) gives the same records, id for
 * id, because both stores hold the same tenant and user. The server is booted with erasure enabled
 * and a shared-secret authority, so the remote erasure is exercised past its gates; without the
 * credential it is denied, as it is with the default deny-all authority. Parity of every command's
 * exit codes and document shapes is {@code CliParityTest}.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "memory.server.erasure.enabled=true",
      "memory.server.erasure.shared-secret=cli-erasure-secret"
    })
@ActiveProfiles("test")
class CliInterchangeHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort int port;

  @org.springframework.beans.factory.annotation.Value("${memory.server.token}")
  String token;

  @Autowired Embedder embedder;

  @TempDir Path temp;

  private record Run(int exit, String out, String err) {
    JsonNode json() {
      return JSON.readTree(out);
    }
  }

  private Run run(Map<String, String> extra, List<String> args) {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    int exit;
    try (var outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
        var errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      var variables = new HashMap<String, String>(extra);
      variables.put("MEMORY_HOME", temp.resolve("home").toString());
      variables.put("MEMORY_TOKEN", token);
      exit =
          MemoryCli.run(
              new CliEnvironment(
                  variables,
                  temp.resolve("home"),
                  "jordan",
                  outStream,
                  errStream,
                  EmbedderSource.of("the server's embedder", embedder)),
              args.toArray(String[]::new));
    }
    return new Run(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private Run remote(String user, String... args) {
    return remote(Map.of(), user, args);
  }

  private Run remote(Map<String, String> env, String user, String... args) {
    var all = new ArrayList<>(List.of("--server", "http://127.0.0.1:" + port, "--user", user));
    all.addAll(List.of(args));
    return run(env, all);
  }

  private Run embedded(Path store, String user, String... args) {
    var all = new ArrayList<>(List.of("--store", store.toString(), "--user", user));
    all.addAll(List.of(args));
    return run(Map.of(), all);
  }

  /** A small OKF v0.2 bundle written for these tests (the facade's and the REST test's). */
  private Path bundle() throws IOException {
    var root = temp.resolve("in");
    for (var file : OkfHttpTest.bundle().entrySet()) {
      var target = root.resolve(file.getKey());
      Files.createDirectories(target.getParent());
      Files.writeString(target, file.getValue(), StandardCharsets.UTF_8);
    }
    return root;
  }

  /** A segment's records as {@code list --all} prints them, by id, without access signals. */
  private static Map<String, String> said(Run listed) {
    assertThat(listed.exit()).as(listed.err()).isZero();
    var out = new TreeMap<String, String>();
    for (var item : listed.json().get("items")) {
      out.put(
          item.get("id").asString(),
          String.join(
              "|",
              item.get("type").asString(),
              item.get("content").asString(),
              item.get("contentHash").asString(),
              item.get("validFrom").asString(),
              item.get("authority").asString()));
    }
    return out;
  }

  @Test
  void aBundleImportedRemoteExportedRemoteAndImportedIntoAnEmptyEmbeddedStoreIsTheSame()
      throws IOException {
    var imported = remote("okf-remote", "import", "--okf", bundle().toString(), "-o", "json");
    assertThat(imported.exit()).as(imported.err()).isZero();
    assertThat(imported.json().get("counts").get("ADMITTED").asInt()).isEqualTo(2);

    var out = temp.resolve("from-server");
    var exported = remote("okf-remote", "export", "--okf", out.toString(), "-o", "json");
    assertThat(exported.exit()).as(exported.err()).isZero();
    assertThat(out.resolve("facts/deploy-freeze.md")).exists();

    var store = temp.resolve("embedded-store");
    var again = embedded(store, "okf-remote", "import", "--okf", out.toString(), "-o", "json");
    assertThat(again.exit()).as(again.err()).isZero();
    assertThat(again.json().get("counts").get("ADMITTED").asInt()).isEqualTo(2);

    var fromServer = said(remote("okf-remote", "list", "--all", "-o", "json"));
    assertThat(fromServer).hasSize(2);
    assertThat(said(embedded(store, "okf-remote", "list", "--all", "-o", "json")))
        .isEqualTo(fromServer);

    // A second remote import of the same bundle writes nothing.
    var twice = remote("okf-remote", "import", "--okf", bundle().toString(), "-o", "json");
    assertThat(twice.json().get("counts").get("DUPLICATE").asInt()).isEqualTo(2);
    assertThat(said(remote("okf-remote", "list", "--all", "-o", "json"))).isEqualTo(fromServer);
  }

  @Test
  void aBundleExportedFromAnEmbeddedStoreImportsIntoAnEmptyServerSegmentAsTheSameRecords()
      throws IOException {
    var store = temp.resolve("embedded-origin");
    assertThat(embedded(store, "okf-embedded", "import", "--okf", bundle().toString()).exit())
        .isZero();
    var out = temp.resolve("from-store");
    assertThat(embedded(store, "okf-embedded", "export", "--okf", out.toString()).exit()).isZero();

    var imported = remote("okf-embedded", "import", "--okf", out.toString(), "-o", "json");
    assertThat(imported.exit()).as(imported.err()).isZero();

    assertThat(said(remote("okf-embedded", "list", "--all", "-o", "json")))
        .hasSize(2)
        .isEqualTo(said(embedded(store, "okf-embedded", "list", "--all", "-o", "json")));
  }

  @Test
  void aRemoteImportOfAnInvalidBundleIsRefusedWithTheValidatorsFindings() throws IOException {
    var in = bundle();
    Files.writeString(in.resolve("notes.md"), "Just a line of text, with no front matter.\n");

    var run = remote("okf-invalid", "import", "--okf", in.toString(), "-o", "json");

    assertThat(run.exit()).isEqualTo(1);
    assertThat(run.err()).contains("422").contains("notes.md").contains("frontmatter");
    assertThat(said(remote("okf-invalid", "list", "--all", "-o", "json"))).isEmpty();
  }

  @Test
  void aRemoteForgetPreviewsThenAppliesAgainstTheReviewedStateAndCertifies() {
    var id =
        remote(
                "forgetter",
                "remember",
                "On Monday the deploy failed.",
                "-t",
                "episodic",
                "-o",
                "json")
            .json()
            .get("memory")
            .get("id")
            .asString();
    var preview = remote("forgetter", "forget", "--type", "episodic", "-o", "json");
    assertThat(preview.exit()).as(preview.err()).isZero();
    assertThat(preview.json().get("ids").toString()).contains(id);

    var stale =
        remote("forgetter", "forget", "--type", "episodic", "--apply", "--expect-state", "beef");
    assertThat(stale.exit()).isEqualTo(4);

    var applied =
        remote(
            "forgetter",
            "forget",
            "--type",
            "episodic",
            "--apply",
            "--expect-state",
            preview.json().get("state").asString(),
            "-o",
            "json");
    assertThat(applied.exit()).as(applied.err()).isZero();
    assertThat(applied.json().get("certificate").get("forgotten").toString()).contains(id);
    assertThat(remote("forgetter", "get", id, "-o", "json").json().get("current").asBoolean())
        .isFalse();
  }

  @Test
  void aRemoteEraseIsDeniedWithoutTheCredentialAndErasesWithIt() {
    remote("erased-user", "remember", "The vault code is 4417.");
    var erase =
        new String[] {
          "erase",
          "--request-id",
          "dsar-cli-1",
          "--issued-by",
          "dpo",
          "--confirm-segment",
          "default/erased-user",
          "-o",
          "json"
        };

    assertThat(remote("erased-user", erase).exit()).isEqualTo(3);
    assertThat(remote(Map.of("MEMORY_ERASURE_CREDENTIAL", "guess"), "erased-user", erase).exit())
        .isEqualTo(3);
    assertThat(said(remote("erased-user", "list", "--all", "-o", "json"))).hasSize(1);

    var credential = Map.of("MEMORY_ERASURE_CREDENTIAL", "cli-erasure-secret");
    var dry = new ArrayList<>(List.of(erase));
    dry.add("--dry-run");
    var dryRun = remote(credential, "erased-user", dry.toArray(String[]::new));
    assertThat(dryRun.exit()).as(dryRun.err()).isZero();
    assertThat(dryRun.json().get("wouldEraseRecords").asInt()).isEqualTo(1);

    var done = remote(credential, "erased-user", erase);
    assertThat(done.exit()).as(done.err()).isZero();
    assertThat(done.json().get("kind").asString()).isEqualTo("erased");
    assertThat(done.json().get("recordsErased").asInt()).isEqualTo(1);
    assertThat(done.json().get("approvedBy").asString()).isNotBlank();
    assertThat(said(remote("erased-user", "list", "--all", "-o", "json"))).isEmpty();

    // Where it stands (#317): hidden now, purged by the background pass before its deadline.
    var status =
        remote(
            credential,
            "erased-user",
            "erase",
            "--status",
            "--request-id",
            "dsar-cli-1",
            "-o",
            "json");
    assertThat(status.exit()).as(status.err()).isZero();
    assertThat(status.json().get("kind").asString()).isEqualTo("erasure-status");
    assertThat(status.json().get("purgeStatus").asString()).isEqualTo("PENDING");
    assertThat(status.json().get("purgeDeadline").asString()).isNotBlank();
    assertThat(
            remote("erased-user", "erase", "--status", "--request-id", "dsar-cli-1", "-o", "json")
                .exit())
        .as("the status is the authority's to show, as the erasure is")
        .isEqualTo(6);

    // The operator's view in /api/v1/config, through `memory config`.
    var reported =
        remote("erased-user", "config", "-o", "json").json().get("backend").get("reported");
    assertThat(reported.get("erasure.pending").asString()).isEqualTo("1");
    assertThat(reported.get("erasure.ledgerEntries").asString()).isEqualTo("1");
    assertThat(reported.get("erasure.oldestPurgeDeadline").asString())
        .isEqualTo(status.json().get("purgeDeadline").asString());
    assertThat(reported.get("erasure.purgePasses").asString()).matches("\\d+");
  }
}
