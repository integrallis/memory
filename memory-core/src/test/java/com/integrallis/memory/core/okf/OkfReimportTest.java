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
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.okf.OkfImport.Outcome;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #367 review rounds: what a re-import of a concept does, as the review probes found it ({@code
 * Review369R2ProbeTest} P1 to P12). Two imports here run at different instants wherever the outcome
 * could depend on it: a test that pins one {@code now} cannot see a value that defaults to it.
 */
class OkfReimportTest {

  static final MemoryScope SCOPE = MemoryScope.of("acme", "kb");
  static final Instant NOW = Instant.parse("2026-11-10T00:00:00Z");
  static final Instant LATER = NOW.plus(Duration.ofDays(1)).plusSeconds(3723);
  static final String VERIFIED = "verified: { by: human:ana, at: 2026-06-25T09:00:00Z }\n";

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
  final MemoryStore store = store();

  static MemoryStore store() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(8),
        null,
        RetrievalSettings.defaults().semanticOnly());
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  static Path write(Path bundle, String frontMatter, String body) throws IOException {
    Files.createDirectories(bundle);
    Files.writeString(bundle.resolve("index.md"), "- [me](me.md) - me\n");
    Files.writeString(bundle.resolve("me.md"), "---\n" + frontMatter + "---\n" + body + "\n");
    return bundle;
  }

  Path write(String frontMatter, String body) throws IOException {
    return write(dir.resolve("b"), frontMatter, body);
  }

  static OkfImport.Report importAt(MemoryStore store, Path bundle, Instant now) {
    return OkfImport.importBundle(
        store, SCOPE, bundle, EMBEDDER, AdmissionSettings.defaults(), now);
  }

  static List<MemoryRecord> current(MemoryStore store) {
    return store.records(SCOPE).stream()
        .filter(r -> "okf:me".equals(r.metadata().get("subject")))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

  static MemoryRecord onlyCurrent(MemoryStore store) {
    var all = current(store);
    assertThat(all).hasSize(1);
    return all.getFirst();
  }

  static OkfImport.Item item(OkfImport.Report report) {
    assertThat(report.items()).hasSize(1);
    return report.items().getFirst();
  }

  static List<String> verifiers(MemoryRecord record) {
    return Verification.allOf(record.metadata()).stream().map(v -> v.by() + "@" + v.at()).toList();
  }

  // ---- HIGH-1: a defaulted validFrom is not part of what a reading says ----

  /** P1: no {@code generated}, so validFrom defaults to the import's instant. */
  @Test
  void p1AnUnchangedConceptWithoutGeneratedIsADuplicateOnALaterDay() throws IOException {
    var bundle = write("type: identity\n" + VERIFIED, "Ana works in Lisbon.");
    importAt(store, bundle, NOW);
    var before = onlyCurrent(store);

    var again = importAt(store, bundle, LATER);

    assertThat(item(again).outcome()).isEqualTo(Outcome.DUPLICATE);
    assertThat(onlyCurrent(store)).isEqualTo(before);
    assertThat(verifiers(before)).containsExactly("human:ana@2026-06-25T09:00:00Z");
  }

  /** P11: byte-identical content, only {@code generated.at} moved. */
  @Test
  void p11MovingOnlyGeneratedAtKeepsTheVerification() throws IOException {
    importAt(
        store,
        write(
            "type: identity\ngenerated: { by: agent:x, at: 2026-06-20T00:00:00Z }\n" + VERIFIED,
            "Ana works in Lisbon."),
        NOW);

    var again =
        importAt(
            store,
            write(
                "type: identity\ngenerated: { by: agent:x, at: 2026-07-01T00:00:00Z }\n" + VERIFIED,
                "Ana works in Lisbon."),
            LATER);

    assertThat(item(again).outcome()).isEqualTo(Outcome.DUPLICATE);
    assertThat(verifiers(onlyCurrent(store))).containsExactly("human:ana@2026-06-25T09:00:00Z");
  }

  // ---- HIGH-2: a dropped verification never comes back onto other content ----

  /** P2: A is verified, B (changed) drops the check, C carries the same entry again. */
  @Test
  void p2ADroppedVerificationIsNotCarriedOntoLaterContent() throws IOException {
    var fm = "type: identity\n" + VERIFIED;
    importAt(store, write(fm, "Ana works in Lisbon."), NOW);
    importAt(store, write(fm, "Ana works in Porto."), LATER);
    assertThat(verifiers(onlyCurrent(store))).isEmpty();

    var c = importAt(store, write(fm, "Ana works in Faro."), LATER.plusSeconds(60));

    assertThat(onlyCurrent(store).content()).isEqualTo("Ana works in Faro.");
    assertThat(verifiers(onlyCurrent(store))).isEmpty();
    assertThat(c.homeless().get("me"))
        .anyMatch(k -> k.startsWith("verified[0] (not carried:") && k.contains("other content"));
  }

  /** P2b: the same with a generated.at that is present but never bumped. */
  @Test
  void p2bTheSameWithAnUnbumpedGeneratedAt() throws IOException {
    var fm = "type: identity\ngenerated: { by: agent:x, at: 2026-06-20T00:00:00Z }\n" + VERIFIED;
    importAt(store, write(fm, "Ana works in Lisbon."), NOW);
    importAt(store, write(fm, "Ana works in Porto."), NOW);

    importAt(store, write(fm, "Ana works in Faro."), LATER);

    assertThat(verifiers(onlyCurrent(store))).isEmpty();
  }

  /** The recorded fingerprint is read back: returning to the verified content is vouched for. */
  @Test
  void aVerificationIsCarriedAgainOntoTheContentItVerified() throws IOException {
    var fm = "type: identity\n" + VERIFIED;
    importAt(store, write(fm, "Ana works in Lisbon."), NOW);
    importAt(store, write(fm, "Ana works in Porto."), LATER);

    importAt(store, write(fm, "Ana works in Lisbon."), LATER.plusSeconds(60));

    assertThat(onlyCurrent(store).content()).isEqualTo("Ana works in Lisbon.");
    assertThat(verifiers(onlyCurrent(store))).containsExactly("human:ana@2026-06-25T09:00:00Z");
  }

  // ---- MEDIUM-3: the import's own supersede passes the gates admission applies ----

  static final String GENERATED =
      "type: identity\ngenerated: { by: agent:x, at: 2026-06-20T00:00:00Z }\n";

  /** P4: a write policy lets IMPORT write but only HUMAN supersede. */
  @Test
  void p4AFrontMatterOnlyChangeIsDeniedWhereImportMayNotSupersede() throws IOException {
    store.writePolicies(
        com.integrallis.memory.api.admission.WritePolicies.of(
            com.integrallis.memory.api.admission.WritePolicy.of("ALL", "HUMAN"),
            java.util.Map.of()));
    importAt(store, write(GENERATED + "title: One\n", "Same body."), NOW);
    var first = onlyCurrent(store);

    var again =
        importAt(
            store,
            write(GENERATED.replace("06-20", "06-21") + "title: Two\n", "Same body."),
            LATER);

    assertThat(item(again).outcome()).isNotEqualTo(Outcome.SUPERSEDED);
    assertThat(item(again).detail()).contains("SupersessionDenied");
    assertThat(current(store)).contains(store.get(SCOPE, first.id()).orElseThrow());
  }

  /** A reading trusted above an import is not closed by one, as admission would not close it. */
  @Test
  void aFrontMatterOnlyChangeDoesNotCloseAMoreTrustedReading() throws IOException {
    importAt(store, write(GENERATED + "title: One\n", "Same body."), NOW);
    var first = onlyCurrent(store);
    store.verify(
        SCOPE,
        first.id(),
        Verification.by(
            "human:boss", LATER, com.integrallis.memory.api.provenance.Trust.AUTHORITATIVE));

    var again =
        importAt(
            store,
            write(GENERATED.replace("06-20", "06-21") + "title: Two\n", "Same body."),
            LATER.plusSeconds(60));

    assertThat(item(again).outcome()).isNotEqualTo(Outcome.SUPERSEDED);
    assertThat(item(again).detail()).contains("ContradictsUntrusted");
    assertThat(store.get(SCOPE, first.id()).orElseThrow().validity().isOpenValidity()).isTrue();
  }

  // ---- MEDIUM-4: concurrent imports never leave two current readings ----

  /** P8: two front-matter-only re-imports racing, 300 times. */
  @Test
  void p8ConcurrentFrontMatterOnlyReimportsLeaveOneCurrentReading() throws Exception {
    var a = write(dir.resolve("a"), GENERATED + "title: A\n", "Same body.");
    var b =
        write(dir.resolve("b"), GENERATED.replace("06-20", "06-21") + "title: B\n", "Same body.");
    var c =
        write(dir.resolve("c"), GENERATED.replace("06-20", "06-22") + "title: C\n", "Same body.");
    var trials = 300;
    var notOne = 0;
    for (var t = 0; t < trials; t++) {
      try (var s = store()) {
        importAt(s, a, NOW);
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        var failures = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
        var tb =
            Thread.ofPlatform().start(() -> race(barrier, failures, () -> importAt(s, b, LATER)));
        var tc =
            Thread.ofPlatform().start(() -> race(barrier, failures, () -> importAt(s, c, LATER)));
        tb.join();
        tc.join();
        assertThat(failures).isEmpty();
        if (current(s).size() != 1) {
          notOne++;
        }
        // The later generated.at wins, whichever thread finished last.
        assertThat(current(s))
            .allSatisfy(r -> assertThat(r.metadata()).containsEntry("okf.title", "C"));
      }
    }
    assertThat(notOne).as("trials of %d with other than one current reading", trials).isZero();
  }

  private static void race(
      java.util.concurrent.CyclicBarrier barrier,
      java.util.Queue<Throwable> failures,
      Runnable work) {
    try {
      barrier.await();
      work.run();
    } catch (Throwable e) {
      failures.add(e);
    }
  }

  // ---- MEDIUM-5: re-confirmation without regeneration (SPEC.md:392-393) ----

  /** P3: the same content, now with a verification, is a re-confirmation, not a duplicate. */
  @Test
  void p3ANewVerificationOfUnchangedContentIsAddedToTheCurrentReading() throws IOException {
    importAt(store, write(GENERATED, "Ana works in Lisbon."), NOW);
    var first = onlyCurrent(store);

    var again =
        importAt(
            store,
            write(
                GENERATED + "verified: { by: human:ana, at: 2026-07-01T09:00:00+02:00 }\n",
                "Ana works in Lisbon."),
            LATER);

    assertThat(item(again).outcome()).isEqualTo(Outcome.REVERIFIED);
    assertThat(item(again).recordId()).isEqualTo(first.id());
    assertThat(item(again).detail()).contains("verified[0]");
    var current = onlyCurrent(store);
    assertThat(current.id()).isEqualTo(first.id());
    assertThat(Verification.allOf(current.metadata()))
        .singleElement()
        .satisfies(
            v -> {
              assertThat(v.at()).isEqualTo(Instant.parse("2026-07-01T07:00:00Z"));
              assertThat(v.note())
                  .contains(OkfImport.VERIFIED_CONTENT + OkfImport.fingerprint(current));
            });
    assertThat(
            com.integrallis.memory.core.types.IdentityProfile.of(store.records(SCOPE), LATER)
                .all()
                .getFirst()
                .standing())
        .isEqualTo(com.integrallis.memory.core.types.IdentityProfile.Standing.VALIDATED);

    // The same bundle again adds nothing.
    assertThat(
            item(importAt(
                    store,
                    write(
                        GENERATED + "verified: { by: human:ana, at: 2026-07-01T09:00:00+02:00 }\n",
                        "Ana works in Lisbon."),
                    LATER.plusSeconds(60)))
                .outcome())
        .isEqualTo(Outcome.DUPLICATE);
  }

  /** A re-confirmation never adds a check that vouched for other content. */
  @Test
  void aReconfirmationDoesNotAddACheckOfOtherContent() throws IOException {
    importAt(store, write(GENERATED + VERIFIED, "Ana works in Lisbon."), NOW);
    importAt(store, write(GENERATED, "Ana works in Porto."), LATER);

    var again =
        importAt(store, write(GENERATED + VERIFIED, "Ana works in Porto."), LATER.plusSeconds(60));

    assertThat(item(again).outcome()).isEqualTo(Outcome.DUPLICATE);
    assertThat(verifiers(onlyCurrent(store))).isEmpty();
  }

  // ---- LOW-6: generated.at and verified.at need an offset; a bare date is not one ----

  /** P9: SPEC.md:284-285 requires an explicit UTC offset; only stale_after keeps the date form. */
  @Test
  void p9ABareDateGeneratedOrVerifiedAtIsRefusedCountedAndReported() throws IOException {
    var bundle =
        write(
            "type: identity\ngenerated: { by: agent:x, at: 2026-06-28 }\n"
                + "verified: { by: human:ana, at: 2026-06-25 }\n"
                + "stale_after: 2026-12-31\n",
            "Ana works in Lisbon.");

    var report = importAt(store, bundle, NOW);

    var record = onlyCurrent(store);
    assertThat(record.validity().validFrom()).isEqualTo(NOW);
    assertThat(verifiers(record)).isEmpty();
    assertThat(record.metadata()).containsEntry("stale_after", "2026-12-31");
    assertThat(report.timestampWarnings())
        .hasSize(2)
        .allSatisfy(w -> assertThat(w).contains("no time of day and no UTC offset"));
    assertThat(OkfValidator.validate(bundle, NOW).warnings())
        .filteredOn(w -> w.contains("no time of day and no UTC offset"))
        .hasSize(2);
  }

  /** How many published fixture timestamps the stricter rule affects: none. */
  @Test
  void noFixtureTimestampIsRefused() {
    var refused = new java.util.ArrayList<String>();
    for (var name :
        List.of(
            "okf/examples/books",
            "okf/examples/coaching",
            "okf/examples/software",
            "okf/edge",
            "okf/knowledge-catalog/acme_retail",
            "okf/knowledge-catalog/crypto_bitcoin",
            "okf/knowledge-catalog/ga4",
            "okf/knowledge-catalog/stackoverflow")) {
      try (var s = store()) {
        refused.addAll(
            OkfImport.importBundle(
                    s,
                    SCOPE,
                    OkfImportTest.resource(name),
                    EMBEDDER,
                    AdmissionSettings.defaults(),
                    NOW)
                .timestampWarnings());
      }
    }
    assertThat(refused).isEmpty();
  }

  // ---- LOW-8: line endings are not content ----

  /** P10: the same bundle checked out with CRLF line endings is the same concept. */
  @Test
  void p10ACrlfCheckoutOfTheSameConceptIsADuplicateAndKeepsItsVerification() throws IOException {
    var lf =
        "---\ntype: identity\n"
            + VERIFIED
            + "description: |\n  line one\n\n  line two\nnotes: |\n  kept\n    indented\n"
            + "---\nAna works in Lisbon.\nSecond line.\n";
    var bundle = dir.resolve("b");
    Files.createDirectories(bundle);
    Files.writeString(bundle.resolve("index.md"), "- [me](me.md) - me\n");
    Files.writeString(bundle.resolve("me.md"), lf);
    importAt(store, bundle, NOW);

    Files.writeString(bundle.resolve("index.md"), "- [me](me.md) - me\r\n");
    Files.writeString(bundle.resolve("me.md"), lf.replace("\n", "\r\n"));
    var again = importAt(store, bundle, LATER);

    assertThat(item(again).outcome()).isEqualTo(Outcome.DUPLICATE);
    var record = onlyCurrent(store);
    assertThat(verifiers(record)).containsExactly("human:ana@2026-06-25T09:00:00Z");
    assertThat(record.metadata().get("okf.description")).isEqualTo("line one\n\nline two");
    assertThat(record.metadata().get("okf.notes")).doesNotContain("\r");
    assertThat(record.content()).isEqualTo("Ana works in Lisbon.\nSecond line.");
  }

  // ---- LOW-9: an earlier reading arriving late is history, and is reported as such ----

  /** P6b: A, then B (later generated.at), then A again: A again is bounded, B stays current. */
  @Test
  void p6bAnOutOfOrderRegressionIsReportedAsHistoryNotAsSuperseding() throws IOException {
    var ga = "type: identity\ngenerated: { by: agent:x, at: 2026-06-20T00:00:00Z }\n";
    var gb = "type: identity\ngenerated: { by: agent:x, at: 2026-07-20T00:00:00Z }\n";
    importAt(store, write(ga, "Ana works in Lisbon."), NOW);
    importAt(store, write(gb, "Ana works in Porto."), NOW.plusSeconds(60));
    var porto = onlyCurrent(store);

    var again = importAt(store, write(ga, "Ana works in Lisbon."), LATER);

    assertThat(onlyCurrent(store)).isEqualTo(porto);
    assertThat(item(again).outcome()).isEqualTo(Outcome.ADMITTED);
    assertThat(item(again).detail()).isEqualTo("admitted as history, bounded by " + porto.id());
  }

  /** The same for a front-matter-only regression, which the store bounds rather than admission. */
  @Test
  void aFrontMatterOnlyRegressionIsReportedAsHistory() throws IOException {
    importAt(store, write(GENERATED + "title: One\n", "Same body."), NOW);
    importAt(
        store, write(GENERATED.replace("06-20", "07-20") + "title: Two\n", "Same body."), LATER);
    var two = onlyCurrent(store);

    var again =
        importAt(store, write(GENERATED + "title: Three\n", "Same body."), LATER.plusSeconds(60));

    assertThat(onlyCurrent(store)).isEqualTo(two);
    assertThat(item(again).outcome()).isEqualTo(Outcome.ADMITTED);
    assertThat(item(again).detail()).isEqualTo("admitted as history, bounded by " + two.id());
  }

  // ---- LOW-10: a kept value cannot inject front-matter keys on export ----

  /** P12: an okf.* value with an unindented line after a newline (written by any writer). */
  @Test
  void p12AKeptValueWithANewlineCannotInjectTopLevelKeysOnExport() throws IOException {
    importAt(store, write("type: identity\nnotes: x\n", "Body."), NOW);
    var forged =
        onlyCurrent(store)
            .withMetadata("okf.notes", "harmless\nstatus: deprecated\nstale_after: 2000-01-01");

    var file =
        OkfExport.renderTree(List.of(forged)).entrySet().stream()
            .filter(e -> e.getKey().endsWith("me.md"))
            .findFirst()
            .orElseThrow()
            .getValue();
    var concept = OkfBundle.parseConcept("me.md", file);

    assertThat(concept.status()).isEmpty();
    assertThat(concept.staleAfter()).isEmpty();
    assertThat(OkfBundle.unquote(concept.extra().get("notes")))
        .isEqualTo("harmless\nstatus: deprecated\nstale_after: 2000-01-01");
  }

  /** A genuine block value still goes back as a block. */
  @Test
  void aKeptBlockValueStillGoesBackAsABlock() throws IOException {
    importAt(store, write("type: identity\nnotes: |\n  one\n\n  - two\n", "Body."), NOW);

    var file =
        OkfExport.renderTree(List.of(onlyCurrent(store))).entrySet().stream()
            .filter(e -> e.getKey().endsWith("me.md"))
            .findFirst()
            .orElseThrow()
            .getValue();

    assertThat(file).contains("notes: |\n  one\n\n  - two\n");
  }

  // ---- round 4, HIGH-A: rule (c) keeps its date clause on a changed-content re-import ----

  /**
   * N1: Lisbon (generated 06-20), then Porto (generated 07-10) with a never-carried check dated
   * 06-25. The check is older than Porto's text, so it did not check Porto: the owner's rule (c)
   * drops it when a re-import supersedes the concept with changed content.
   */
  @Test
  void n1ANeverCarriedCheckOlderThanChangedContentIsDropped() throws IOException {
    importAt(
        store,
        write(
            "type: identity\ngenerated: { by: agent:x, at: 2026-06-20T00:00:00Z }\n",
            "Ana works in Lisbon."),
        NOW);

    var again =
        importAt(
            store,
            write(
                "type: identity\ngenerated: { by: agent:x, at: 2026-07-10T00:00:00Z }\n" + VERIFIED,
                "Ana works in Porto."),
            LATER);

    assertThat(onlyCurrent(store).content()).isEqualTo("Ana works in Porto.");
    assertThat(verifiers(onlyCurrent(store))).isEmpty();
    assertThat(again.homeless().get("me"))
        .anyMatch(
            k ->
                k.startsWith("verified[0] (not carried:") && k.contains("older than generated.at"));
    assertThat(
            com.integrallis.memory.core.types.IdentityProfile.of(store.records(SCOPE), LATER)
                .all()
                .getFirst()
                .standing())
        .isNotEqualTo(com.integrallis.memory.core.types.IdentityProfile.Standing.VALIDATED);
  }

  /** The same check dated after Porto's generated.at checked Porto, and is carried. */
  @Test
  void aNeverCarriedCheckNewerThanChangedContentIsCarried() throws IOException {
    importAt(
        store,
        write(
            "type: identity\ngenerated: { by: agent:x, at: 2026-06-20T00:00:00Z }\n",
            "Ana works in Lisbon."),
        NOW);

    importAt(
        store,
        write(
            "type: identity\ngenerated: { by: agent:x, at: 2026-06-24T00:00:00Z }\n" + VERIFIED,
            "Ana works in Porto."),
        LATER);

    assertThat(verifiers(onlyCurrent(store))).containsExactly("human:ana@2026-06-25T09:00:00Z");
  }

  /** On a first import an older check is kept, as rule (c) says. */
  @Test
  void aFirstImportStillKeepsACheckOlderThanGeneratedAt() throws IOException {
    importAt(
        store,
        write(
            "type: identity\ngenerated: { by: agent:x, at: 2026-07-10T00:00:00Z }\n" + VERIFIED,
            "Ana works in Porto."),
        NOW);

    assertThat(verifiers(onlyCurrent(store))).containsExactly("human:ana@2026-06-25T09:00:00Z");
  }

  // ---- round 4, MEDIUM-B: supersedeReading orders its checks as admission does ----

  private void lateEarlierReading(boolean bodyChanges) throws IOException {
    importAt(
        store,
        write(
            dir.resolve("new"),
            "type: identity\ngenerated: { by: agent:x, at: 2026-07-20T00:00:00Z }\ntitle: New\n",
            "Body one."),
        NOW);
  }

  private OkfImport.Report importOlder(boolean bodyChanges) throws IOException {
    return importAt(
        store,
        write(
            dir.resolve("old"),
            "type: identity\ngenerated: { by: agent:x, at: 2026-06-20T00:00:00Z }\ntitle: Old\n",
            bodyChanges ? "Body two." : "Body one."),
        LATER);
  }

  /**
   * N2: an earlier reading arriving late needs no supersede right: it closes nothing. A body change
   * and a front-matter-only change must end the same way, one current reading.
   */
  @Test
  void n2ALateEarlierReadingIsHistoryEvenWhereImportMayNotSupersede() throws IOException {
    store.writePolicies(
        com.integrallis.memory.api.admission.WritePolicies.of(
            com.integrallis.memory.api.admission.WritePolicy.of("ALL", "HUMAN"),
            java.util.Map.of()));
    lateEarlierReading(false);
    var incumbent = onlyCurrent(store);

    var again = importOlder(false);

    assertThat(onlyCurrent(store)).isEqualTo(incumbent);
    assertThat(item(again).detail()).isEqualTo(OkfImport.HISTORY + incumbent.id());
  }

  /** N3: the same against an incumbent trusted above the import. */
  @Test
  void n3ALateEarlierReadingIsHistoryEvenAgainstAMoreTrustedIncumbent() throws IOException {
    lateEarlierReading(false);
    var incumbent = onlyCurrent(store);
    store.verify(
        SCOPE,
        incumbent.id(),
        Verification.by(
            "human:boss", NOW, com.integrallis.memory.api.provenance.Trust.AUTHORITATIVE));
    incumbent = onlyCurrent(store);

    var again = importOlder(false);

    assertThat(onlyCurrent(store)).isEqualTo(incumbent);
    assertThat(item(again).detail()).isEqualTo(OkfImport.HISTORY + incumbent.id());
  }

  // ---- round 4, LOW-C: the store's supersede writes admission's pointers ----

  /** N4: a front-matter-only supersession links both readings as a body change does. */
  @Test
  void n4AFrontMatterOnlySupersessionWritesBothPointers() throws IOException {
    for (var bodyChanges : new boolean[] {true, false}) {
      try (var s = store()) {
        importAt(
            s, write(dir.resolve("a" + bodyChanges), GENERATED + "title: A\n", "Body one."), NOW);
        var first = onlyCurrent(s);
        importAt(
            s,
            write(
                dir.resolve("b" + bodyChanges),
                GENERATED.replace("06-20", "07-20") + "title: B\n",
                bodyChanges ? "Body two." : "Body one."),
            LATER);
        var second = onlyCurrent(s);
        var closed = s.get(SCOPE, first.id()).orElseThrow();

        assertThat(closed.validity().isOpenValidity()).as("body changes %s", bodyChanges).isFalse();
        assertThat(closed.metadata())
            .as("body changes %s", bodyChanges)
            .containsEntry(MemoryStore.SUPERSEDED_BY_KEY, second.id());
        assertThat(second.metadata())
            .as("body changes %s", bodyChanges)
            .containsEntry(MemoryStore.SUPERSEDES_KEY, first.id());
        // The pointer is part of the reading as stored, so its content hash covers it.
        assertThat(second.contentHash())
            .isEqualTo(s.get(SCOPE, second.id()).orElseThrow().contentHash());
      }
    }
  }

  // ---- round 4, LOW-D: export quoting round-trips, and key names cannot inject ----

  private String exportedFile(MemoryRecord record) {
    return OkfExport.renderTree(List.of(record)).entrySet().stream()
        .filter(e -> e.getKey().endsWith("me.md"))
        .findFirst()
        .orElseThrow()
        .getValue();
  }

  /** N7 (1): a value the export had to quote comes back through the import as the same text. */
  @Test
  void n7AQuotedExportedValueRoundTripsThroughTheImport() throws IOException {
    importAt(store, write("type: identity\nnotes: x\n", "Body."), NOW);
    var original = "say \"hi\" \\ back \u00e9 \ud83d\ude00\nstatus: deprecated";
    var file = exportedFile(onlyCurrent(store).withMetadata("okf.notes", original));
    var bundle = dir.resolve("rt");
    Files.createDirectories(bundle);
    Files.writeString(bundle.resolve("me.md"), file);

    try (var second = store()) {
      importAt(second, bundle, LATER);

      assertThat(onlyCurrent(second).metadata().get("okf.notes")).isEqualTo(original);
      assertThat(onlyCurrent(second).metadata()).doesNotContainKey("status");
    }
  }

  /**
   * N7 (2): an okf.* key whose name could inject a front-matter line is not exported, and says so.
   */
  @Test
  void n7AKeyNameThatCouldInjectIsNotExportedAndIsReported() throws IOException {
    importAt(store, write("type: identity\n", "Body."), NOW);
    var forged =
        onlyCurrent(store)
            .withMetadata("okf.a\nstatus: deprecated\nb", "1")
            .withMetadata("okf.c: d", "2")
            .withMetadata("okf.memory.id", "forged");

    var file = exportedFile(forged);
    var concept = OkfBundle.parseConcept("me.md", file);

    assertThat(concept.status()).isEmpty();
    assertThat(concept.extra()).doesNotContainKeys("a", "b");
    // A name with a colon is a quoted YAML key (round 5, LOW-4): written, not injected.
    assertThat(concept.extra()).containsEntry("c: d", "2");
    assertThat(concept.extra().get("memory.id")).isNotEqualTo("forged");
    assertThat(concept.extra().get("memory.unexportedKeys"))
        .contains("okf.a\\nstatus: deprecated\\nb")
        .contains("okf.memory.id")
        .doesNotContain("okf.c: d");
  }

  // ---- round 4, LOW-E: a failure between admit and supersede is repaired by a re-run ----

  /** A document store that fails its n-th put, to stop an import between two writes. */
  static final class FailingDocuments implements com.integrallis.memory.api.store.DocumentStore {
    final InMemoryDocumentStore delegate = new InMemoryDocumentStore();
    int puts;
    int failAt = -1;

    private void count() {
      puts++;
      if (puts == failAt) {
        throw new IllegalStateException("injected put failure #" + puts);
      }
    }

    @Override
    public void put(String key, String value) {
      count();
      delegate.put(key, value);
    }

    @Override
    public void put(String key, String value, java.time.Duration ttl) {
      count();
      delegate.put(key, value, ttl);
    }

    @Override
    public boolean putIfAbsent(String key, String value) {
      count();
      return delegate.putIfAbsent(key, value);
    }

    @Override
    public java.util.Optional<String> get(String key) {
      return delegate.get(key);
    }

    @Override
    public boolean contains(String key) {
      return delegate.contains(key);
    }

    @Override
    public boolean delete(String key) {
      return delegate.delete(key);
    }

    @Override
    public List<String> keysWithPrefix(String prefix) {
      return delegate.keysWithPrefix(prefix);
    }

    @Override
    public void compact() {
      delegate.compact();
    }

    @Override
    public int size() {
      return delegate.size();
    }

    @Override
    public void clear() {
      delegate.clear();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  static MemoryStore storeOn(FailingDocuments documents) {
    return new MemoryStore(
        documents, new BruteForceVectorIndex(8), null, RetrievalSettings.defaults().semanticOnly());
  }

  /**
   * N8: the import of B stops at a failed write. Whichever of its writes fails, a re-run of the
   * same bundle ends with B the one current reading: an orphan of the failed write (B admitted, A
   * not yet superseded) is finished through the same gated supersede, not left current under a
   * DUPLICATE. Every write of the import is tried as the failing one.
   */
  @Test
  void n8AReRunRepairsTwoCurrentReadingsLeftByAFailureMidConcept() throws IOException {
    var a = write(dir.resolve("a"), GENERATED + "title: A\n", "Same body.");
    var b =
        write(dir.resolve("b"), GENERATED.replace("06-20", "06-21") + "title: B\n", "Same body.");
    var reference = new FailingDocuments();
    int during;
    try (var s = storeOn(reference)) {
      importAt(s, a, NOW);
      var before = reference.puts;
      importAt(s, b, LATER);
      during = reference.puts - before;
    }
    assertThat(during).isGreaterThan(1);
    var sawTwoCurrent = false;
    for (var k = 1; k <= during; k++) {
      var documents = new FailingDocuments();
      try (var s = storeOn(documents)) {
        importAt(s, a, NOW);
        documents.failAt = documents.puts + k;
        var failed = failedOrThrew(s, b);
        assertThat(failed).as("write %d of %d fails", k, during).isTrue();
        sawTwoCurrent |= current(s).size() == 2;
        documents.failAt = -1;

        var again = importAt(s, b, LATER.plusSeconds(60));

        assertThat(current(s))
            .as("write %d of %d failed; after a re-run", k, during)
            .singleElement()
            .satisfies(r -> assertThat(r.metadata()).containsEntry("okf.title", "B"));
        if (current(s).getFirst().metadata().containsKey(MemoryStore.SUPERSESSION_PENDING_KEY)) {
          throw new AssertionError("a pending mark survived the re-run: " + item(again));
        }
      }
    }
    assertThat(sawTwoCurrent).as("some failure left the orphan the re-run repairs").isTrue();
  }

  /** Whether importing {@code bundle} failed: it threw, or reported a FAILED item. */
  private static boolean failedOrThrew(MemoryStore s, Path bundle) {
    try {
      return importAt(s, bundle, LATER).items().stream()
          .anyMatch(i -> i.outcome().name().equals("FAILED"));
    } catch (RuntimeException e) {
      return e.getMessage() != null && e.getMessage().contains("injected put failure");
    }
  }

  // ---- round 5, HIGH-1: a gate's refusal is never reversed by a later import ----

  /**
   * Q1: A, then B refused by the write policy or by trust (both current), then A re-imported
   * unchanged. Nothing about A changed and the import has no more right than before: B, which the
   * gate left current, and A both stay current.
   */
  @Test
  void q1AnUnchangedReimportNeverRetiresAReadingAGateLeftCurrent() throws IOException {
    for (var mode : List.of("policy", "trust")) {
      try (var s = store()) {
        if (mode.equals("policy")) {
          s.writePolicies(
              com.integrallis.memory.api.admission.WritePolicies.of(
                  com.integrallis.memory.api.admission.WritePolicy.of("ALL", "HUMAN"),
                  java.util.Map.of()));
        }
        var a = write(dir.resolve("a" + mode), GENERATED + "title: A\n", "Same body.");
        var b =
            write(
                dir.resolve("b" + mode),
                GENERATED.replace("06-20", "07-20") + "title: B\n",
                "Same body.");
        importAt(s, a, NOW);
        if (mode.equals("trust")) {
          s.verify(
              SCOPE,
              onlyCurrent(s).id(),
              Verification.by(
                  "human:boss", NOW, com.integrallis.memory.api.provenance.Trust.AUTHORITATIVE));
        }
        importAt(s, b, LATER);
        assertThat(current(s)).as(mode).hasSize(2);

        var again = importAt(s, a, LATER.plusSeconds(60));

        assertThat(item(again).outcome()).as(mode).isEqualTo(Outcome.DUPLICATE);
        assertThat(current(s))
            .as(mode)
            .extracting(r -> r.metadata().get("okf.title"))
            .containsExactlyInAnyOrder("A", "B");
      }
    }
  }

  // ---- round 5, MEDIUM-2: one malformed concept never aborts its bundle ----

  /** Front matter a reader may meet, each malformed in a different way (Q3 and its relatives). */
  static final List<String> MALFORMED =
      List.of(
          "type: identity\nnotes: \"\\uZZZZ\"\n",
          "type: identity\ntitle: \"\\uZZZZ\"\n",
          "type: identity\ntitle: \"\\u12\"\n",
          "type: identity\ndescription: \"\\\"\n",
          "type: identity\nnotes: \"abc\n",
          "type: identity\ntitle: '\n",
          "type: \"\\uD800\"\n",
          "type: identity\n\"\\u0000\": x\n",
          "type: identity\n\":\": y\n",
          "type: identity\nverified: [\n",
          "type: identity\nverified: [{by: human:a, at: 2026\n",
          "type: identity\nverified: {\n",
          "type: identity\nverified:\n  - by: \"\\uXYZW\"\n    at: 2026-06-30T14:00:00Z\n",
          "type: identity\ngenerated: { by: \"\\uZZZZ\", at: 2026-06-30T14:00:00Z }\n",
          "type: identity\ngenerated: {at:\n",
          "type: identity\nsources:\n  - {\n",
          "type: identity\ntags: [a, [b, {c]\n",
          "type: identity\nstale_after: 9999-99-99T99:99:99Z\n",
          "type: identity\nstale_after: 2026-06-30T14:00:00+99:99\n",
          "type: identity\nstale_after: \"\\uZZZZ\"\n",
          "type: identity\ntitle: |\n",
          "type: identity\ntitle: >-\n",
          "type: identity\nattestation: {runtime:\n",
          "type: identity\nattestation:\n  parameters: [{name: }]\n",
          "type: Attested Computation\nruntime: \"\\uZZZZ\"\nparameters: [{name: x, required: maybe}]\n",
          "type: Attested Computation\nruntime: bq\nexecutor: {resource: \"\\u00\"}\n",
          "type: identity\nnotes: \"" + "\\u".repeat(1000) + "\"\n",
          "type: identity\nnotes: " + "x".repeat(1_000_000) + "\n",
          "type: identity\nnul: a\u0000b\n",
          "type: identity\n\t: tabbed\n");

  @Test
  void noMalformedConceptAbortsTheOthersInItsBundle() throws IOException {
    for (var k = 0; k < MALFORMED.size(); k++) {
      var bundle = dir.resolve("m" + k);
      Files.createDirectories(bundle);
      Files.writeString(bundle.resolve("bad.md"), "---\n" + MALFORMED.get(k) + "---\nBad body.\n");
      Files.writeString(bundle.resolve("good.md"), "---\ntype: identity\n---\nGood body.\n");
      try (var s = store()) {
        OkfImport.Report report;
        try {
          report = importAt(s, bundle, NOW);
        } catch (RuntimeException e) {
          throw new AssertionError("malformed input #" + k + " aborted the bundle: " + e, e);
        }
        assertThat(report.items())
            .as("malformed input #%d", k)
            .extracting(OkfImport.Item::conceptId)
            .containsExactlyInAnyOrder("bad", "good");
        assertThat(report.items())
            .as("malformed input #%d", k)
            .filteredOn(i -> i.conceptId().equals("good"))
            .singleElement()
            .satisfies(i -> assertThat(i.outcome()).isEqualTo(Outcome.ADMITTED));
      }
      // The validator reads the same file, and must not abort either.
      try {
        OkfValidator.validate(bundle, NOW);
      } catch (RuntimeException e) {
        throw new AssertionError("malformed input #" + k + " aborted the validator: " + e, e);
      }
    }
  }

  /** Q3: an invalid \\u escape is not a JSON string, so it is kept as written. */
  @Test
  void q3AnInvalidUnicodeEscapeIsKeptAsWritten() throws IOException {
    importAt(
        store, write("type: identity\nnotes: \"\\uZZZZ\"\ntitle: \"\\uZZZZ\"\n", "Body."), NOW);

    assertThat(onlyCurrent(store).metadata()).containsEntry("okf.notes", "\"\\uZZZZ\"");
  }

  // ---- round 5, MEDIUM-3: "changed content" is judged against every earlier reading ----

  /**
   * Q2: Lisbon is imported, then closed; Porto arrives with a never-carried check older than its
   * generated.at. Porto is still changed content against the concept's history, so rule (c) drops
   * the check, as it does when Lisbon is still open.
   */
  @Test
  void q2TheDateClauseAppliesWhenTheEarlierReadingIsClosed() throws IOException {
    importAt(
        store,
        write(
            "type: identity\ngenerated: { by: agent:x, at: 2026-06-20T00:00:00Z }\n",
            "Ana works in Lisbon."),
        NOW);
    store.invalidate(SCOPE, onlyCurrent(store).id(), Instant.parse("2026-07-01T00:00:00Z"));
    assertThat(current(store)).isEmpty();

    var again =
        importAt(
            store,
            write(
                "type: identity\ngenerated: { by: agent:x, at: 2026-07-10T00:00:00Z }\n" + VERIFIED,
                "Ana works in Porto."),
            LATER);

    assertThat(onlyCurrent(store).content()).isEqualTo("Ana works in Porto.");
    assertThat(verifiers(onlyCurrent(store))).isEmpty();
    assertThat(again.homeless().get("me"))
        .anyMatch(
            k ->
                k.startsWith("verified[0] (not carried:") && k.contains("older than generated.at"));
  }

  /** Returning to content the history already holds is not changed content. */
  @Test
  void returningToEarlierContentIsNotChangedContent() throws IOException {
    var lisbon = "type: identity\ngenerated: { by: agent:x, at: 2026-06-20T00:00:00Z }\n";
    importAt(store, write(lisbon, "Ana works in Lisbon."), NOW);
    store.invalidate(SCOPE, onlyCurrent(store).id(), Instant.parse("2026-07-01T00:00:00Z"));

    importAt(
        store,
        write(
            lisbon + "verified: { by: human:ana, at: 2026-06-01T09:00:00Z }\n",
            "Ana works in Lisbon."),
        LATER);

    assertThat(verifiers(onlyCurrent(store))).containsExactly("human:ana@2026-06-01T09:00:00Z");
  }

  // ---- round 5, LOW-4 and LOW-5: export then import is the identity on okf.* ----

  private MemoryStore roundTrip(MemoryRecord record) throws IOException {
    var bundle = dir.resolve("rt-" + Math.abs(record.hashCode()));
    Files.createDirectories(bundle);
    Files.writeString(bundle.resolve("me.md"), exportedFile(record));
    var second = store();
    importAt(second, bundle, LATER);
    return second;
  }

  private static java.util.Map<String, String> okfKeys(MemoryRecord record) {
    var out = new java.util.TreeMap<String, String>();
    record
        .metadata()
        .forEach(
            (k, v) -> {
              if (k.startsWith("okf.") && !k.equals("okf.path")) {
                out.put(k, v);
              }
            });
    return out;
  }

  /** Q5: unknown keys the spec allows, whatever their names, survive export (SPEC.md:205-206). */
  @Test
  void q5UnknownKeysWithAnyPlainNameAreExportedAndReadBack() throws IOException {
    importAt(
        store,
        write(
            "type: identity\n$schema: https://x/y\ndescripci\u00f3n: hola\n\"owner team\": data-eng\n"
                + "x/y: 1\n\"a:b\": c\n\"#hash\": d\n\"- dash\": e\n",
            "Body."),
        NOW);
    var record = onlyCurrent(store);
    assertThat(okfKeys(record))
        .containsKeys(
            "okf.$schema",
            "okf.descripci\u00f3n",
            "okf.owner team",
            "okf.x/y",
            "okf.a:b",
            "okf.#hash",
            "okf.- dash");

    try (var second = roundTrip(record)) {
      assertThat(okfKeys(onlyCurrent(second))).isEqualTo(okfKeys(record));
      assertThat(exportedFile(record)).doesNotContain("memory.unexportedKeys");
    }
  }

  /** Q4: a value that merely looks like a JSON string is not decoded on the way back. */
  @Test
  void q4ASingleLineValueThatLooksQuotedRoundTripsUnchanged() throws IOException {
    importAt(store, write("type: identity\nnotes: x\n", "Body."), NOW);
    for (var value :
        List.of(
            "\"C:\\new\\table\"",
            "\"plain quoted\"",
            "\"",
            "\"\"",
            "\"unterminated",
            "ends with quote\"",
            "\"\\uZZZZ\"",
            "'single'",
            "[a, b]",
            "{k: v}",
            "yes",
            "  padded  ")) {
      var record = onlyCurrent(store).withMetadata("okf.notes", value);
      try (var second = roundTrip(record)) {
        assertThat(onlyCurrent(second).metadata().get("okf.notes"))
            .as("value [%s]", value)
            .isEqualTo(value);
      }
    }
  }

  /** An author's quoted value reads as its text, and keeps reading so across export and import. */
  @Test
  void anAuthorsQuotedValueIsItsText() throws IOException {
    importAt(store, write("type: identity\nowner: \"platform team\"\n", "Body."), NOW);
    var record = onlyCurrent(store);

    assertThat(record.metadata()).containsEntry("okf.owner", "platform team");
    try (var second = roundTrip(record)) {
      assertThat(okfKeys(onlyCurrent(second))).isEqualTo(okfKeys(record));
    }
  }

  @Test
  void ordinaryWritersCannotForgeAPendingSupersession() throws IOException {
    try (var s = store()) {
      var bundle = write(dir.resolve("original"), GENERATED, "Same body.");
      importAt(s, bundle, NOW);
      var original = current(s).getFirst();
      var spoof =
          MemoryRecord.create(
              "spoof",
              SCOPE,
              "identity",
              original.content(),
              Map.of(
                  "subject",
                  "okf:me",
                  "predicate",
                  "okf:concept",
                  "authority",
                  "AGENT",
                  MemoryStore.SUPERSESSION_PENDING_KEY,
                  "okf-import"),
              LATER);
      org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
          .isThrownBy(
              () ->
                  s.admit(
                      spoof,
                      EMBEDDER.embed(spoof.content()),
                      AdmissionSettings.defaults(),
                      d -> {},
                      LATER,
                      com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                          "test: writes the engine directly")));
      org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
          .isThrownBy(() -> s.remember(spoof, EMBEDDER.embed(spoof.content())));
      org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
          .isThrownBy(
              () ->
                  s.supersede(
                      SCOPE,
                      original.id(),
                      original.contentHash(),
                      spoof,
                      EMBEDDER.embed(spoof.content()),
                      AdmissionSettings.defaults(),
                      d -> {},
                      LATER,
                      "test",
                      com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                          "test: writes the engine directly")));
      importAt(s, bundle, LATER);
      assertThat(current(s)).extracting(MemoryRecord::id).containsExactly(original.id());
    }
  }

  @Test
  void exportedScalarsKeepTheirTrailingWhitespace() throws IOException {
    try (var s = store()) {
      importAt(s, write(dir.resolve("source"), GENERATED, "Same body."), NOW);
      var record = current(s).getFirst().withMetadata("okf.extra", "trailing space ");
      var bundle = dir.resolve("roundtrip");
      Files.createDirectories(bundle);
      for (var e : OkfExport.renderTree(List.of(record)).entrySet()) {
        var file = bundle.resolve(e.getKey());
        Files.createDirectories(file.getParent());
        Files.writeString(file, e.getValue());
      }
      try (var target = store()) {
        importAt(target, bundle, NOW);
        assertThat(current(target).getFirst().metadata())
            .containsEntry("okf.extra", "trailing space ");
      }
    }
  }
}
