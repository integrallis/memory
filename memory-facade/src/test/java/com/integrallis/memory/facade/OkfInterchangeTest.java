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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.okf.OkfExport;
import com.integrallis.memory.core.okf.OkfImport;
import com.integrallis.memory.core.okf.OkfValidator;
import com.integrallis.memory.security.PiiHandling;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * OKF interchange through the facade (#19, #20): {@link Memory#importOkf} and {@link
 * Memory#exportOkf} reach the core import and export as a principal, so an import is held to the
 * write policy and the secured store's checks, and an export reads only what the caller may read.
 * The round trip is the one {@code OkfExport} guarantees: an imported bundle, exported and imported
 * into an empty store, gives the same records.
 */
class OkfInterchangeTest {

  static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  static final Principal SELF = Principal.user("jordan", "acme");

  static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  @TempDir Path dir;

  private final Memory first = Memory.builder().embedder(EMBEDDER).build();
  private final Memory second = Memory.builder().embedder(EMBEDDER).build();

  @AfterEach
  void tearDown() {
    first.close();
    second.close();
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

  /** What a record says, without access signals: the round trip's unit of comparison. */
  static Map<String, Map<String, String>> said(Memory memory) {
    var out = new TreeMap<String, Map<String, String>>();
    for (var r : memory.since(SELF, SCOPE, Instant.MIN)) {
      var fields = new TreeMap<String, String>();
      fields.put("type", r.typeId());
      fields.put("content", r.content());
      fields.put("validFrom", r.validity().validFrom().toString());
      fields.put("hash", r.contentHash());
      r.metadata().forEach((k, v) -> fields.put("meta." + k, v));
      out.put(r.id(), fields);
    }
    return out;
  }

  @Test
  void anImportedBundleExportsAndImportsIntoAnEmptyStoreAsTheSameRecords() throws IOException {
    var report = first.importOkf(SELF, SCOPE, bundle(dir.resolve("in")));
    assertThat(report.of(OkfImport.Outcome.ADMITTED))
        .extracting(OkfImport.Item::conceptId)
        .containsExactly("facts/deploy-freeze", "people/jordan");
    // The unknown key is kept and reported, never dropped silently (#19).
    assertThat(report.homeless().get("people/jordan")).anyMatch(k -> k.contains("team"));

    var tree = first.exportOkf(SELF, SCOPE);
    OkfExport.writeTree(tree, dir.resolve("out"));
    assertThat(tree).containsKeys("facts/deploy-freeze.md", "people/jordan.md", "MEMORY.md");
    assertThat(OkfValidator.validate(dir.resolve("out"), java.time.Instant.now()).errors())
        .isEmpty();

    var again = second.importOkf(SELF, SCOPE, dir.resolve("out"));
    assertThat(again.of(OkfImport.Outcome.ADMITTED)).hasSize(2);
    assertThat(said(second)).isNotEmpty().isEqualTo(said(first));
  }

  @Test
  void aSecondImportOfTheSameBundleWritesNothing() throws IOException {
    var in = bundle(dir.resolve("in"));
    first.importOkf(SELF, SCOPE, in);
    var before = said(first);

    var again = first.importOkf(SELF, SCOPE, in);

    assertThat(again.items()).allMatch(i -> i.outcome() == OkfImport.Outcome.DUPLICATE);
    assertThat(said(first)).isEqualTo(before);
  }

  @Test
  void aWritePolicyThatDoesNotAdmitImportRefusesTheWholeImportBeforeReadingIt() throws IOException {
    first.engine().writePolicies(WritePolicies.of(WritePolicy.of("HUMAN", "HUMAN"), Map.of()));

    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> first.importOkf(SELF, SCOPE, bundle(dir.resolve("in"))))
        .withMessageContaining("does not admit IMPORT");
    assertThat(first.engine().records(SCOPE)).isEmpty();
  }

  @Test
  void aPrincipalThatMayNotActForTheScopeNeitherImportsNorExports() throws IOException {
    var stranger = Principal.user("riley", "acme");
    var in = bundle(dir.resolve("in"));

    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> first.importOkf(stranger, SCOPE, in));
    first.importOkf(SELF, SCOPE, in);
    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> first.exportOkf(stranger, SCOPE));
  }

  @Test
  void aReadOnlyAttachmentRefusesEveryConceptAndStoresNothing() throws IOException {
    var agent = Principal.agent("planner", "acme", "jordan");
    first.attach(agent, SCOPE, AccessMode.READ_ONLY);

    var report = first.importOkf(agent, SCOPE, bundle(dir.resolve("in")));

    assertThat(report.items()).allMatch(i -> i.outcome() == OkfImport.Outcome.REFUSED);
    assertThat(first.engine().records(SCOPE)).isEmpty();
  }

  @Test
  void aRedactingPiiPolicyRefusesAConceptCarryingPiiRatherThanStoreItRewritten()
      throws IOException {
    try (var redacting =
        Memory.builder().embedder(EMBEDDER).piiHandling(PiiHandling.REDACT).build()) {
      var in = bundle(dir.resolve("in"));
      write(
          in.resolve("people/riley.md"),
          """
          ---
          type: Person
          title: Riley
          description: Riley's contact.
          ---

          # Riley

          Riley is reachable at riley@example.com.
          """);

      var report = redacting.importOkf(SELF, SCOPE, in);

      assertThat(report.of(OkfImport.Outcome.REFUSED))
          .extracting(OkfImport.Item::conceptId)
          .containsExactly("people/riley");
      assertThat(report.of(OkfImport.Outcome.ADMITTED)).hasSize(2);
      assertThat(redacting.engine().records(SCOPE))
          .extracting(MemoryRecord::content)
          .noneMatch(c -> c.contains("riley@example.com"));
    }
  }

  @Test
  void aBundleTheValidatorFindsErrorsInIsRefusedWithItsFindingsAndNothingIsWritten()
      throws IOException {
    var in = bundle(dir.resolve("in"));
    write(in.resolve("notes/loose.md"), "Just a line of text, with no front matter.\n");

    assertThatExceptionOfType(OkfValidator.InvalidBundleException.class)
        .isThrownBy(() -> first.importOkf(SELF, SCOPE, in))
        .satisfies(
            e ->
                assertThat(e.result().errors())
                    .anyMatch(f -> f.contains("notes/loose.md") && f.contains("frontmatter")))
        .withMessageContaining("notes/loose.md");
    assertThat(first.engine().records(SCOPE)).isEmpty();
  }

  /**
   * Review of #469: trust is not part of what a reading says, so changing the trust a deployment
   * gives imports does not make an unchanged re-import supersede its earlier reading.
   */
  @Test
  void aChangedImportTrustDoesNotMakeAnUnchangedReimportSupersede() throws IOException {
    var in = bundle(dir.resolve("in"));
    first.importOkf(SELF, SCOPE, in);
    var before = said(first);

    var again =
        first.importOkf(SELF, SCOPE, in, com.integrallis.memory.api.provenance.Trust.UNTRUSTED);

    assertThat(again.items()).allMatch(i -> i.outcome() == OkfImport.Outcome.DUPLICATE);
    assertThat(said(first)).isEqualTo(before);
  }

  @Test
  void anExportNeverOverwritesADirectoryThatHoldsAnything() throws IOException {
    first.importOkf(SELF, SCOPE, bundle(dir.resolve("in")));
    write(dir.resolve("out/keep.md"), "mine");

    var tree = first.exportOkf(SELF, SCOPE);
    assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(() -> OkfExport.writeTree(tree, dir.resolve("out")));
    assertThat(Files.readString(dir.resolve("out/keep.md"))).isEqualTo("mine");
  }
}
