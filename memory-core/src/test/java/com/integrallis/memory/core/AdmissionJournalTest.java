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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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
        e -> {
          throw new IllegalStateException("audit disk full");
        };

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

    // Five outcomes cover AdmissionDecision's five branches; the sixth is lifecycle retirement,
    // which does not come from a decision at all but from TTL, forgetting or an explicit
    // retraction. An outcome added without a writer, or a decision added without an outcome, would
    // leave an invisible hole in the trail -- exactly the failure an audit log must not have.
    assertThat(AdmissionJournal.Outcome.values()).hasSize(6);
    assertThat(sink).hasSize(6);
  }
}
