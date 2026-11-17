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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.integrallis.memory.api.admission.AdmissionJournal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The audit trail, pinned at the properties that make it worth having.
 *
 * <p>An audit trail with a gap is worse than no trail, because the gap is invisible to whoever
 * relies on it. And one that can fail a write is worse still: losing an audit line is bad, losing
 * the customer's memory because the audit disk filled is not a trade anyone would make.
 */
class AdmissionJournalTest {

  private static AdmissionJournal.Entry entry(AdmissionJournal.Outcome outcome, String detail) {
    return new AdmissionJournal.Entry(
        7L,
        Instant.parse("2026-09-07T12:00:00Z"),
        "tenantuser",
        "rec-1",
        outcome,
        Optional.of("bengaluru"),
        Optional.of("location"),
        Optional.of("rec-0"),
        detail);
  }

  @Test
  @DisplayName("an entry serialises to one greppable, diffable JSON line")
  void serialisesToOneLine() {
    var line =
        entry(AdmissionJournal.Outcome.SUPERSEDED, "later claim bounded the earlier one")
            .toJsonLine();

    assertThat(line).startsWith("{").endsWith("}");
    // Version first, then position: a reader must be able to tell which format it is looking at,
    // and a gap in the sequence must be detectable rather than invisible.
    assertThat(line).startsWith("{\"v\":1,\"seq\":7,");
    assertThat(line).doesNotContain(System.lineSeparator());
    assertThat(line)
        .contains("\"outcome\":\"SUPERSEDED\"")
        .contains("\"subject\":\"bengaluru\"")
        .contains("\"predicate\":\"location\"")
        .contains("\"otherId\":\"rec-0\"");
  }

  @Test
  @DisplayName("control characters and quotes cannot break the line format")
  void escapesHostileContent() {
    var newline = String.valueOf((char) 10);
    var tab = String.valueOf((char) 9);
    var nasty =
        new AdmissionJournal.Entry(
            0L,
            Instant.parse("2026-09-07T12:00:00Z"),
            "s",
            "r",
            AdmissionJournal.Outcome.ADMITTED,
            Optional.of("he said \"hi\"" + newline + "then left"),
            Optional.empty(),
            Optional.empty(),
            "ok" + tab + "tab");

    var line = nasty.toJsonLine();

    // One record must never become two lines, or a hostile subject could forge journal entries.
    assertThat(line.indexOf(newline)).isEqualTo(-1);
    assertThat(line.indexOf(tab)).isEqualTo(-1);
    assertThat(line).contains("\\\"hi\\\"");
  }

  @Test
  @DisplayName("the default records nothing, so every existing measurement is unaffected")
  void noneRecordsNothing() {
    assertThatCode(
            () -> AdmissionJournal.none().record(entry(AdmissionJournal.Outcome.ADMITTED, "")))
        .doesNotThrowAnyException();
  }

  @Test
  @DisplayName("a failing journal never fails the admission it was describing")
  void quietSwallowsFailure() {
    AdmissionJournal broken =
        AdmissionJournal.appendOnly(
            e -> {
              throw new IllegalStateException("audit disk full");
            });

    assertThatCode(
            () ->
                AdmissionJournal.quiet(broken)
                    .record(entry(AdmissionJournal.Outcome.ADMITTED, "stored")))
        .doesNotThrowAnyException();
  }

  @Test
  @DisplayName("every outcome the store can decide is representable, with none missing")
  void everyOutcomeIsRepresentable() {
    var sink = new ArrayList<AdmissionJournal.Entry>();
    var journal = AdmissionJournal.inMemory(sink);

    for (var outcome : AdmissionJournal.Outcome.values()) {
      assertThat(entry(outcome, "d").toJsonLine())
          .contains("\"outcome\":\"" + outcome.name() + "\"");
      journal.record(entry(outcome, "d"));
    }

    // The twentieth is a possible update (#70): stored beside an incumbent because no explicit
    // update signal was present.
    // The nineteenth is a settled task scope (#292): the line tying together the admission lines
    // of its promoted notes, or the RETIRED lines of its discarded ones.
    // The eighteenth is a derived record left current after a source was retired (#267).
    // The sixteenth and seventeenth are a scoped forget (#85): its dry run, a read that does not
    // move the segment state it is bound to, and its apply, tying together the RETIRED lines.
    // The fifteenth is an accepted dreaming proposal (#29): the line tying together the lines its
    // changes wrote on their own paths.
    // The fourteenth is a scope's construction being recorded (#55): not a decision about a
    // record, but the line that says which model and settings the following ones were made under.
    // The thirteenth is an invalidation event that matched nothing (#26).
    // The eleventh and twelfth are reads (#83): a grant used, and an agent's memories withheld.
    // The tenth is a conflict (#24): a conditional write whose expected content hash was stale.
    // The ninth is a policy refusal (#22): a write whose authority the scope does not admit.
    // Six outcomes cover AdmissionDecision's seven branches (SupersessionDenied journals as
    // SUPERSESSION_REFUSED, like an under-trusted claim). Five of them were the original five. The
    // sixth is lifecycle retirement,
    // which comes from TTL, forgetting or an explicit retraction rather than from a decision. The
    // seventh is erasure, which is not a retirement -- retirement says "no longer true" and leaves
    // history answerable, erasure destroys it. The eighth is verification, which is not an
    // admission at all: the memory was already stored, and someone checked it. An outcome added
    // without a writer, or a decision added without an outcome, would leave an invisible hole in
    // the trail -- exactly the failure an audit log must not have.
    assertThat(AdmissionJournal.Outcome.values()).hasSize(20);
    assertThat(sink).hasSize(20);
  }

  private static AdmissionJournal.Entry excised(long sequence, String scope) {
    return new AdmissionJournal.Entry(
        sequence,
        Instant.parse("2026-09-07T12:00:00Z"),
        scope,
        "request",
        AdmissionJournal.Outcome.EXCISED,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        "erased");
  }

  /**
   * #317: what a redaction removes is decided per line by the erasure epoch it was written under: a
   * segment erased (epoch 1), used again (lines at epoch 1), and erased again (epoch 2) while a
   * purge rewrites the journal. The second life is hidden at once, stays hidden after the rewrite
   * that began before the second redaction, and leaves the file in the next purge. EXCISED lines
   * stay.
   */
  @Test
  @DisplayName("a second erasure landing mid-purge is purged by the next purge, by epoch")
  void aSecondErasureMidPurgeIsPurgedByTheNext(@TempDir Path dir) throws Exception {
    var file = dir.resolve("admissions.ndjson");
    try (var journal = AdmissionJournal.toFile(file)) {
      journal.record(forScope(0, "acme", "first-life-secret"));
      journal.redactAndRecord("acme", 1, count -> excised(1, "acme").withEpoch(1));
      journal.purgeRedactions();
      journal.record(forScope(2, "acme", "second-life-secret").withEpoch(1));
      assertThat(Files.readString(file))
          .doesNotContain("first-life-secret")
          .contains("second-life-secret");

      journal.record(forScope(3, "globex", "unrelated").withEpoch(0));
      journal.redactBelow("globex", 1);
      journal.purgeHooks(
          () -> journal.redactAndRecord("acme", 2, count -> excised(4, "acme").withEpoch(2)));
      journal.purgeRedactions();
      journal.purgeHooks(() -> {});

      assertThat(journal.read().orElseThrow())
          .noneMatch(entry -> entry.subject().orElse("").contains("second-life-secret"));
      journal.purgeRedactions();
      assertThat(Files.readString(file)).doesNotContain("second-life-secret");
      assertThat(journal.read().orElseThrow())
          .filteredOn(entry -> entry.outcome() == AdmissionJournal.Outcome.EXCISED)
          .hasSize(2);
    }
  }

  /**
   * #317, the old p1 probe restated for epochs (its pre-epoch setup no longer reached the case): a
   * segment erased and purged, used again, then erased again with the second redaction before the
   * purge's snapshot and its EXCISED line appended while the rewrite runs. The precondition (the
   * second life is in the file) is asserted, so the test cannot pass vacuously; that one purge
   * removes the second life and keeps the EXCISED line that landed mid-rewrite.
   */
  @Test
  @DisplayName("a redaction before the snapshot is purged by that purge; a mid-rewrite line stays")
  void aRedactionBeforeTheSnapshotIsPurgedAndAMidRewriteLineStays(@TempDir Path dir)
      throws Exception {
    var file = dir.resolve("admissions.ndjson");
    try (var journal = AdmissionJournal.toFile(file)) {
      journal.record(forScope(0, "acme", "first-life-secret"));
      journal.redactAndRecord("acme", 1, count -> excised(1, "acme").withEpoch(1));
      journal.purgeRedactions();
      journal.record(forScope(2, "acme", "second-life-secret").withEpoch(1));
      assertThat(Files.readString(file))
          .as("precondition: the second life is on disk before the second erasure")
          .doesNotContain("first-life-secret")
          .contains("second-life-secret");

      assertThat(journal.redactBelow("acme", 2)).hasValue(1);
      journal.purgeHooks(() -> journal.record(excised(3, "acme").withEpoch(2)));
      var removed = journal.purgeRedactions();
      journal.purgeHooks(() -> {});

      assertThat(removed).hasValue(1);
      assertThat(Files.readString(file)).doesNotContain("second-life-secret");
      assertThat(journal.read().orElseThrow())
          .filteredOn(entry -> entry.outcome() == AdmissionJournal.Outcome.EXCISED)
          .hasSize(2);
      assertThat(journal.purgeRedactions()).hasValue(0);
    }
  }

  /**
   * #317: a line written after an erasure, under its epoch, survives the erasure's redaction even
   * if no EXCISED line separates it (a crash before the EXCISED line), and a line written before
   * epochs existed reads as epoch 0.
   */
  @Test
  @DisplayName("redaction keeps lines at or above the erasure's epoch and treats unstamped as 0")
  void redactionIsDecidedByEpochAlone(@TempDir Path dir) throws Exception {
    var file = dir.resolve("admissions.ndjson");
    try (var journal = AdmissionJournal.toFile(file)) {
      journal.record(forScope(0, "acme", "unstamped-old"));
      journal.record(forScope(1, "acme", "stamped-old").withEpoch(2));
      journal.record(forScope(2, "acme", "stamped-new").withEpoch(3));
      assertThat(journal.redactBelow("acme", 3)).hasValue(2);
      assertThat(journal.read().orElseThrow())
          .extracting(entry -> entry.subject().orElseThrow())
          .containsExactly("stamped-new");
      journal.purgeRedactions();
      assertThat(Files.readString(file))
          .doesNotContain("unstamped-old")
          .doesNotContain("stamped-old\"")
          .contains("stamped-new");
      assertThat(
              AdmissionJournal.Entry.parse(forScope(5, "x", "y").withEpoch(7).toJsonLine()).epoch())
          .isEqualTo(7);
    }
  }

  static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> journals() {
    return java.util.stream.Stream.of(
        org.junit.jupiter.params.provider.Arguments.of(
            "inMemory",
            (java.util.function.Function<Path, AdmissionJournal>)
                d -> AdmissionJournal.inMemory(new ArrayList<>())),
        org.junit.jupiter.params.provider.Arguments.of(
            "toFile",
            (java.util.function.Function<Path, AdmissionJournal>)
                d -> AdmissionJournal.toFile(d.resolve("journal.ndjson"))),
        org.junit.jupiter.params.provider.Arguments.of(
            "quiet(inMemory)",
            (java.util.function.Function<Path, AdmissionJournal>)
                d -> AdmissionJournal.quiet(AdmissionJournal.inMemory(new ArrayList<>()))),
        org.junit.jupiter.params.provider.Arguments.of(
            "stamping(inMemory)",
            (java.util.function.Function<Path, AdmissionJournal>)
                d ->
                    AdmissionJournal.stamping(
                        AdmissionJournal.inMemory(new ArrayList<>()), scope -> 0L)),
        org.junit.jupiter.params.provider.Arguments.of(
            "quiet(stamping(toFile))",
            (java.util.function.Function<Path, AdmissionJournal>)
                d ->
                    AdmissionJournal.quiet(
                        AdmissionJournal.stamping(
                            AdmissionJournal.toFile(d.resolve("journal.ndjson")), scope -> 0L))));
  }

  /**
   * #317: every journal that can redact removes exactly the segment's entries below the epoch,
   * EXCISED entries excepted, and nothing of another segment or of the segment's later life.
   */
  @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
  @org.junit.jupiter.params.provider.MethodSource("journals")
  void redactBelowRemovesExactlyTheEntriesBelowTheEpoch(
      String name, java.util.function.Function<Path, AdmissionJournal> open, @TempDir Path dir) {
    var journal = open.apply(dir);
    journal.record(forScope(0, "acme", "life-zero"));
    journal.record(excised(1, "acme").withEpoch(1));
    journal.record(forScope(2, "acme", "life-one").withEpoch(1));
    journal.record(forScope(3, "acme", "life-two").withEpoch(2));
    journal.record(forScope(4, "globex", "other-segment"));

    assertThat(journal.redactBelow("acme", 2)).as(name).hasValue(2);

    assertThat(journal.read().orElseThrow())
        .as(name)
        .extracting(entry -> entry.subject().orElse(entry.outcome().name()))
        .containsExactly("EXCISED", "life-two", "other-segment");
    // Removed now (in memory) or by the purge (a file journal); either way, then none is left.
    assertThat(journal.purgeRedactions()).as(name).isPresent();
    assertThat(journal.redactBelow("acme", 2)).as(name + " again").hasValue(0);
  }

  @Test
  @DisplayName("none() redacts nothing successfully; appendOnly() cannot redact")
  void noneAndAppendOnlyRedactBelow() {
    assertThat(AdmissionJournal.none().redactBelow("acme", 5)).hasValue(0);
    assertThat(AdmissionJournal.appendOnly(entry -> {}).redactBelow("acme", 5)).isEmpty();
  }

  /** #317: the redaction and its EXCISED line are one step under the journal's lock. */
  @Test
  @DisplayName("redactAndRecord writes the EXCISED line in the same step as the redaction")
  void redactAndRecordIsOneStep(@TempDir Path dir) throws Exception {
    var file = dir.resolve("admissions.ndjson");
    try (var journal = AdmissionJournal.toFile(file)) {
      journal.record(forScope(0, "acme", "jordan-quill"));
      var redacted = journal.redactAndRecord("acme", 1, count -> excised(1, "acme").withEpoch(1));
      assertThat(redacted).hasValue(1);
      assertThat(journal.read().orElseThrow())
          .extracting(AdmissionJournal.Entry::outcome)
          .containsExactly(AdmissionJournal.Outcome.EXCISED);
      journal.purgeRedactions();
      assertThat(Files.readString(file)).doesNotContain("jordan-quill");
    }
  }

  private static AdmissionJournal.Entry forScope(long sequence, String scope, String subject) {
    return new AdmissionJournal.Entry(
        sequence,
        Instant.parse("2026-09-07T12:00:00Z"),
        scope,
        "rec-" + sequence,
        AdmissionJournal.Outcome.ADMITTED,
        Optional.of(subject),
        Optional.of("diagnosis"),
        Optional.empty(),
        "stored");
  }

  @Test
  @DisplayName("a file journal drops one segment's lines and keeps every other")
  void fileJournalRedactsOneSegment(@TempDir Path dir) throws Exception {
    var file = dir.resolve("nested").resolve("admissions.ndjson");
    try (var journal = AdmissionJournal.toFile(file)) {
      journal.record(forScope(0, "acme", "jordan-quill"));
      journal.record(forScope(1, "globex", "sam-ridge"));
      journal.record(forScope(2, "acme", "jordan-quill"));

      assertThat(journal.redact("acme")).hasValue(2);

      // Hidden from reads at once; still in the file until the erasure purge pass (#317).
      assertThat(journal.read().orElseThrow())
          .extracting(AdmissionJournal.Entry::scope)
          .containsExactly("globex");
      assertThat(Files.readString(file)).contains("jordan-quill");

      assertThat(journal.purgeRedactions()).hasValue(2);

      // The erased subject must be gone from the bytes on disk, not merely from a view of them.
      var after = Files.readString(file);
      assertThat(after).doesNotContain("jordan-quill").contains("sam-ridge");
      assertThat(Files.readAllLines(file)).hasSize(1);

      // Still appendable afterwards: redaction reopens the file, and a journal that silently
      // stopped recording after an erasure would lose the trail from the erasure onward -- which
      // is precisely the period an auditor asks about.
      journal.record(forScope(4, "globex", "sam-ridge"));
      assertThat(Files.readAllLines(file)).hasSize(2);
    }
    assertThat(Files.list(dir.resolve("nested")).map(Path::toString))
        .withFailMessage("the rewrite temp file must not be left behind")
        .noneMatch(name -> name.endsWith(".redacting"));
  }

  @Test
  @DisplayName("redacting a segment the journal never saw removes nothing and still succeeds")
  void fileJournalRedactsAbsentSegment(@TempDir Path dir) throws Exception {
    var file = dir.resolve("admissions.ndjson");
    try (var journal = AdmissionJournal.toFile(file)) {
      journal.record(forScope(0, "globex", "sam-ridge"));

      // Zero removed is a completed redaction, not a failed one -- the distinction the
      // certificate's `complete()` rests on.
      assertThat(journal.redact("acme")).hasValue(0);
      assertThat(Files.readAllLines(file)).hasSize(1);
    }
  }

  @Test
  @DisplayName("an append-only journal reports that it cannot redact, rather than doing nothing")
  void appendOnlyJournalCannotRedact() {
    AdmissionJournal appendOnly = AdmissionJournal.appendOnly(entry -> {});

    // The default has to be "cannot". "Did nothing" and "cannot" are different facts, and a caller
    // that conflates them attests to an erasure over a trail that still names the subject.
    assertThat(appendOnly.redact("acme")).isEmpty();
    assertThat(AdmissionJournal.none().redact("acme")).hasValue(0);
  }

  /**
   * #317: a reader opening the journal while a writer is mid-line neither cuts the file nor reads
   * the unfinished line, and the writer's line then completes intact.
   */
  @Test
  @DisplayName("a reader opening mid-line leaves the writer's line alone")
  void aReaderOpeningMidLineLeavesTheWritersLineAlone(@TempDir Path dir) throws Exception {
    var file = dir.resolve("admissions.ndjson");
    try (var writer = AdmissionJournal.toFile(file)) {
      writer.record(forScope(0, "acme", "first"));
      var unchanged = new java.util.concurrent.atomic.AtomicBoolean();
      var readerLines = new java.util.concurrent.atomic.AtomicInteger(-1);
      writer.midLineHook(
          () -> {
            try {
              var before = Files.readAllBytes(file);
              try (var reader = AdmissionJournal.toFile(file)) {
                readerLines.set(reader.read().orElseThrow().size());
              }
              unchanged.set(java.util.Arrays.equals(before, Files.readAllBytes(file)));
            } catch (java.io.IOException e) {
              throw new java.io.UncheckedIOException(e);
            }
          });

      writer.record(forScope(1, "acme", "second"));

      assertThat(unchanged).as("the reader left the file byte for byte").isTrue();
      assertThat(readerLines).as("the unfinished line is not yet an entry").hasValue(1);
    }
    try (var reopened = AdmissionJournal.toFile(file)) {
      assertThat(reopened.read().orElseThrow())
          .extracting(e -> e.subject().orElse(""))
          .containsExactly("first", "second");
      assertThat(reopened.tornBytesDropped()).isZero();
    }
  }

  /** A crash's torn line is cut by the first write after it, never by opening. */
  @Test
  @DisplayName("a crash's torn line is cut by the first write, not by opening")
  void aCrashTornLineIsCutByTheFirstWrite(@TempDir Path dir) throws Exception {
    var file = dir.resolve("admissions.ndjson");
    try (var writer = AdmissionJournal.toFile(file)) {
      writer.record(forScope(0, "acme", "first"));
    }
    Files.writeString(file, "{\"torn", java.nio.file.StandardOpenOption.APPEND);
    var torn = Files.readAllBytes(file);
    try (var reader = AdmissionJournal.toFile(file)) {
      assertThat(reader.read().orElseThrow()).hasSize(1);
    }
    assertThat(Files.readAllBytes(file)).as("opening cut nothing").isEqualTo(torn);
    try (var writer = AdmissionJournal.toFile(file)) {
      writer.record(forScope(1, "acme", "second"));
    }
    try (var reopened = AdmissionJournal.toFile(file)) {
      assertThat(reopened.read().orElseThrow())
          .extracting(e -> e.subject().orElse(""))
          .containsExactly("first", "second");
    }
  }

  @Test
  @DisplayName("canRedact has no default: every journal says what it can do (#317)")
  void canRedactHasNoDefault() throws Exception {
    // A default of true let a journal that never implemented removal certify complete erasures.
    var method = AdmissionJournal.class.getMethod("canRedact");
    assertThat(java.lang.reflect.Modifier.isAbstract(method.getModifiers())).isTrue();
    assertThat(method.isDefault()).isFalse();
    assertThat(AdmissionJournal.appendOnly(entry -> {}).canRedact()).isFalse();
    assertThat(AdmissionJournal.none().canRedact()).isTrue();
    assertThat(AdmissionJournal.inMemory(new java.util.ArrayList<>()).canRedact()).isTrue();
    assertThat(AdmissionJournal.stamping(AdmissionJournal.appendOnly(e -> {}), s -> 0L).canRedact())
        .isFalse();
  }

  @Test
  @DisplayName("quiet swallows a failed write but never a failed redaction")
  void quietDoesNotSwallowRedactionFailure() {
    AdmissionJournal broken =
        new AdmissionJournal() {
          @Override
          public void record(AdmissionJournal.Entry entry) {
            throw new IllegalStateException("audit disk full");
          }

          @Override
          public java.util.OptionalInt redact(String segment) {
            throw new IllegalStateException("audit disk full");
          }

          @Override
          public java.util.OptionalInt redactBelow(String segment, long epoch) {
            throw new IllegalStateException("audit disk full");
          }

          @Override
          public boolean canRedact() {
            return true;
          }
        };

    var quiet = AdmissionJournal.quiet(broken);

    assertThatCode(() -> quiet.record(entry(AdmissionJournal.Outcome.ADMITTED, "stored")))
        .doesNotThrowAnyException();
    // Reported as "could not", which is what makes the erasure certificate honest. Swallowing this
    // into a success would turn an IO failure into a false compliance attestation.
    assertThat(quiet.redact("acme")).isEmpty();
  }
}
