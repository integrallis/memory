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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.provenance.ProvenanceKind;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.okf.OkfImport.Outcome;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #19: an OKF bundle imports as admissions. The published example bundles (okf-agent-memory @
 * d0139dc) prove the import on real data; the authored edge bundle proves the mapping of the keys
 * those examples never use.
 */
class OkfImportTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "kb");
  private static final Instant NOW = Instant.parse("2026-11-03T12:00:00Z");
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[16];
          for (var word : text.toLowerCase().split("\\W+")) {
            if (!word.isEmpty()) {
              v[Math.floorMod(word.hashCode(), 16)] += 1;
            }
          }
          return v;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();
  private MemoryStore store;

  @BeforeEach
  void setUp() {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(16),
            new Bm25TextIndex(),
            RetrievalSettings.defaults());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private OkfImport.Report importOf(Path bundle) {
    return OkfImport.importBundle(
        store, SCOPE, bundle, EMBEDDER, AdmissionSettings.defaults(), NOW);
  }

  static Path resource(String name) {
    try {
      return Path.of(OkfImportTest.class.getClassLoader().getResource(name).toURI());
    } catch (java.net.URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"books", "coaching", "software"})
  void aPublishedExampleBundleImportsAndEveryConceptIsRetrievable(String name) throws IOException {
    var bundle = resource("okf/examples/" + name);

    var report = importOf(bundle);

    assertThat(report.declaredVersion()).isEqualTo("0.2");
    assertThat(report.items()).hasSize(conceptFiles(bundle));
    assertThat(report.items()).allMatch(i -> i.outcome() == Outcome.ADMITTED);
    var loaded = OkfBundle.load(bundle);
    for (var item : report.items()) {
      var record = store.get(SCOPE, item.recordId()).orElseThrow();
      assertThat(record.validity().isOpenValidity()).isTrue();
      assertThat(record.metadata()).containsEntry("authority", "IMPORT");
      var title = loaded.concepts().get(item.conceptId()).title();
      var recalled = store.recall(SCOPE, title, EMBEDDER.embed(title), 5, MemoryFilter.any(), NOW);
      assertThat(recalled)
          .as("'%s' recalls %s", title, item.conceptId())
          .extracting(r -> r.id())
          .contains(item.recordId());
    }
  }

  /**
   * A capped projection (#135) imported as a bundle admits its records and nothing else: the
   * overflow pages ({@code memory-more}) are navigation, as {@code MEMORY.md} is (review of #695).
   */
  @Test
  void aCappedProjectionImportsOnlyItsRecords(@TempDir Path dir) throws IOException {
    var from = MemoryScope.of("acme", "elsewhere");
    var records = new ArrayList<com.integrallis.memory.api.model.MemoryRecord>();
    for (var name : List.of("alpha", "beta", "gamma", "delta")) {
      records.add(
          com.integrallis.memory.api.model.MemoryRecord.create(
              name,
              from,
              com.integrallis.memory.api.model.MemoryType.SEMANTIC,
              "The " + name + " note.",
              java.util.Map.of("authority", "HUMAN"),
              NOW));
    }
    var tree =
        com.integrallis.memory.core.projection.Projection.renderTree(
            records,
            java.util.Optional.empty(),
            com.integrallis.memory.core.projection.ProjectionPolicy.capped(1));
    assertThat(tree).containsKeys("MORE-0.md", "MORE-1.md", "MORE-2.md");
    for (var file : tree.entrySet()) {
      var target = dir.resolve(file.getKey());
      Files.createDirectories(target.getParent());
      Files.writeString(target, file.getValue());
    }

    var report = importOf(dir);

    assertThat(report.items().stream().filter(i -> i.outcome() == Outcome.ADMITTED))
        .extracting(OkfImport.Item::conceptId)
        .containsExactlyInAnyOrder("alpha", "beta", "gamma", "delta");
    assertThat(store.records(SCOPE)).hasSize(4);
  }

  @Test
  void aSecondImportOfTheSameBundleIsANoOp() {
    var bundle = resource("okf/examples/software");
    importOf(bundle);
    var records = store.records(SCOPE);
    var admitted = admittedLines();

    var again = importOf(bundle);

    assertThat(again.items()).allMatch(i -> i.outcome() == Outcome.DUPLICATE);
    assertThat(store.records(SCOPE)).containsExactlyInAnyOrderElementsOf(records);
    assertThat(admittedLines()).isEqualTo(admitted);
  }

  @Test
  void everyKeyIsMappedOrListedAsHomelessAndNothingIsDroppedSilently() {
    var report = importOf(resource("okf/edge"));

    var freeze = item(report, "facts/deploy-freeze");
    assertThat(freeze.outcome()).isEqualTo(Outcome.ADMITTED);
    var record = store.get(SCOPE, freeze.recordId()).orElseThrow();
    assertThat(record.typeId()).isEqualTo("fact");
    assertThat(record.content()).startsWith("The billing service does not deploy on Fridays");
    assertThat(record.validity().validFrom()).isEqualTo(Instant.parse("2026-03-01T09:00:00Z"));
    assertThat(record.validity().recordedAt()).isEqualTo(NOW);
    // #367: both verifications are carried, including user:sam's, which is older than
    // generated.at. The normative text makes verified independent of generated.at.
    assertThat(Verification.allOf(record.metadata()))
        .extracting(Verification::by)
        .containsExactly("user:riley", "user:sam");
    assertThat(record.metadata())
        .containsEntry("subject", "okf:facts/deploy-freeze")
        .containsEntry("predicate", "okf:concept")
        .containsEntry("okf.title", "Deploy freeze")
        .containsEntry("okf.resource", "https://example.com/runbooks/billing")
        .containsEntry("okf.tags", "billing,deploys")
        // #58: the authored lifecycle is first-class, under OKF's own names, not homeless.
        .containsEntry("status", "stable")
        .containsEntry("stale_after", "2026-12-31")
        .doesNotContainKeys("okf.status", "okf.stale_after")
        .containsEntry("okf.generated.by", "user:jordan")
        .containsEntry("okf.links", "facts/minimal")
        .containsEntry("okf.owner", "platform-team")
        .containsEntry("okf.path", "facts/deploy-freeze.md");
    assertThat(record.metadata().get("okf.sources"))
        .isEqualTo(
            "[{\"id\":\"ops-review\",\"resource\":\"https://example.com/reviews/2026-02\","
                + "\"title\":\"Ops review\"}]");
    // #59: the attestation is first-class, so the concept is attested, not asserted.
    assertThat(record.metadata())
        .containsEntry(Attestation.RUNTIME_KEY, "python3.12")
        .containsEntry(Attestation.EXECUTOR_KEY, "ci")
        .doesNotContainKey("okf.attestation");
    assertThat(ProvenanceKind.of(record.metadata())).isEqualTo(ProvenanceKind.ATTESTED);
    assertThat(report.homeless().get("facts/deploy-freeze"))
        .contains("title", "sources", "owner", "links")
        .doesNotContain("status", "stale_after", "attestation")
        .noneMatch(k -> k.startsWith("verified"));

    assertThat(item(report, "facts/title-only").outcome()).isEqualTo(Outcome.ADMITTED);
    var titleOnly = store.get(SCOPE, item(report, "facts/title-only").recordId()).orElseThrow();
    assertThat(titleOnly.content()).isEqualTo("Title only");
    assertThat(ProvenanceKind.of(titleOnly.metadata())).isEqualTo(ProvenanceKind.ASSERTED);
    assertThat(item(report, "facts/no-front-matter").outcome()).isEqualTo(Outcome.SKIPPED);
    assertThat(item(report, "facts/minimal").outcome()).isEqualTo(Outcome.ADMITTED);
  }

  @Test
  void aChangedConceptSupersedesItsEarlierReadingThroughAdmission(@TempDir Path dir)
      throws IOException {
    copy(resource("okf/edge"), dir);
    var first = item(importOf(dir), "facts/minimal");
    var file = dir.resolve("facts/minimal.md");
    Files.writeString(file, Files.readString(file).replace("only a type", "a type and an edit"));

    var second = item(importOf(dir), "facts/minimal");

    assertThat(second.outcome()).isEqualTo(Outcome.SUPERSEDED);
    assertThat(second.recordId()).isNotEqualTo(first.recordId());
    assertThat(store.get(SCOPE, first.recordId()).orElseThrow().validity().isOpenValidity())
        .isFalse();
    assertThat(store.get(SCOPE, second.recordId()).orElseThrow().content()).contains("an edit");
  }

  @Test
  void anUnreadableStatusOrDateStaysHomelessAndSaysWhy(@TempDir Path dir) throws IOException {
    copy(resource("okf/edge"), dir);
    var file = dir.resolve("facts/deploy-freeze.md");
    Files.writeString(
        file,
        Files.readString(file)
            .replace("status: stable", "status: retired")
            .replace("stale_after: 2026-12-31", "stale_after: next spring"));

    var report = importOf(dir);

    var record = store.get(SCOPE, item(report, "facts/deploy-freeze").recordId()).orElseThrow();
    assertThat(record.metadata())
        .containsEntry("okf.status", "retired")
        .containsEntry("okf.stale_after", "next spring")
        .doesNotContainKeys("status", "stale_after");
    assertThat(report.homeless().get("facts/deploy-freeze"))
        .contains("status", "stale_after")
        .anyMatch(k -> k.startsWith("status (not carried as lifecycle"))
        .anyMatch(k -> k.startsWith("stale_after (not carried as lifecycle"));
  }

  @Test
  void aFullAttestationBlockIsReadIntoTheRecordAndItsComputationReRuns(@TempDir Path dir)
      throws IOException {
    copy(resource("okf/edge"), dir);
    var file = dir.resolve("facts/deploy-freeze.md");
    Files.writeString(
        file,
        Files.readString(file)
            .replace(
                "attestation:\n  runtime: python3.12\n  executor: ci\n",
                """
                attestation:
                  runtime: memory-builtin/1
                  computation: sum
                  executor: billing-batch
                  attester: "pipeline:invoices"
                  parameters:
                    - name: net
                      type: decimal
                      required: true
                    - {name: tax, type: decimal}
                  inputs:
                    net: "40.00"
                    tax: 2.50
                  output: "42.50"
                """)
            .replace(
                "The billing service does not deploy on Fridays, per",
                "The March invoice total is 42.50, per"));

    var report = importOf(dir);

    var record = store.get(SCOPE, item(report, "facts/deploy-freeze").recordId()).orElseThrow();
    assertThat(Attestation.of(record.metadata()))
        .contains(
            new Attestation(
                "memory-builtin/1",
                "sum",
                "billing-batch",
                "pipeline:invoices",
                List.of(
                    new Attestation.Parameter("net", "decimal", true),
                    new Attestation.Parameter("tax", "decimal", false)),
                new java.util.LinkedHashMap<>(
                    java.util.Map.of("net", "40.00", "tax", "2.50")), // order checked below
                "42.50"));
    assertThat(Attestation.of(record.metadata()).orElseThrow().inputs().keySet())
        .containsExactly("net", "tax");
    assertThat(
            new com.integrallis.memory.core.validation.AttestedComputationValidator()
                .validate(record, NOW)
                .outcome())
        .isEqualTo(com.integrallis.memory.api.provenance.Validation.Outcome.CONFIRMED);
  }

  @Test
  void anUnreadableAttestationStaysHomelessVerbatimAndSaysWhy(@TempDir Path dir)
      throws IOException {
    copy(resource("okf/edge"), dir);
    var file = dir.resolve("facts/deploy-freeze.md");
    Files.writeString(
        file,
        Files.readString(file).replace("  executor: ci\n", "  executor: ci\n  signature: abc\n"));

    var report = importOf(dir);

    var record = store.get(SCOPE, item(report, "facts/deploy-freeze").recordId()).orElseThrow();
    assertThat(record.metadata().get("okf.attestation")).contains("signature: abc");
    assertThat(ProvenanceKind.of(record.metadata())).isEqualTo(ProvenanceKind.ASSERTED);
    assertThat(report.homeless().get("facts/deploy-freeze"))
        .contains("attestation")
        .anyMatch(
            k ->
                k.startsWith("attestation (not carried as attestation") && k.contains("signature"));
  }

  @Test
  void anImportedConceptGoesStaleOnItsOwnDateAndAReimportWithALaterDateBringsItBack(
      @TempDir Path dir) throws IOException {
    copy(resource("okf/edge"), dir);
    var first = item(importOf(dir), "facts/deploy-freeze");
    var due = Instant.parse("2026-12-31T00:00:00Z");
    var maintenance =
        new com.integrallis.memory.core.LifecycleMaintenance(
            com.integrallis.memory.core.types.TypeRegistry.withBuiltIns(), "maintenance");

    assertThat(maintenance.maintain(store, SCOPE, due.minusSeconds(1)).stale()).isZero();
    assertThat(maintenance.maintain(store, SCOPE, due).stale()).isEqualTo(1);
    var stale = store.get(SCOPE, first.recordId()).orElseThrow();
    assertThat(stale.validity().invalidations())
        .singleElement()
        .satisfies(
            c ->
                assertThat(c.reason())
                    .isEqualTo(com.integrallis.memory.api.temporal.InvalidationReason.STALE));

    var file = dir.resolve("facts/deploy-freeze.md");
    Files.writeString(
        file, Files.readString(file).replace("stale_after: 2026-12-31", "stale_after: 2027-06-30"));
    var reaffirmedAt = due.plusSeconds(3600);
    var again =
        OkfImport.importBundle(
            store, SCOPE, dir, EMBEDDER, AdmissionSettings.defaults(), reaffirmedAt);

    var back = item(again, "facts/deploy-freeze");
    assertThat(back.outcome()).isEqualTo(Outcome.ADMITTED);
    assertThat(back.recordId()).isNotEqualTo(first.recordId());
    assertThat(
            store
                .recall(
                    SCOPE,
                    "billing deploy Fridays",
                    EMBEDDER.embed("billing deploy Fridays"),
                    10,
                    MemoryFilter.any(),
                    reaffirmedAt)
                .stream()
                .map(com.integrallis.memory.api.model.MemoryRecord::id))
        .contains(back.recordId())
        .doesNotContain(first.recordId());
  }

  @Test
  void aWritePolicyThatRefusesImportsStoresNothing() {
    store.writePolicies(WritePolicies.of(WritePolicy.of("HUMAN", "HUMAN"), java.util.Map.of()));

    var report = importOf(resource("okf/examples/books"));

    assertThat(report.items()).allMatch(i -> i.outcome() == Outcome.REFUSED);
    assertThat(store.records(SCOPE)).isEmpty();
  }

  private long admittedLines() {
    return lines.stream().filter(l -> l.outcome() == AdmissionJournal.Outcome.ADMITTED).count();
  }

  private static OkfImport.Item item(OkfImport.Report report, String id) {
    return report.items().stream().filter(i -> i.conceptId().equals(id)).findFirst().orElseThrow();
  }

  private static int conceptFiles(Path bundle) throws IOException {
    try (Stream<Path> walk = Files.walk(bundle)) {
      return (int)
          walk.filter(p -> p.toString().endsWith(".md"))
              .filter(p -> !p.getFileName().toString().equals("index.md"))
              .filter(p -> !p.getFileName().toString().equals("log.md"))
              .count();
    }
  }

  private static void copy(Path from, Path to) throws IOException {
    try (Stream<Path> walk = Files.walk(from)) {
      for (var source : walk.toList()) {
        var target = to.resolve(from.relativize(source).toString());
        if (Files.isDirectory(source)) {
          Files.createDirectories(target);
        } else {
          Files.copy(source, target);
        }
      }
    }
  }
}
