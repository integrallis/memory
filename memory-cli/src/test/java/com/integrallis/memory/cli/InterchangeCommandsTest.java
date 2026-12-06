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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * {@code export}, {@code import}, {@code forget} and {@code erase} against an embedded store: the
 * documents they write, their exit codes, and that each does what it says to the store. The same
 * commands against a real memory-server are {@code CliParityTest} and {@code
 * CliInterchangeHttpTest} in memory-server.
 */
class InterchangeCommandsTest {

  @TempDir Path home;

  private CliRun memory(Path store, Map<String, String> env, String... args) {
    var all = new ArrayList<String>(List.of("--store", store.toString()));
    all.addAll(List.of(args));
    return CliRun.in(home, env, all.toArray(String[]::new));
  }

  private CliRun memory(Path store, String... args) {
    return memory(store, Map.of(), args);
  }

  /** A small OKF v0.2 bundle written for these tests: two concepts, one with an unknown key. */
  static Path bundle(Path root) throws IOException {
    write(
        root.resolve("index.md"),
        """
        ---
        okf_version: "0.2"
        ---

        # Team notes

        * [Deploy freeze](facts/deploy-freeze.md) - Deploys are frozen on Fridays.
        * [Jordan](people/jordan.md) - Jordan runs the platform team.
        """);
    write(
        root.resolve("facts/deploy-freeze.md"),
        """
        ---
        type: Policy
        title: Deploy freeze
        description: Deploys are frozen on Fridays.
        tags: [ops]
        generated: { by: human/riley, at: 2026-10-01T09:00:00Z }
        status: stable
        ---

        # Deploy freeze

        Deploys are frozen on Fridays. Ask [Jordan](../people/jordan.md) for an exception.
        """);
    write(
        root.resolve("people/jordan.md"),
        """
        ---
        type: Person
        title: Jordan
        description: Jordan runs the platform team.
        team: platform
        generated: { by: human/riley, at: 2026-10-02T09:00:00Z }
        ---

        # Jordan

        Jordan runs the platform team and approves deploy-freeze exceptions.
        """);
    return root;
  }

  static void write(Path file, String text) throws IOException {
    Files.createDirectories(file.getParent());
    Files.writeString(file, text, StandardCharsets.UTF_8);
  }

  /** The store's records as {@code list --all} prints them, by id, without access signals. */
  private Map<String, String> said(Path store) {
    var run = memory(store, "list", "--all", "-o", "json");
    assertThat(run.exit()).as(run.err()).isZero();
    var out = new TreeMap<String, String>();
    for (JsonNode item : run.json().get("items")) {
      out.put(
          item.get("id").asString(),
          item.get("type").asString()
              + "|"
              + item.get("content").asString()
              + "|"
              + item.get("contentHash").asString()
              + "|"
              + item.get("validFrom").asString()
              + "|"
              + item.get("authority").asString());
    }
    return out;
  }

  // ---------------------------------------------------------------- export and import

  @Test
  void importExportImportIntoAnEmptyStoreGivesTheSameRecords() throws IOException {
    var origin = home.resolve("origin");
    var copy = home.resolve("copy");

    var imported =
        memory(origin, "import", "--okf", bundle(home.resolve("in")).toString(), "-o", "json");
    assertThat(imported.exit()).as(imported.err()).isZero();
    assertThat(imported.json().get("kind").asString()).isEqualTo("imported");
    assertThat(imported.json().get("declaredVersion").asString()).isEqualTo("0.2");
    assertThat(imported.json().get("counts").get("ADMITTED").asInt()).isEqualTo(2);
    assertThat(imported.json().get("homeless").get("people/jordan").toString()).contains("team");

    var out = home.resolve("out");
    var exported = memory(origin, "export", "--okf", out.toString(), "-o", "json");
    assertThat(exported.exit()).as(exported.err()).isZero();
    assertThat(exported.json().get("kind").asString()).isEqualTo("exported");
    assertThat(exported.json().get("files").toString())
        .contains("facts/deploy-freeze.md", "people/jordan.md", "MEMORY.md");
    assertThat(out.resolve("people/jordan.md")).exists();

    var again = memory(copy, "import", "--okf", out.toString(), "-o", "json");
    assertThat(again.exit()).as(again.err()).isZero();
    assertThat(again.json().get("counts").get("ADMITTED").asInt()).isEqualTo(2);

    assertThat(said(copy)).hasSize(2).isEqualTo(said(origin));
  }

  @Test
  void aSecondImportOfTheSameBundleWritesNothing() throws IOException {
    var store = home.resolve("store");
    var in = bundle(home.resolve("in"));
    memory(store, "import", "--okf", in.toString());
    var before = said(store);

    var again = memory(store, "import", "--okf", in.toString(), "-o", "json");

    assertThat(again.exit()).as(again.err()).isZero();
    assertThat(again.json().get("counts").get("DUPLICATE").asInt()).isEqualTo(2);
    assertThat(said(store)).isEqualTo(before);
  }

  @Test
  void anImportUnderAPolicyThatDoesNotAdmitImportExits3AndWritesNothing() throws IOException {
    var store = home.resolve("store");

    var run =
        memory(
            store,
            Map.of("MEMORY_ADMISSION_MAY_ADMIT", "HUMAN"),
            "import",
            "--okf",
            bundle(home.resolve("in")).toString(),
            "-o",
            "json");

    assertThat(run.exit()).isEqualTo(ExitCode.REFUSED.code());
    assertThat(run.err()).contains("does not admit IMPORT");
    assertThat(said(store)).isEmpty();
  }

  @Test
  void anExportIntoADirectoryThatHoldsAnythingExits4AndTouchesNothing() throws IOException {
    var store = home.resolve("store");
    memory(store, "remember", "The office is in Leeds.");
    write(home.resolve("out/keep.md"), "mine");

    var run = memory(store, "export", "--okf", home.resolve("out").toString());

    assertThat(run.exit()).isEqualTo(ExitCode.CONFLICT.code());
    assertThat(Files.readString(home.resolve("out/keep.md"))).isEqualTo("mine");
  }

  @Test
  void anInvalidBundleIsRefusedWithTheValidatorsFindingsAndNothingIsWritten() throws IOException {
    var store = home.resolve("store");
    var in = bundle(home.resolve("in"));
    write(in.resolve("notes/loose.md"), "Just a line of text, with no front matter.\n");

    var run = memory(store, "import", "--okf", in.toString(), "-o", "json");

    assertThat(run.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(run.err()).contains("not a valid OKF bundle").contains("notes/loose.md");
    assertThat(said(store)).isEmpty();
  }

  @Test
  void importingADirectoryThatDoesNotExistExits6() {
    var run = memory(home.resolve("store"), "import", "--okf", home.resolve("nope").toString());
    assertThat(run.exit()).isEqualTo(ExitCode.NOT_FOUND.code());
  }

  // ---------------------------------------------------------------- forget

  @Test
  void forgetPreviewsThenAppliesAgainstTheReviewedStateAndCertifies() {
    var store = home.resolve("store");
    var episode =
        memory(store, "remember", "On Tuesday the VPN failed.", "-t", "episodic", "-o", "json")
            .json()
            .get("memory")
            .get("id")
            .asString();
    memory(store, "remember", "The office is in Leeds.");

    var preview = memory(store, "forget", "--type", "episodic", "-o", "json");
    assertThat(preview.exit()).as(preview.err()).isZero();
    assertThat(preview.json().get("kind").asString()).isEqualTo("forget-preview");
    assertThat(preview.json().get("ids").toString()).contains(episode);
    assertThat(said(store)).hasSize(2);
    var state = preview.json().get("state").asString();

    var applied =
        memory(
            store,
            "forget",
            "--type",
            "episodic",
            "--apply",
            "--expect-state",
            state,
            "--reason",
            "asked",
            "-o",
            "json");
    assertThat(applied.exit()).as(applied.err()).isZero();
    assertThat(applied.json().get("kind").asString()).isEqualTo("forgotten");
    var certificate = applied.json().get("certificate");
    assertThat(certificate.get("forgotten").toString()).contains(episode);
    assertThat(certificate.get("authority").asString()).isEqualTo("HUMAN");
    assertThat(certificate.get("reason").asString()).isEqualTo("asked");
    assertThat(certificate.get("state").asString()).isEqualTo(state);
    // Retired, not deleted: still readable by id, no longer current.
    var get = memory(store, "get", episode, "-o", "json");
    assertThat(get.exit()).isZero();
    assertThat(get.json().get("current").asBoolean()).isFalse();
  }

  /** #85: the query selector from the command line, still a dry run first. */
  @Test
  void forgetByQueryListsRecallsTopAnswerAndNeedsTheReviewedState() {
    var store = home.resolve("store");
    var vpn =
        memory(store, "remember", "On Tuesday the VPN failed.", "-o", "json")
            .json()
            .get("memory")
            .get("id")
            .asString();
    memory(store, "remember", "The office is in Leeds.");

    var preview =
        memory(store, "forget", "--query", "VPN failed", "--limit", "1", "-o", "json");
    assertThat(preview.exit()).as(preview.err()).isZero();
    assertThat(preview.json().get("ids")).hasSize(1);
    assertThat(preview.json().get("ids").get(0).asString()).isEqualTo(vpn);
    assertThat(preview.json().get("selector").asString())
        .isEqualTo("query=\"VPN failed\" limit=1");

    var applied =
        memory(
            store,
            "forget",
            "--query",
            "VPN failed",
            "--limit",
            "1",
            "--apply",
            "--expect-state",
            preview.json().get("state").asString(),
            "-o",
            "json");
    assertThat(applied.exit()).as(applied.err()).isZero();
    assertThat(applied.json().get("certificate").get("forgotten").toString()).contains(vpn);
    assertThat(memory(store, "forget", "--limit", "1").exit()).isEqualTo(ExitCode.USAGE.code());
  }

  @Test
  void forgetApplyAgainstAStateTheSegmentHasLeftExits4AndForgetsNothing() {
    var store = home.resolve("store");
    memory(store, "remember", "On Tuesday the VPN failed.", "-t", "episodic");
    var state =
        memory(store, "forget", "--type", "episodic", "-o", "json").json().get("state").asString();
    memory(store, "remember", "On Wednesday it worked.", "-t", "episodic");

    var applied = memory(store, "forget", "--type", "episodic", "--apply", "--expect-state", state);

    assertThat(applied.exit()).isEqualTo(ExitCode.CONFLICT.code());
    assertThat(applied.err()).contains("moved");
    var listed = memory(store, "list", "--current", "-o", "json");
    assertThat(listed.json().get("items")).hasSize(2);
  }

  @Test
  void forgetApplyWithoutTheReviewedStateIsAUsageError() {
    var run = memory(home.resolve("store"), "forget", "--type", "episodic", "--apply");
    assertThat(run.exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(run.err()).contains("--expect-state");
  }

  @Test
  void forgetWithoutASelectorOrAsAnAgentIsAUsageError() {
    assertThat(memory(home.resolve("store"), "forget").exit()).isEqualTo(ExitCode.USAGE.code());
    assertThat(
            memory(home.resolve("store"), "--agent", "planner", "forget", "--type", "episodic")
                .exit())
        .isEqualTo(ExitCode.USAGE.code());
  }

  // ---------------------------------------------------------------- erase

  private static final List<String> ERASE =
      List.of(
          "erase",
          "--request-id",
          "dsar-1",
          "--issued-by",
          "dpo",
          "--confirm-segment",
          "default/jordan",
          "-o",
          "json");

  private CliRun erase(Path store, Map<String, String> env, String... extra) {
    var args = new ArrayList<>(ERASE);
    args.addAll(List.of(extra));
    return memory(store, env, args.toArray(String[]::new));
  }

  @Test
  void eraseIsOffByDefaultAndExits6WithNothingErased() {
    var store = home.resolve("store");
    memory(store, "remember", "The office is in Leeds.");

    var run = erase(store, Map.of());

    assertThat(run.exit()).isEqualTo(ExitCode.NOT_FOUND.code());
    assertThat(run.err()).contains("MEMORY_ERASURE_ENABLED");
    assertThat(said(store)).hasSize(1);
  }

  @Test
  void enabledEraseWithoutAnAuthorityIsDeniedAndErasesNothing() {
    var store = home.resolve("store");
    memory(store, "remember", "The office is in Leeds.");

    var run = erase(store, Map.of("MEMORY_ERASURE_ENABLED", "true"));

    assertThat(run.exit()).isEqualTo(ExitCode.REFUSED.code());
    assertThat(run.err()).contains("no erasure authority is configured");
    assertThat(said(store)).hasSize(1);
  }

  @Test
  void aWrongCredentialIsDeniedAndAMisstatedSegmentIsRefused() {
    var store = home.resolve("store");
    memory(store, "remember", "The office is in Leeds.");
    var env =
        Map.of(
            "MEMORY_ERASURE_ENABLED", "true",
            "MEMORY_ERASURE_SHARED_SECRET", "s3cret",
            "MEMORY_ERASURE_CREDENTIAL", "guess");

    assertThat(erase(store, env).exit()).isEqualTo(ExitCode.REFUSED.code());
    var misstated =
        memory(
            store,
            Map.of(
                "MEMORY_ERASURE_ENABLED", "true",
                "MEMORY_ERASURE_SHARED_SECRET", "s3cret",
                "MEMORY_ERASURE_CREDENTIAL", "s3cret"),
            "erase",
            "--request-id",
            "dsar-1",
            "--issued-by",
            "dpo",
            "--confirm-segment",
            "default/riley");
    assertThat(misstated.exit()).isEqualTo(ExitCode.ERROR.code());
    assertThat(misstated.err()).contains("confirmSegment");
    assertThat(said(store)).hasSize(1);
  }

  @Test
  void anAuthorisedEraseRemovesTheSegmentAndItsBytesAndADryRunRemovesNothing() throws IOException {
    var store = home.resolve("store");
    memory(store, "remember", "The vault code is 4417.");
    var env =
        Map.of(
            "MEMORY_ERASURE_ENABLED", "true",
            "MEMORY_ERASURE_SHARED_SECRET", "s3cret",
            "MEMORY_ERASURE_CREDENTIAL", "s3cret");

    var dry = erase(store, env, "--dry-run");
    assertThat(dry.exit()).as(dry.err()).isZero();
    assertThat(dry.json().get("kind").asString()).isEqualTo("erase-dry-run");
    assertThat(dry.json().get("wouldEraseRecords").asInt()).isEqualTo(1);
    assertThat(said(store)).hasSize(1);

    var run = erase(store, env);
    assertThat(run.exit()).as(run.err()).isZero();
    var json = run.json();
    assertThat(json.get("kind").asString()).isEqualTo("erased");
    assertThat(json.get("segment").asString()).isEqualTo("default/jordan");
    assertThat(json.get("recordsErased").asInt()).isEqualTo(1);
    // #474: the certificate names the approver the authority established (the shared secret's
    // holder), never the segment's user (the subject) and never the --issued-by value.
    assertThat(json.get("issuedBy").asString()).isEqualTo("shared-secret-holder");
    assertThat(json.get("approvedBy").asString()).isEqualTo("shared-secret-holder");
    assertThat(run.out()).doesNotContain("\"jordan\"").doesNotContain("\"dpo\"");
    assertThat(json.get("purgeStatus").asString()).isEqualTo("PURGED");
    assertThat(said(store)).isEmpty();
    // Where it stands: purged before the command returned, and the store's config says so.
    var status = memory(store, env, "erase", "--status", "--request-id", "dsar-1", "-o", "json");
    assertThat(status.exit()).as(status.err()).isZero();
    assertThat(status.json().get("kind").asString()).isEqualTo("erasure-status");
    assertThat(status.json().get("purgeStatus").asString()).isEqualTo("PURGED");
    assertThat(status.json().get("recordsErased").asInt()).isEqualTo(1);
    assertThat(memory(store, "erase", "--status", "--request-id", "dsar-1").exit())
        .as("off unless enabled, as the erasure itself is")
        .isEqualTo(ExitCode.NOT_FOUND.code());
    var reported = memory(store, env, "config", "-o", "json").json().get("backend").get("reported");
    assertThat(reported.get("erasure.pending").asString()).isEqualTo("0");
    assertThat(reported.get("erasure.ledgerEntries").asString()).isEqualTo("1");
    assertThat(reported.get("erasure.oldestPurgeDeadline").asString()).isEmpty();
    // The bytes left the store's files before the command returned.
    try (var files = Files.walk(store)) {
      for (var file : files.filter(Files::isRegularFile).toList()) {
        assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1))
            .as(file.toString())
            .doesNotContain("4417");
      }
    }
  }
}
