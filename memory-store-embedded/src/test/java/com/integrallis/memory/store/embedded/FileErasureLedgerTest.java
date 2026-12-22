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
                    "dana", Optional.of("semantic"), Set.of("record:1\n2:boundary", "record2"))));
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
      case "unknown-version" -> fields.set(13, "records-v2");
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
