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
package com.integrallis.memory.store.embedded;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.erasure.ErasureMethod;
import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.model.MemoryScope;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FileErasureLedgerTest {
  @TempDir Path directory;
  private static final Instant AT = Instant.parse("2026-12-21T00:00:00Z");

  private Path file() {
    return directory.resolve("erasures.log");
  }

  @Test
  void selectionSurvivesReopenAndPurgeWithoutChangingItsScope() {
    var selected =
        new ErasureCertificate(
            MemoryScope.of("acme", "channel"),
            "request",
            AT,
            2,
            ErasureMethod.PHYSICAL_DELETE,
            "privacy",
            OptionalInt.of(2),
            PurgeStatus.PENDING,
            AT.plusSeconds(60),
            Optional.empty(),
            0,
            true,
            Optional.of(
                new ErasureCertificate.Selection(
                    "dana",
                    Optional.of("semantic"),
                    Set.of("record:1\n2:boundary", "record2"),
                    Set.of("copy:1\n2:boundary"),
                    9,
                    Set.of(
                        new ErasureCertificate.SourceTurn(
                            "thread:1\n", "incarnation", "turn.2")))));
    try (var ledger = new FileErasureLedger(file())) {
      ledger.record(selected);
    }
    try (var ledger = new FileErasureLedger(file())) {
      assertThat(ledger.entries()).containsExactly(selected);
      ledger.record(selected.purged(AT.plusSeconds(1)));
    }
    try (var ledger = new FileErasureLedger(file())) {
      assertThat(ledger.entries()).containsExactly(selected.purged(AT.plusSeconds(1)));
      assertThat(ledger.pending()).isEmpty();
    }
  }

  @Test
  void frozenSourceTurnsCannotBeDroppedByAStaleLedgerWriter() {
    var entry =
        new ErasureCertificate(
            MemoryScope.of("acme", "channel"),
            "request",
            AT,
            1,
            ErasureMethod.PHYSICAL_DELETE,
            "operator",
            OptionalInt.of(0),
            PurgeStatus.PENDING,
            AT.plusSeconds(60),
            Optional.empty(),
            0,
            true,
            Optional.of(
                new ErasureCertificate.Selection("dana", Optional.empty(), Set.of("root"))));
    var old = entry.selection().orElseThrow();
    var turn = new ErasureCertificate.SourceTurn("thread", "incarnation", "turn");
    var extended =
        new ErasureCertificate(
            entry.segment(),
            entry.requestId(),
            entry.erasedAt(),
            entry.recordsErased(),
            entry.method(),
            entry.issuedBy(),
            entry.journalEntriesRedacted(),
            entry.purgeStatus(),
            entry.purgeDeadline(),
            entry.purgedAt(),
            entry.segmentEpoch(),
            entry.journalRedactable(),
            Optional.of(
                new ErasureCertificate.Selection(
                    old.author(),
                    old.typeId(),
                    old.recordIds(),
                    old.copyIds(),
                    old.copyRevision(),
                    Set.of(turn))));
    try (var ledger = new FileErasureLedger(file())) {
      ledger.record(extended);
      ledger.record(extended.withCopies(Set.of("new-copy"), 1));
      assertThat(ledger.entries().getFirst().selection().orElseThrow().sourceTurns())
          .containsExactly(turn);
      assertThatThrownBy(() -> ledger.record(entry)).isInstanceOf(IllegalArgumentException.class);
      assertThat(ledger.entries().getFirst().selection().orElseThrow().sourceTurns())
          .containsExactly(turn);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"missing", "truncated", "duplicate", "blank", "negative", "overflow", "extra"})
  void malformedSourceTurnsCannotWeakenAnErasure(String fault) {
    var fields = legacy();
    fields.set(11, "0");
    fields.addAll(
        List.of(
            "true",
            "records-v4",
            "dana",
            "semantic",
            "1",
            "root",
            "0",
            "0",
            "1",
            "thread",
            "incarnation",
            "turn"));
    switch (fault) {
      case "missing" -> fields.subList(20, fields.size()).clear();
      case "truncated" -> fields.removeLast();
      case "duplicate" -> {
        fields.set(20, "2");
        fields.addAll(List.of("thread", "incarnation", "turn"));
      }
      case "blank" -> fields.set(22, "");
      case "negative" -> fields.set(20, "-1");
      case "overflow" -> fields.set(20, "2147483647");
      case "extra" -> fields.add("unaccounted");
      default -> throw new AssertionError(fault);
    }
    raw(fields);
    try (var ledger = new FileErasureLedger(file())) {
      assertThatThrownBy(ledger::entries).isInstanceOf(RuntimeException.class);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"missing-count", "truncated", "duplicate", "negative", "root-overlap"})
  void malformedCopyIdentitiesCannotWeakenAnErasure(String fault) {
    var fields = legacy();
    fields.set(11, "0");
    fields.addAll(
        List.of("true", "records-v2", "dana", "semantic", "1", "root", "2", "copy", "leaf"));
    switch (fault) {
      case "missing-count" -> fields.subList(18, fields.size()).clear();
      case "truncated" -> fields.removeLast();
      case "duplicate" -> fields.set(20, "copy");
      case "negative" -> fields.set(18, "-1");
      case "root-overlap" -> fields.set(20, "root");
      default -> throw new AssertionError(fault);
    }
    raw(fields);
    try (var ledger = new FileErasureLedger(file())) {
      assertThatThrownBy(ledger::entries).isInstanceOf(RuntimeException.class);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"records-v1", "records-v2"})
  void oldFrozenSelectionsDecodeWithoutDiscoveredCopies(String version) {
    var fields = legacy();
    fields.set(11, "0");
    fields.addAll(List.of("true", version, "dana", "semantic", "1", "root"));
    if (version.equals("records-v2")) fields.add("0");
    raw(fields);
    try (var ledger = new FileErasureLedger(file())) {
      var selection = ledger.entries().getFirst().selection().orElseThrow();
      assertThat(selection.recordIds()).containsExactly("root");
      assertThat(selection.copyIds()).isEmpty();
      assertThat(selection.copyRevision()).isZero();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void stalePurgeCannotDropNewCopyObligations(boolean persistent) {
    var entry =
        new ErasureCertificate(
            MemoryScope.of("acme", "channel"),
            "request",
            AT,
            1,
            ErasureMethod.PHYSICAL_DELETE,
            "operator",
            OptionalInt.of(0),
            PurgeStatus.PENDING,
            AT.plusSeconds(60),
            Optional.empty(),
            0,
            true,
            Optional.of(
                new ErasureCertificate.Selection("dana", Optional.empty(), Set.of("root"))));
    try (var ledger =
        persistent
            ? new FileErasureLedger(file())
            : com.integrallis.memory.api.erasure.ErasureLedger.inMemory()) {
      ledger.record(entry);
      ledger.record(entry.withCopies(Set.of("bridge"), 0));
      ledger.record(entry.withCopies(Set.of("leaf"), 0));
      ledger.record(entry.purged(AT.plusSeconds(1)));
      var latest = ledger.entries().getFirst();
      assertThat(latest.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
      assertThat(latest.purgedAt()).isEmpty();
      assertThat(latest.selection().orElseThrow().copyIds())
          .containsExactlyInAnyOrder("bridge", "leaf");
      ledger.record(latest.purged(AT.plusSeconds(2)));
      assertThat(ledger.entries().getFirst().purgeStatus()).isEqualTo(PurgeStatus.PURGED);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"missing", "negative", "non-numeric"})
  void malformedRevisionCannotWeakenAnErasure(String fault) {
    var fields = legacy();
    fields.set(11, "0");
    fields.addAll(List.of("true", "records-v3", "dana", "semantic", "1", "root", "0"));
    if (!fault.equals("missing")) fields.add(fault.equals("negative") ? "-1" : "NaN");
    raw(fields);
    try (var ledger = new FileErasureLedger(file())) {
      assertThatThrownBy(ledger::entries).isInstanceOf(RuntimeException.class);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void repeatedKnownCopyInvalidatesAnOlderPurgeSnapshot(boolean persistent) {
    var fields = legacy();
    fields.set(11, "0");
    fields.addAll(List.of("true", "records-v1", "dana", "semantic", "1", "root"));
    raw(fields);
    ErasureCertificate initial;
    try (var fileLedger = new FileErasureLedger(file())) {
      initial = fileLedger.entries().getFirst();
    }
    try (var ledger =
        persistent
            ? new FileErasureLedger(directory.resolve("observations.log"))
            : com.integrallis.memory.api.erasure.ErasureLedger.inMemory()) {
      ledger.record(initial);
      var first = ledger.observeCopies("acme", "request", Set.of("root"));
      var second = ledger.observeCopies("acme", "request", Set.of("root"));
      assertThat(second.selection().orElseThrow().copyRevision()).isEqualTo(2);
      ledger.record(first.purged(AT.plusSeconds(1)));
      var latest = ledger.find("acme", "request").orElseThrow();
      assertThat(latest).isEqualTo(second);
      assertThat(latest.purgeStatus()).isEqualTo(PurgeStatus.PENDING);
      assertThat(latest.selection().orElseThrow().recordIds()).containsExactly("root");
      assertThat(latest.selection().orElseThrow().copyIds()).isEmpty();
      ledger.record(latest.purged(AT.plusSeconds(2)));
      assertThat(ledger.pending()).isEmpty();
    }
  }

  private static List<String> legacy() {
    return new ArrayList<>(
        List.of(
            "acme",
            "channel",
            "request",
            AT.toString(),
            "2",
            "PHYSICAL_DELETE",
            "privacy",
            "0",
            "PENDING",
            AT.plusSeconds(60).toString(),
            "",
            "1"));
  }

  private void raw(List<String> fields) {
    var text = new StringBuilder();
    fields.forEach(value -> text.append(value.length()).append(':').append(value));
    try (var store = FileDocumentStore.strict(file())) {
      store.put("fixture", text.toString());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void oldWholeSegmentFormatsRemainWholeSegment(boolean hasRedactable) {
    var fields = legacy();
    if (hasRedactable) {
      fields.add("true");
    }
    raw(fields);
    try (var ledger = new FileErasureLedger(file())) {
      var entry = ledger.entries().getFirst();
      assertThat(entry.selection()).isEmpty();
      assertThat(entry.segmentEpoch()).isEqualTo(1);
      assertThat(entry.journalRedactable()).isTrue();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"unknown-version", "truncated", "duplicate-id", "negative-count", "wrong-epoch"})
  void brokenSelectionsNeverDecodeAsWholeSegment(String fault) {
    var fields = legacy();
    fields.set(11, "0");
    fields.addAll(List.of("true", "records-v1", "dana", "semantic", "2", "one", "two"));
    switch (fault) {
      case "unknown-version" -> fields.set(13, "records-v999");
      case "truncated" -> fields.removeLast();
      case "duplicate-id" -> fields.set(18, "one");
      case "negative-count" -> fields.set(16, "-1");
      case "wrong-epoch" -> fields.set(11, "1");
      default -> throw new AssertionError(fault);
    }
    raw(fields);
    try (var ledger = new FileErasureLedger(file())) {
      assertThatThrownBy(ledger::entries).isInstanceOf(RuntimeException.class);
    }
  }
}
