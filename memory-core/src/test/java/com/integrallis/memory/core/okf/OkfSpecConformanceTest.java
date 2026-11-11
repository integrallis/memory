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
package com.integrallis.memory.core.okf;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.provenance.ComputationContract;
import com.integrallis.memory.api.provenance.ProvenanceKind;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.StaleAfter;
import com.integrallis.memory.core.LifecycleMaintenance;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.okf.OkfImport.Outcome;
import com.integrallis.memory.core.types.TypeRegistry;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #367: OKF import and validation follow the normative v0.2 text, {@code
 * GoogleCloudPlatform/knowledge-catalog/okf/SPEC.md} as last changed at {@code 62432a0}, on the
 * spec owner's own published bundles (knowledge-catalog {@code 0aa870cd}, 53 concepts).
 *
 * <p>The decision rule was fixed in the issue before the change: 53/53 admitted; 7/7 {@code
 * stale_after} datetimes carried as lifecycle; 2/2 top-level Attested Computations carried; no
 * timestamp-format warning on a spec-conformant value; a round trip whose only differences are this
 * library's {@code memory.*} keys and same-instant timestamp spelling. The okf-agent-memory
 * fixtures and the edge bundle keep passing, unchanged, in {@link OkfImportTest} and {@link
 * OkfExportTest}, so both dialects are read.
 */
class OkfSpecConformanceTest {

  private static final List<String> BUNDLES =
      List.of("acme_retail", "crypto_bitcoin", "ga4", "stackoverflow");
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "kb");
  private static final Instant NOW = Instant.parse("2026-11-10T00:00:00Z");
  private static final LocalDate VALIDATED_ON = LocalDate.parse("2026-11-10");

  /** SHA-256 of the research probe's checksum list; see the fixture test for the command. */
  private static final String RESEARCH_SUMS_SHA256 =
      "4eed06863dd94557bf965742fd3ed016c8210cd0b381cb7a9086df94f724175c";

  /** The one {@code stale_after} every dated concept in the published bundles declares. */
  private static final Instant DUE = Instant.parse("2026-12-31T00:00:00Z");

  private static final Embedder EMBEDDER =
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
  private final MemoryStore first = store();
  private final MemoryStore second = store();

  private static MemoryStore store() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(8),
        null,
        RetrievalSettings.defaults().semanticOnly());
  }

  @AfterEach
  void tearDown() {
    first.close();
    second.close();
  }

  private static Path bundle(String name) {
    return OkfImportTest.resource("okf/knowledge-catalog/" + name);
  }

  private static OkfImport.Report importInto(MemoryStore store, Path bundle) {
    return OkfImport.importBundle(
        store, SCOPE, bundle, EMBEDDER, AdmissionSettings.defaults(), NOW);
  }

  private static MemoryScope scopeOf(String bundle) {
    return MemoryScope.of("acme", bundle.replace('_', '-'));
  }

  private static MemoryRecord record(MemoryStore store, OkfImport.Report report, String id) {
    var item =
        report.items().stream().filter(i -> i.conceptId().equals(id)).findFirst().orElseThrow();
    return store.get(SCOPE, item.recordId()).orElseThrow();
  }

  // ---- the fixtures ----

  @Test
  void theFixturesAreTheSpecOwnersFilesByteForByte() throws IOException {
    var root = OkfImportTest.resource("okf/knowledge-catalog");
    // The checksum list is pinned to a digest computed outside this repository, from the list the
    // research probe recorded when it first fetched the bundles at 0aa870cd:
    //   shasum -a 256 \
    //     memory-research/research/okf-knowledge-compiler-2026-11-10/google-bundles-sha256.txt
    // So editing a fixture and its line in SHA256SUMS.txt together still fails here.
    assertThat(sha256(root.resolve("SHA256SUMS.txt"))).isEqualTo(RESEARCH_SUMS_SHA256);
    var sums = Files.readAllLines(root.resolve("SHA256SUMS.txt"), StandardCharsets.UTF_8);
    var listed = new TreeSet<String>();
    for (var line : sums) {
      if (line.isBlank()) {
        continue;
      }
      var digest = line.substring(0, 64);
      var path = line.substring(64).strip().replaceFirst("^\\./", "");
      listed.add(path);
      assertThat(sha256(root.resolve(path))).as(path).isEqualTo(digest);
    }
    var present = new TreeSet<String>();
    for (var name : BUNDLES) {
      try (Stream<Path> walk = Files.walk(root.resolve(name))) {
        walk.filter(Files::isRegularFile)
            .forEach(p -> present.add(root.relativize(p).toString().replace('\\', '/')));
      }
    }
    assertThat(present).isEqualTo(listed);
    assertThat(root.resolve("LICENSE.md")).content().contains("Apache License");
    assertThat(root.resolve("NOTICE.md")).content().contains("0aa870cd");
  }

  // ---- 53/53 admitted ----

  @Test
  void everyConceptOfTheSpecOwnersBundlesIsAdmitted() {
    var admitted = 0;
    var concepts = 0;
    for (var name : BUNDLES) {
      var store = store();
      try {
        var report =
            OkfImport.importBundle(
                store, scopeOf(name), bundle(name), EMBEDDER, AdmissionSettings.defaults(), NOW);
        concepts += OkfBundle.load(bundle(name)).concepts().size();
        admitted += report.of(Outcome.ADMITTED).size();
        assertThat(report.items()).as(name).allMatch(i -> i.outcome() == Outcome.ADMITTED);
      } finally {
        store.close();
      }
    }
    assertThat(concepts).isEqualTo(53);
    assertThat(admitted).isEqualTo(53);
  }

  // ---- 7/7 stale_after datetimes carried as lifecycle ----

  @Test
  void everyStaleAfterDatetimeIsCarriedAsLifecycleWithItsTextPreserved() {
    var report = importInto(first, bundle("acme_retail"));
    var declaring =
        OkfBundle.load(bundle("acme_retail")).concepts().values().stream()
            .filter(c -> !c.staleAfter().isEmpty())
            .toList();

    assertThat(declaring).hasSize(7);
    for (var concept : declaring) {
      var record = record(first, report, concept.id());
      // The author's text is stored as written: the instant is read from it, never rewritten.
      assertThat(record.metadata())
          .as(concept.id())
          .containsEntry(StaleAfter.KEY, "2026-12-31T00:00:00Z")
          .doesNotContainKey("okf.stale_after");
      assertThat(StaleAfter.staleAt(record.metadata())).as(concept.id()).contains(DUE);
      assertThat(report.homeless().getOrDefault(concept.id(), List.of()))
          .as(concept.id())
          .noneMatch(k -> k.startsWith("stale_after"));
    }
  }

  @Test
  void maintenanceRetiresEveryDatedConceptAtItsInstantAndNotBefore() {
    importInto(first, bundle("acme_retail"));
    var maintenance = new LifecycleMaintenance(TypeRegistry.withBuiltIns(), "maintenance");

    assertThat(maintenance.maintain(first, SCOPE, DUE.minusSeconds(1)).stale()).isZero();
    assertThat(maintenance.maintain(first, SCOPE, DUE).stale()).isEqualTo(7);
  }

  // ---- 2/2 top-level Attested Computations carried ----

  @Test
  void bothTopLevelAttestedComputationsAreCarriedAsAComputationContract() {
    var report = importInto(first, bundle("acme_retail"));
    var receipt = List.of("job_id", "executed_sql", "result");

    var margin = record(first, report, "computations/gross-margin-period");
    assertThat(ComputationContract.of(margin.metadata()))
        .contains(
            new ComputationContract(
                "bigquery",
                "",
                List.of(
                    new Attestation.Parameter("period_start", "date", true),
                    new Attestation.Parameter("period_end", "date", true)),
                "skills/run-on-bq.md",
                receipt,
                "attesters/sql_equality.py"));
    var revenue = record(first, report, "computations/revenue-ytd");
    assertThat(ComputationContract.of(revenue.metadata()))
        .contains(
            new ComputationContract(
                "bigquery",
                "",
                List.of(new Attestation.Parameter("year", "integer", true)),
                "skills/run-on-bq.md",
                receipt,
                "attesters/sql_equality.py"));

    for (var record : List.of(margin, revenue)) {
      // The spec's contract is how to run and check a computation, not a value one produced: the
      // concept's text is asserted by its author, and nothing is put under attestation.*.
      assertThat(ProvenanceKind.of(record.metadata())).isEqualTo(ProvenanceKind.ASSERTED);
      assertThat(Attestation.of(record.metadata())).isEmpty();
      assertThat(record.metadata())
          .doesNotContainKeys("okf.runtime", "okf.parameters", "okf.executor", "okf.attester");
    }
    for (var id : List.of("computations/gross-margin-period", "computations/revenue-ytd")) {
      assertThat(report.homeless().get(id))
          .as(id)
          .doesNotContain("runtime", "parameters", "executor", "attester", "computation");
    }
  }

  @Test
  void topLevelContractKeysOnAnotherTypeAreKeptVerbatimAsUnknownKeys() throws IOException {
    var bundle = dir.resolve("b");
    Files.createDirectories(bundle);
    Files.writeString(bundle.resolve("index.md"), "- [m](m.md) - m\n");
    Files.writeString(
        bundle.resolve("m.md"),
        "---\ntype: Metric\nruntime: bigquery\n---\nA metric that names a runtime.\n");

    var report = importInto(first, bundle);

    var record = record(first, report, "m");
    assertThat(ComputationContract.of(record.metadata())).isEmpty();
    assertThat(record.metadata()).containsEntry("okf.runtime", "bigquery");
    assertThat(report.homeless().get("m")).contains("runtime");
  }

  @Test
  void anUnreadableContractStaysVerbatimAndSaysWhy() throws IOException {
    var bundle = dir.resolve("b");
    Files.createDirectories(bundle);
    Files.writeString(bundle.resolve("index.md"), "- [c](c.md) - c\n");
    Files.writeString(
        bundle.resolve("c.md"),
        """
        ---
        type: Attested Computation
        runtime: bigquery
        attester:
          resource: attesters/check.py
          signature: abc
        ---
        A computation whose attester carries a key the spec does not define.
        """);

    var report = importInto(first, bundle);

    var record = record(first, report, "c");
    assertThat(ComputationContract.of(record.metadata())).isEmpty();
    assertThat(record.metadata()).containsEntry("okf.runtime", "bigquery");
    assertThat(record.metadata().get("okf.attester")).contains("signature: abc");
    assertThat(report.homeless().get("c"))
        .contains("runtime", "attester")
        .anyMatch(
            k -> k.startsWith("attested computation (not carried") && k.contains("signature"));
  }

  // ---- no validator timestamp warnings on spec-conformant values ----

  @ParameterizedTest
  @ValueSource(strings = {"acme_retail", "crypto_bitcoin", "ga4", "stackoverflow"})
  void theValidatorRaisesNoTimestampWarningOnSpecConformantValues(String name) {
    var result = OkfValidator.validate(bundle(name), VALIDATED_ON);

    var everything = new ArrayList<String>();
    everything.addAll(result.errors());
    everything.addAll(result.warnings());
    everything.addAll(result.gateFindings());
    assertThat(everything)
        .noneMatch(w -> w.contains("YYYY-MM-DD"))
        .noneMatch(w -> w.contains("timestamp"))
        .noneMatch(w -> w.contains("ISO 8601"))
        .noneMatch(w -> w.contains("stale_after"))
        .noneMatch(w -> w.contains("last_modified"));
  }

  /**
   * #367 review 6: every published value is midnight UTC, which cannot tell an instant from a date
   * or an offset from its absence. These are neither: each timestamp has its own time of day and a
   * non-UTC offset, and each must land on the instant it names.
   */
  @Test
  void nonMidnightNonUtcTimestampsLandOnTheirInstants(@TempDir Path bundle) throws IOException {
    Files.writeString(bundle.resolve("index.md"), "- [c](c.md) - c\n");
    Files.writeString(
        bundle.resolve("c.md"),
        """
        ---
        type: Fact
        generated: { by: human:ana, at: 2026-06-30T14:15:30+02:00 }
        verified:
          - { by: human:ben, at: 2026-06-30T09:45:00-04:00 }
        stale_after: 2026-12-31T18:30:00+05:30
        ---
        A fact with its own clock.
        """);
    var staleAt = Instant.parse("2026-12-31T13:00:00Z");

    var report = importInto(first, bundle);

    var record = record(first, report, "c");
    assertThat(record.validity().validFrom()).isEqualTo(Instant.parse("2026-06-30T12:15:30Z"));
    assertThat(Verification.allOf(record.metadata()))
        .extracting(Verification::at)
        .containsExactly(Instant.parse("2026-06-30T13:45:00Z"));
    assertThat(record.metadata()).containsEntry(StaleAfter.KEY, "2026-12-31T18:30:00+05:30");
    assertThat(StaleAfter.staleAt(record.metadata())).contains(staleAt);
    assertThat(report.timestampWarnings()).isEmpty();

    var maintenance = new LifecycleMaintenance(TypeRegistry.withBuiltIns(), "maintenance");
    assertThat(maintenance.maintain(first, SCOPE, staleAt.minusSeconds(1)).stale()).isZero();
    assertThat(maintenance.maintain(first, SCOPE, staleAt).stale()).isEqualTo(1);

    assertThat(OkfValidator.validate(bundle, staleAt.minusSeconds(1)).warnings())
        .noneMatch(w -> w.contains("concept is stale"));
    assertThat(OkfValidator.validate(bundle, staleAt).warnings())
        .anyMatch(w -> w.contains("concept is stale (stale_after 2026-12-31T18:30:00+05:30"));
  }

  /**
   * #367 review 3: an unknown key is kept verbatim, so it must come back as it was. A block scalar
   * keeps its indicator ({@code |}, {@code >-}) and the blank lines inside it, and a value with an
   * inline part and block lines keeps both; dropping either changes what a YAML reader reads.
   */
  @Test
  void verbatimBlockShapesSurviveImportAndExportUnchanged(@TempDir Path bundle) throws IOException {
    Files.writeString(bundle.resolve("index.md"), "- [c](c.md) - c\n");
    Files.writeString(
        bundle.resolve("c.md"),
        """
        ---
        type: Fact
        summary: |
          First paragraph.

          Second paragraph, after a blank line.
        folded: >-
          one
          two
        anchored: &base
          k: v
        ---
        A fact with prose in its front matter.
        """);
    var original = OkfBundle.load(bundle).concepts().get("c").extra();

    var report = importInto(first, bundle);
    var record = record(first, report, "c");
    assertThat(record.metadata().get("okf.summary"))
        .startsWith("|")
        .contains("First paragraph.\n\n  Second paragraph");
    assertThat(record.metadata().get("okf.folded")).startsWith(">-");
    assertThat(record.metadata().get("okf.anchored")).startsWith("&base");

    var out = dir.resolve("export");
    OkfExport.exportScope(first, SCOPE, out);
    var exported = OkfBundle.load(out).concepts().get("c").extra();
    for (var key : List.of("summary", "folded", "anchored")) {
      assertThat(exported.get(key)).as(key).isEqualTo(original.get(key));
    }
    importInto(second, out);
    assertThat(records(second)).isEqualTo(records(first));
  }

  /**
   * #367 review 3: a known scalar key written as a YAML block scalar is read as the text it holds,
   * not as its indicator: the port read {@code description: |} as the one-character string "|" and
   * dropped the prose under it.
   */
  @Test
  void aKnownScalarKeyWrittenAsABlockScalarIsReadAsItsText(@TempDir Path bundle)
      throws IOException {
    Files.writeString(bundle.resolve("index.md"), "- [c](c.md) - c\n");
    Files.writeString(
        bundle.resolve("c.md"),
        """
        ---
        type: Fact
        title: >-
          A title folded
          over two lines
        description: |
          Line one.

          Line three, after a blank line.
        ---
        A fact.
        """);

    var concept = OkfBundle.load(bundle).concepts().get("c");
    assertThat(concept.title()).isEqualTo("A title folded over two lines");
    assertThat(concept.description()).isEqualTo("Line one.\n\nLine three, after a blank line.");

    var report = importInto(first, bundle);
    var out = dir.resolve("export");
    OkfExport.exportScope(first, SCOPE, out);
    var exported = OkfBundle.load(out).concepts().get("c");
    assertThat(exported.title()).isEqualTo(concept.title());
    assertThat(exported.description()).isEqualTo(concept.description());
    assertThat(record(first, report, "c").metadata())
        .containsEntry("okf.description", "Line one.\n\nLine three, after a blank line.");
  }

  // ---- re-import: never two current readings (#367 review 2) ----

  private static final String REIMPORTED =
      """
      ---
      type: Fact
      title: TITLE
      generated: { by: human:ana, at: GENERATED }
      stale_after: STALE
      ---
      The billing service does not deploy on Fridays.
      """;

  private static Path concept(Path bundle, String title, String generated, String stale)
      throws IOException {
    Files.createDirectories(bundle);
    Files.writeString(bundle.resolve("index.md"), "- [c](c.md) - c\n");
    Files.writeString(
        bundle.resolve("c.md"),
        REIMPORTED.replace("TITLE", title).replace("GENERATED", generated).replace("STALE", stale));
    return bundle;
  }

  private List<MemoryRecord> currentReadings(MemoryStore store) {
    return store.records(SCOPE).stream()
        .filter(r -> "okf:c".equals(r.metadata().get("subject")))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

  @Test
  void aReimportThatChangesOnlyFrontMatterSupersedesAndLeavesOneCurrentReading()
      throws IOException {
    var bundle = dir.resolve("b");
    importInto(first, concept(bundle, "Deploy freeze", "2026-06-30T14:00:00Z", "2026-12-31"));

    var again =
        importInto(first, concept(bundle, "Friday freeze", "2026-06-30T14:00:00Z", "2026-12-31"));

    assertThat(again.items())
        .singleElement()
        .satisfies(i -> assertThat(i.outcome()).isEqualTo(Outcome.SUPERSEDED));
    assertThat(currentReadings(first))
        .singleElement()
        .satisfies(r -> assertThat(r.metadata()).containsEntry("okf.title", "Friday freeze"));
  }

  @Test
  void aReimportThatOnlyRespellsATimestampIsADuplicate() throws IOException {
    var bundle = dir.resolve("b");
    importInto(
        first, concept(bundle, "Deploy freeze", "2026-06-30T14:00:00Z", "2026-12-31T18:30:00Z"));
    var before = store(first);

    for (var respelled :
        List.of(
            new String[] {"2026-06-30T14:00:00+00:00", "2026-12-31T18:30:00+00:00"},
            new String[] {"2026-06-30T16:00:00+02:00", "2027-01-01T00:00:00+05:30"},
            new String[] {"20260630T140000Z", "20261231T183000Z"})) {
      var again = importInto(first, concept(bundle, "Deploy freeze", respelled[0], respelled[1]));

      assertThat(again.items())
          .as(String.join(" ", respelled))
          .singleElement()
          .satisfies(i -> assertThat(i.outcome()).isEqualTo(Outcome.DUPLICATE));
      assertThat(currentReadings(first)).hasSize(1);
      assertThat(store(first)).isEqualTo(before);
    }
  }

  private static Map<String, Map<String, String>> store(MemoryStore store) {
    return records(store);
  }

  // ---- rule (c): a carried verification belongs to the content it verified (#367 review 1) ----

  private static final String IDENTITY_CONCEPT =
      """
      ---
      type: identity
      generated: { by: agent:profiler, at: GENERATED }
      verified:
      VERIFIED
      ---
      BODY
      """;

  private static Path identity(Path bundle, String body, String generated, String... verified)
      throws IOException {
    Files.createDirectories(bundle);
    Files.writeString(bundle.resolve("index.md"), "- [me](me.md) - me\n");
    var entries = new StringBuilder();
    for (var v : verified) {
      entries.append("  - { by: human:ana, at: ").append(v).append(" }\n");
    }
    Files.writeString(
        bundle.resolve("me.md"),
        IDENTITY_CONCEPT
            .replace("GENERATED", generated)
            .replace("VERIFIED\n", entries.toString())
            .replace("BODY", body));
    return bundle;
  }

  private com.integrallis.memory.core.types.IdentityProfile.Standing standing() {
    var all = com.integrallis.memory.core.types.IdentityProfile.of(store1Records(), NOW).all();
    assertThat(all).hasSize(1);
    return all.getFirst().standing();
  }

  private List<MemoryRecord> store1Records() {
    return first.records(SCOPE);
  }

  @Test
  void aFirstImportKeepsAVerificationOlderThanGeneratedAtTiedToTheContentItVerified()
      throws IOException {
    var report =
        importInto(
            first,
            identity(
                dir.resolve("b"),
                "Ana works in Lisbon.",
                "2026-06-28T14:00:00+01:00",
                "2026-06-25T09:30:00-03:00"));

    var record = record(first, report, "me");
    assertThat(standing())
        .isEqualTo(com.integrallis.memory.core.types.IdentityProfile.Standing.VALIDATED);
    assertThat(Verification.allOf(record.metadata()))
        .singleElement()
        .satisfies(
            v -> {
              assertThat(v.at()).isEqualTo(Instant.parse("2026-06-25T12:30:00Z"));
              assertThat(v.note())
                  .hasValueSatisfying(n -> assertThat(n).contains(OkfImport.fingerprint(record)));
            });
  }

  @Test
  void anUnchangedReimportKeepsTheReadingValidated() throws IOException {
    var bundle = dir.resolve("b");
    importInto(
        first,
        identity(bundle, "Ana works in Lisbon.", "2026-06-28T14:00:00Z", "2026-06-25T09:00:00Z"));

    var again =
        importInto(
            first,
            identity(
                bundle,
                "Ana works in Lisbon.",
                "2026-06-28T15:00:00+01:00",
                "2026-06-25T09:00:00Z"));

    assertThat(again.items())
        .singleElement()
        .satisfies(i -> assertThat(i.outcome()).isEqualTo(Outcome.DUPLICATE));
    assertThat(standing())
        .isEqualTo(com.integrallis.memory.core.types.IdentityProfile.Standing.VALIDATED);
  }

  @Test
  void aReimportWithChangedContentDropsTheVerificationOfTheEarlierContent() throws IOException {
    var bundle = dir.resolve("b");
    importInto(
        first,
        identity(bundle, "Ana works in Lisbon.", "2026-06-28T14:00:00Z", "2026-06-25T09:00:00Z"));

    // Regenerated with new content; the file still lists the check of the old content.
    var again =
        importInto(
            first,
            identity(
                bundle, "Ana works in Porto.", "2026-07-10T10:00:00Z", "2026-06-25T09:00:00Z"));

    assertThat(again.items())
        .singleElement()
        .satisfies(i -> assertThat(i.outcome()).isEqualTo(Outcome.SUPERSEDED));
    var current = record(first, again, "me");
    assertThat(current.content()).isEqualTo("Ana works in Porto.");
    assertThat(Verification.allOf(current.metadata())).isEmpty();
    assertThat(standing())
        .isNotEqualTo(com.integrallis.memory.core.types.IdentityProfile.Standing.VALIDATED);
    assertThat(again.homeless().get("me"))
        .anyMatch(
            k ->
                k.startsWith("verified[0] (not carried:")
                    && (k.contains("other content") || k.contains("older than generated.at")));
  }

  @Test
  void aReimportWithChangedContentKeepsAVerificationOfTheNewContent() throws IOException {
    var bundle = dir.resolve("b");
    importInto(
        first,
        identity(bundle, "Ana works in Lisbon.", "2026-06-28T14:00:00Z", "2026-06-25T09:00:00Z"));

    var again =
        importInto(
            first,
            identity(
                bundle,
                "Ana works in Porto.",
                "2026-07-10T10:00:00Z",
                "2026-06-25T09:00:00Z",
                "2026-07-11T08:00:00+02:00"));

    var current = record(first, again, "me");
    assertThat(Verification.allOf(current.metadata()))
        .singleElement()
        .satisfies(v -> assertThat(v.at()).isEqualTo(Instant.parse("2026-07-11T06:00:00Z")));
    assertThat(standing())
        .isEqualTo(com.integrallis.memory.core.types.IdentityProfile.Standing.VALIDATED);
  }

  @Test
  void aNonUtcBundleRoundTripsIntoTheSameRecords(@TempDir Path bundle) throws IOException {
    Files.writeString(bundle.resolve("index.md"), "- [c](c.md) - c\n");
    Files.writeString(
        bundle.resolve("c.md"),
        """
        ---
        type: Fact
        generated: { by: human:ana, at: 20260630T141530-0700 }
        verified: { by: human:ben, at: 2026-06-30T23:59:59.5+09:00 }
        stale_after: 20261231T1830+0530
        ---
        A fact written on another clock.
        """);
    importInto(first, bundle);
    var out = dir.resolve("export");

    OkfExport.exportScope(first, SCOPE, out);
    importInto(second, out);

    assertThat(records(second)).isEqualTo(records(first));
    var exported = OkfBundle.load(out).concepts().get("c");
    assertThat(exported.staleAfter()).isEqualTo("20261231T1830+0530");
    assertThat(instant(exported.generated().get("at"))).isEqualTo("2026-06-30T21:15:30Z");
    assertThat(instant(exported.verified().getFirst().get("at")))
        .isEqualTo("2026-06-30T14:59:59.500Z");
  }

  @Test
  void theValidatorJudgesADatetimeStaleAfterAtItsInstant() {
    var acme = bundle("acme_retail");

    assertThat(OkfValidator.validate(acme, DUE.minusSeconds(1)).warnings())
        .noneMatch(w -> w.contains("concept is stale"));
    assertThat(OkfValidator.validate(acme, DUE).warnings())
        .filteredOn(w -> w.contains("concept is stale (stale_after 2026-12-31T00:00:00Z"))
        .hasSize(7);
  }

  /**
   * #367 review 5: {@code generated.at} and {@code verified[].at} are timestamps too, and "every
   * timestamp-valued key in OKF is an ISO 8601 datetime with an explicit UTC offset"
   * (SPEC.md:284-285; :378 and :389 name both keys as ISO 8601 datetimes). One without an offset is
   * not read as UTC: it is refused, counted and reported, by the import and by the validator alike.
   */
  @Test
  void anOffsetLessGeneratedOrVerifiedAtIsRefusedCountedAndReported(@TempDir Path bundle)
      throws IOException {
    Files.writeString(bundle.resolve("index.md"), "- [c](c.md) - c\n");
    Files.writeString(
        bundle.resolve("c.md"),
        """
        ---
        type: Fact
        generated: { by: human:ana, at: 2026-06-30T14:00:00 }
        verified:
          - { by: human:ben, at: 2026-07-01 09:00:00 }
          - { by: human:cy, at: 2026-07-02T09:00:00+02:00 }
        ---
        A fact.
        """);

    var report = importInto(first, bundle);

    var record = record(first, report, "c");
    // Not read as UTC: validFrom falls back to the import, and the text is kept and reported.
    assertThat(record.validity().validFrom()).isEqualTo(NOW);
    assertThat(record.metadata()).containsEntry("okf.generated.at", "2026-06-30T14:00:00");
    assertThat(Verification.allOf(record.metadata()))
        .singleElement()
        .satisfies(
            v -> {
              assertThat(v.by()).isEqualTo("human:cy");
              assertThat(v.at()).isEqualTo(Instant.parse("2026-07-02T07:00:00Z"));
            });
    assertThat(report.homeless().get("c"))
        .anyMatch(k -> k.startsWith("generated.at (not read:") && k.contains("no UTC offset"))
        .anyMatch(k -> k.startsWith("verified[0] (not carried:") && k.contains("offset"));
    assertThat(report.timestampWarnings()).hasSize(2);

    var warnings = OkfValidator.validate(bundle, VALIDATED_ON).warnings();
    assertThat(warnings)
        .filteredOn(w -> w.contains("no UTC offset") || w.contains("not an ISO 8601"))
        .hasSize(2);
  }

  @Test
  void theValidatorStillWarnsOnATimestampThatIsNeither(@TempDir Path bundle) throws IOException {
    Files.writeString(bundle.resolve("index.md"), "- [c](c.md) - c\n");
    Files.writeString(
        bundle.resolve("c.md"),
        """
        ---
        type: Fact
        stale_after: 2026-12-31T00:00:00
        sources:
          - resource: https://example.com
            last_modified: last week
        ---
        A fact.
        """);

    var warnings = OkfValidator.validate(bundle, VALIDATED_ON).warnings();

    // No offset: the spec requires one, and guessing UTC would move the instant.
    assertThat(warnings).anyMatch(w -> w.contains("stale_after '2026-12-31T00:00:00'"));
    assertThat(warnings).anyMatch(w -> w.contains("last_modified 'last week'"));
  }

  // ---- the round trip ----

  @ParameterizedTest
  @ValueSource(strings = {"acme_retail", "crypto_bitcoin", "ga4", "stackoverflow"})
  void theRoundTripChangesNothingButMemoryKeysAndTimestampSpelling(String name) throws IOException {
    importInto(first, bundle(name));
    var out = dir.resolve("export");

    OkfExport.exportScope(first, SCOPE, out);
    importInto(second, out);

    assertThat(records(second)).isEqualTo(records(first));
    var before = OkfBundle.load(bundle(name)).concepts();
    var after = OkfBundle.load(out).concepts();
    var differences = new ArrayList<String>();
    for (var concept : before.values()) {
      var exported = after.get(concept.id());
      if (exported == null) {
        differences.add(concept.id() + ": absent after export");
        continue;
      }
      var a = fields(concept);
      var b = fields(exported);
      var keys = new TreeSet<>(a.keySet());
      keys.addAll(b.keySet());
      for (var key : keys) {
        if (!Objects.equals(a.get(key), b.get(key))) {
          differences.add(concept.id() + " " + key + ": " + a.get(key) + " -> " + b.get(key));
        }
      }
    }
    assertThat(differences).isEmpty();
  }

  @Test
  void theExportOfTheSpecOwnersBundleIsConformantToTheValidator() throws IOException {
    importInto(first, bundle("acme_retail"));
    var out = dir.resolve("export");

    OkfExport.exportScope(first, SCOPE, out);
    var result = OkfValidator.validate(out, VALIDATED_ON);

    assertThat(result.errors()).isEmpty();
    assertThat(result.gateFindings()).isEmpty();
    assertThat(result.brokenLinks()).isEmpty();
    assertThat(result.orphans()).isEmpty();
    assertThat(result.warnings()).isEmpty();
  }

  /**
   * What a concept says, as an OKF reader reads it, minus this library's {@code memory.*} keys.
   * Timestamps compare as instants: {@code +00:00} and {@code Z} name the same one.
   */
  private static Map<String, String> fields(OkfBundle.Concept c) {
    var m = new TreeMap<String, String>();
    m.put("type", c.type());
    m.put("title", c.title());
    m.put("description", c.description());
    m.put("resource", c.resource());
    m.put("tags", String.valueOf(c.tags()));
    m.put("status", c.status());
    m.put("stale_after", c.staleAfter());
    m.put("governance", c.governance());
    m.put("code_refs", String.valueOf(c.codeRefs()));
    if (c.generated() != null) {
      m.put("generated.by", c.generated().getOrDefault("by", ""));
      m.put("generated.at", instant(c.generated().getOrDefault("at", "")));
    }
    var verified = new ArrayList<String>();
    for (var v : c.verified()) {
      verified.add(v.getOrDefault("by", "") + "@" + instant(v.getOrDefault("at", "")));
    }
    m.put("verified", String.valueOf(verified));
    m.put("sources", String.valueOf(c.sources().stream().map(TreeMap::new).toList()));
    m.put("body", c.body().strip());
    var contract = OkfComputationContract.isContractType(c.type());
    if (contract) {
      var read = OkfComputationContract.read(c.extra());
      m.put("contract", String.valueOf(read.contract()));
    }
    c.extra()
        .forEach(
            (k, v) -> {
              if (k.startsWith("memory.")
                  || (contract && OkfComputationContract.KEYS.contains(k))) {
                return;
              }
              m.put("extra:" + k, v);
            });
    return m;
  }

  private static String instant(String timestamp) {
    var parsed = OkfBundle.parseTimestamp(timestamp);
    return parsed == null ? "unreadable:" + timestamp : parsed.toInstant().toString();
  }

  private static Map<String, Map<String, String>> records(MemoryStore store) {
    var out = new TreeMap<String, Map<String, String>>();
    for (var r : store.records(SCOPE)) {
      var said = new TreeMap<String, String>();
      said.put("type", r.typeId());
      said.put("content", r.content());
      said.put("validFrom", r.validity().validFrom().toString());
      said.put("hash", r.contentHash());
      r.metadata().forEach((k, v) -> said.put("meta." + k, v));
      out.put(r.id(), said);
    }
    return out;
  }

  // ---- verified is independent of generated.at (SPEC.md:392-393) ----

  /**
   * The spec's own worked example, {@code computations/revenue.md} (SPEC.md at {@code 62432a0},
   * lines 921-964, Apache-2.0), verified on 2026-06-25 and regenerated on 2026-06-28.
   */
  private static final String SPEC_REVENUE =
      """
      ---
      type: Attested Computation
      title: Revenue for fiscal year
      description: Recognized revenue for a fiscal year, per Finance's definition.
      tags: [finance, revenue]
      status: stable
      runtime: bigquery
      parameters:
        - { name: year, type: integer, required: true }
      executor:
        resource: references/skills/run-on-bq.md
        receipt: [job_id, executed_sql, result]
      attester:
        resource: references/attesters/sql-equality.py
      generated: { by: reference_agent/gemini-2.5-pro, at: 2026-06-28T14:00:00Z }
      verified: { by: human:ahormati, at: 2026-06-25T09:00:00Z }
      stale_after: 2026-12-31T00:00:00Z
      sources:
        - id: rev-policy
          resource: https://wiki.acme/finance/revenue-recognition
          title: Revenue recognition policy
          author: team:finance-fpa
          last_modified: 2026-04-02T00:00:00Z
        - id: exec-rev-dash
          resource: dashboards/exec-revenue
          title: Executive revenue dashboard
          author: team:finance-fpa
          usage_count: 5000
          last_modified: 2026-06-18T00:00:00Z
      usage_window: { from: 2026-06-01T00:00:00Z, to: 2026-06-30T00:00:00Z }
      ---

      # Computation

          SELECT SUM(amount) AS revenue
          FROM finance.recognized_revenue
          WHERE fiscal_year = @year

      Recognized revenue per the recognition policy,[^rev-policy] corroborated by
      the executive revenue dashboard.[^exec-rev-dash]

      [^rev-policy]: Revenue recognition policy
      [^exec-rev-dash]: Executive revenue dashboard
      """;

  private Path specExample() throws IOException {
    var bundle = dir.resolve("spec");
    Files.createDirectories(bundle.resolve("computations"));
    Files.writeString(bundle.resolve("index.md"), "- computations/: see `computations/index.md`\n");
    Files.writeString(
        bundle.resolve("computations/index.md"),
        "- [Revenue](revenue.md) - Recognized revenue for a fiscal year, per Finance's"
            + " definition.\n");
    Files.writeString(bundle.resolve("computations/revenue.md"), SPEC_REVENUE);
    return bundle;
  }

  @Test
  void aVerificationOlderThanGeneratedAtIsCarriedAsTheSpecSays() throws IOException {
    var report = importInto(first, specExample());

    var record = record(first, report, "computations/revenue");
    assertThat(Verification.allOf(record.metadata()))
        .singleElement()
        .satisfies(
            v -> {
              assertThat(v.by()).isEqualTo("human:ahormati");
              assertThat(v.at()).isEqualTo(Instant.parse("2026-06-25T09:00:00Z"));
            });
    assertThat(record.validity().validFrom()).isEqualTo(Instant.parse("2026-06-28T14:00:00Z"));
    assertThat(report.homeless().getOrDefault("computations/revenue", List.of()))
        .noneMatch(k -> k.startsWith("verified"));
    assertThat(ComputationContract.of(record.metadata())).isPresent();
  }

  @Test
  void theValidatorDoesNotGateAVerificationOlderThanGeneratedAt() throws IOException {
    var result = OkfValidator.validate(specExample(), VALIDATED_ON);

    assertThat(result.gateFindings()).isEmpty();
    assertThat(result.errors()).isEmpty();
    assertThat(result.warnings()).noneMatch(w -> w.contains("verified"));
  }

  @Test
  void theCarriedVerificationSurvivesTheRoundTrip() throws IOException {
    importInto(first, specExample());
    var out = dir.resolve("export");

    OkfExport.exportScope(first, SCOPE, out);
    importInto(second, out);

    assertThat(records(second)).isEqualTo(records(first));
    assertThat(OkfValidator.validate(out, VALIDATED_ON).gateFindings()).isEmpty();
  }

  private static String sha256(Path file) throws IOException {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
