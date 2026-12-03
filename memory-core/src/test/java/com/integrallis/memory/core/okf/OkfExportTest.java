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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.provenance.ProvenanceKind;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** #20: a scope out as an OKF bundle, conformant, and back in without loss. */
class OkfExportTest {

  /** A fixed validation date: the edge fixture's {@code stale_after} must not age the suite. */
  private static final LocalDate VALIDATED_ON = LocalDate.parse("2026-11-03");

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "kb");
  private static final Instant NOW = Instant.parse("2026-11-03T12:00:00Z");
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

  private OkfImport.Report importInto(MemoryStore store, Path bundle) {
    return OkfImport.importBundle(
        store, SCOPE, bundle, EMBEDDER, AdmissionSettings.defaults(), NOW);
  }

  /** What a record says, without access signals: the round trip's unit of comparison. */
  private static Map<String, String> said(MemoryRecord r) {
    var out = new TreeMap<String, String>();
    out.put("type", r.typeId());
    out.put("content", r.content());
    out.put("validFrom", r.validity().validFrom().toString());
    out.put("hash", r.contentHash());
    r.metadata().forEach((k, v) -> out.put("meta." + k, v));
    return out;
  }

  private static Map<String, Map<String, String>> byId(MemoryStore store) {
    var out = new TreeMap<String, Map<String, String>>();
    store.records(SCOPE).forEach(r -> out.put(r.id(), said(r)));
    return out;
  }

  @ParameterizedTest
  @ValueSource(strings = {"examples/books", "examples/coaching", "examples/software", "edge"})
  void anImportedBundleExportsAndReimportsIntoTheSameRecords(String bundle) throws IOException {
    var original = importInto(first, OkfImportTest.resource("okf/" + bundle));
    var out = dir.resolve("export");

    OkfExport.exportScope(first, SCOPE, out);
    var again = importInto(second, out);

    assertThat(byId(second)).isEqualTo(byId(first));
    assertThat(again.of(OkfImport.Outcome.SKIPPED))
        .extracting(OkfImport.Item::conceptId)
        .containsExactly("MEMORY");
    // Nothing is lost that the first import did not already report as not carried: the second
    // import keeps every key the first kept, plus only this library's own memory.* keys, which
    // the generic import reads past.
    original
        .homeless()
        .forEach(
            (concept, keys) ->
                assertThat(again.homeless().get(concept))
                    .filteredOn(k -> !k.startsWith("memory."))
                    .containsExactlyInAnyOrderElementsOf(
                        keys.stream().filter(k -> !k.contains("not carried")).toList()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"examples/books", "examples/coaching", "examples/software", "edge"})
  void theExportIsAConformantOkfBundleUnderStrictAndDrift(String bundle) throws IOException {
    importInto(first, OkfImportTest.resource("okf/" + bundle));
    var out = dir.resolve("export");

    OkfExport.exportScope(first, SCOPE, out);
    var result = OkfValidator.validate(out, VALIDATED_ON);

    assertThat(result.declaredVersion()).isEqualTo("0.2");
    assertThat(result.errors()).isEmpty();
    assertThat(result.gateFindings()).isEmpty();
    assertThat(result.brokenLinks()).isEmpty();
    assertThat(result.orphans()).isEmpty();
    assertThat(result.warnings()).isEmpty();
  }

  @Test
  void staleAfterIsJudgedAgainstTheValidationDateNotTheWallClock() throws IOException {
    importInto(first, OkfImportTest.resource("okf/edge"));
    var out = dir.resolve("export");
    OkfExport.exportScope(first, SCOPE, out);

    assertThat(OkfValidator.validate(out, LocalDate.parse("2026-12-30")).warnings()).isEmpty();
    assertThat(OkfValidator.validate(out, LocalDate.parse("2026-12-31")).warnings())
        .anySatisfy(w -> assertThat(w).contains("concept is stale (stale_after 2026-12-31"));
  }

  @Test
  void aStoresOwnHistoryExportsConformantAndKeepsBitemporalValidityForThisLibrarysReader()
      throws IOException {
    var t0 = Instant.parse("2026-03-01T09:00:00Z");
    var email =
        MemoryRecord.create(
            "contact-1",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan prefers email.",
            Map.of("authority", "HUMAN", "subject", "jordan", "predicate", "prefers_channel"),
            t0);
    first.admit(
        email,
        new float[] {1, 0, 0, 0, 0, 0, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        t0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    first.verify(
        SCOPE, "contact-1", Verification.by("riley", t0.plusSeconds(60), Trust.CORROBORATED));
    first.admit(
        MemoryRecord.create(
            "freeze",
            SCOPE,
            MemoryType.EPISODIC,
            "Deploys are frozen.",
            Map.of("authority", "AGENT"),
            t0),
        new float[] {0, 1, 0, 0, 0, 0, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        t0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    first.invalidate(
        SCOPE,
        "freeze",
        InvalidationClaim.of(
            t0.plusSeconds(3600), InvalidationReason.RETRACTED, "riley", t0.plusSeconds(3600)));
    var out = dir.resolve("export");

    var tree = OkfExport.exportScope(first, SCOPE, out);

    var result = OkfValidator.validate(out);
    assertThat(result.errors()).isEmpty();
    assertThat(result.warnings()).isEmpty();
    assertThat(result.gateFindings()).isEmpty();
    assertThat(result.brokenLinks()).isEmpty();
    assertThat(result.orphans()).isEmpty();
    assertThat(tree).containsKeys("contact-1.md", "history/freeze.md", "MEMORY.md", "index.md");
    var closed = OkfBundle.load(out).concepts().get("history/freeze");
    assertThat(closed.status()).isEqualTo("deprecated");
    assertThat(closed.extra())
        .containsEntry("memory.validTo", "\"2026-03-01T10:00:00Z\"")
        .containsKey("memory.invalidations");
    var verified = OkfBundle.load(out).concepts().get("contact-1").verified();
    assertThat(verified)
        .singleElement()
        .satisfies(v -> assertThat(v).containsEntry("by", "writer:riley"));
  }

  @Test
  void theAuthoredLifecycleExportsUnderOkfKeysAndComesBackFirstClass() throws IOException {
    var t0 = Instant.parse("2026-03-01T09:00:00Z");
    first.admit(
        MemoryRecord.create(
            "runbook",
            SCOPE,
            MemoryType.PROCEDURAL,
            "Fail over the primary database by promoting the replica.",
            Map.of("authority", "HUMAN", "status", "draft", "stale_after", "2099-01-01"),
            t0),
        new float[] {1, 0, 0, 0, 0, 0, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        t0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    first.admit(
        MemoryRecord.create(
            "freeze",
            SCOPE,
            MemoryType.SEMANTIC,
            "Deploys are frozen on Fridays.",
            Map.of("authority", "HUMAN", "status", "stable", "stale_after", "2026-06-01"),
            t0),
        new float[] {0, 1, 0, 0, 0, 0, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        t0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    new com.integrallis.memory.core.LifecycleMaintenance(
            com.integrallis.memory.core.types.TypeRegistry.withBuiltIns(), "maintenance")
        .maintain(first, SCOPE, Instant.parse("2026-06-02T00:00:00Z"));
    var out = dir.resolve("export");

    OkfExport.exportScope(first, SCOPE, out);

    var concepts = OkfBundle.load(out).concepts();
    assertThat(concepts.get("runbook").status()).isEqualTo("draft");
    assertThat(concepts.get("runbook").staleAfter()).isEqualTo("2099-01-01");
    // Retired as stale: a closed reading, so deprecated to an OKF reader, with its date and the
    // STALE claim for this library's reader.
    var stale = concepts.get("history/freeze");
    assertThat(stale.status()).isEqualTo("deprecated");
    assertThat(stale.staleAfter()).isEqualTo("2026-06-01");
    assertThat(stale.extra().get("memory.invalidations")).contains("STALE");

    importInto(second, out);
    var back =
        second.records(SCOPE).stream()
            .filter(r -> r.content().startsWith("Fail over"))
            .findFirst()
            .orElseThrow();
    assertThat(back.metadata())
        .containsEntry("status", "draft")
        .containsEntry("stale_after", "2099-01-01")
        .doesNotContainKeys("okf.status", "okf.stale_after");
  }

  /**
   * #59 acceptance: the OKF round trip preserves the attestation. An attested value goes out as an
   * OKF {@code attestation} block, the bundle stays conformant, and it comes back attested, equal
   * field for field, and still re-runs to the same output; the asserted value beside it comes back
   * asserted.
   */
  @Test
  void theOkfRoundTripPreservesTheAttestation() throws IOException {
    var t0 = Instant.parse("2026-03-01T09:00:00Z");
    var inputs = new java.util.LinkedHashMap<String, String>();
    inputs.put("net", "40.00");
    inputs.put("tax", "2.50");
    var computed =
        com.integrallis.memory.core.validation.AttestedComputationValidator.attest(
            "sum", inputs, "billing-batch", "pipeline:invoices");
    var attestation =
        new Attestation(
            computed.runtime(),
            computed.computation(),
            computed.executor(),
            computed.attester(),
            java.util.List.of(
                new Attestation.Parameter("net", "decimal", true),
                new Attestation.Parameter("tax", "decimal \"quoted\"", false)),
            computed.inputs(),
            computed.output());
    var metadata = new java.util.HashMap<String, String>(Map.of("authority", "PIPELINE"));
    attestation.putInto(metadata);
    first.admit(
        MemoryRecord.create(
            "invoice-total",
            SCOPE,
            MemoryType.SEMANTIC,
            "The March invoice total is 42.50.",
            metadata,
            t0),
        new float[] {1, 0, 0, 0, 0, 0, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        t0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    first.admit(
        MemoryRecord.create(
            "invoice-guess",
            SCOPE,
            MemoryType.SEMANTIC,
            "The April invoice total will be about 45.",
            Map.of("authority", "AGENT"),
            t0),
        new float[] {0, 1, 0, 0, 0, 0, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        t0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    var out = dir.resolve("export");

    var tree = OkfExport.exportScope(first, SCOPE, out);

    assertThat(tree.get("invoice-total.md"))
        .contains("attestation:\n  runtime: \"memory-builtin/1\"\n  computation: \"sum\"\n")
        .contains("  parameters:\n    - name: \"net\"\n      type: \"decimal\"\n")
        .contains("  inputs:\n    \"net\": \"40.00\"\n    \"tax\": \"2.50\"\n")
        .contains("  output: \"42.50\"\n");
    assertThat(tree.get("invoice-guess.md")).doesNotContain("attestation");
    var result = OkfValidator.validate(out);
    assertThat(result.errors()).isEmpty();
    assertThat(result.warnings()).isEmpty();

    importInto(second, out);
    var back = byContent(second, "The March");
    var guess = byContent(second, "The April");
    assertThat(Attestation.of(back.metadata())).contains(attestation);
    assertThat(ProvenanceKind.of(back.metadata())).isEqualTo(ProvenanceKind.ATTESTED);
    assertThat(ProvenanceKind.of(guess.metadata())).isEqualTo(ProvenanceKind.ASSERTED);
    assertThat(
            new com.integrallis.memory.core.validation.AttestedComputationValidator()
                .validate(back, NOW)
                .outcome())
        .isEqualTo(com.integrallis.memory.api.provenance.Validation.Outcome.CONFIRMED);

    // And again: an imported attested concept exports to the same attestation.
    var twice = dir.resolve("twice");
    OkfExport.exportScope(second, SCOPE, twice);
    var third = store();
    try {
      importInto(third, twice);
      assertThat(Attestation.of(byContent(third, "The March").metadata())).contains(attestation);
    } finally {
      third.close();
    }
  }

  private static MemoryRecord byContent(MemoryStore store, String prefix) {
    return store.records(SCOPE).stream()
        .filter(r -> r.content().startsWith(prefix))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void anExportNeverOverwrites() throws IOException {
    Files.createDirectories(dir.resolve("export"));
    Files.writeString(dir.resolve("export/keep.md"), "mine");

    assertThatThrownBy(() -> OkfExport.exportScope(first, SCOPE, dir.resolve("export")))
        .isInstanceOf(IllegalStateException.class);
    assertThat(dir.resolve("export/keep.md")).hasContent("mine");
  }
}
