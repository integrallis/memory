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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #686: every journal line the engine writes states, in {@code namedIds}, the stored records its
 * detail names, and a journal read checks those ids, never the detail text. A detail naming a
 * record its reader may not read is withheld whole on a line about a record the reader reads, and
 * the line is not shown at all when it is about no record the reader reads. A line written before
 * {@code namedIds} existed is shown as written only to a reader of every record in the segment.
 *
 * <p>Splitting the detail on punctuation (the first guard) missed {@code plan: alpha/v2} and
 * garbled {@code rec-12} beside a hidden {@code rec-1}; searching it for stored ids was quadratic
 * in crafted ids; parsing its formats (the third review of #689) missed lines no parser knew, among
 * them {@code "; reasserts closed reading <id>"}. Stated ids have none of those failure modes.
 */
class JournalNamedIdsTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Principal USER = Principal.user("dana", "acme");

  /** Cleared below the PII the hidden records hold, so it may not read them. */
  private static final Principal SERVICE = Principal.service("svc", "acme", "dana");

  private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
  private static final String WITHHELD = Memory.WITHHELD_DETAIL;
  private static final String WITHHELD_LEGACY = Memory.WITHHELD_LEGACY_DETAIL;

  private static final Embedder DISTINCT =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[16];
          v[Math.floorMod(text.hashCode(), 16)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private static void remember(Memory memory, String id, String content) {
    memory.remember(
        USER,
        MemoryRecord.create(
            id, SCOPE, MemoryType.SEMANTIC, content, Map.of("authority", "HUMAN"), T0));
  }

  private static void hidden(Memory memory, String id, int n) {
    remember(memory, id, "Page desk " + n + " at 415-555-01" + (10 + n % 90) + ".");
  }

  /** A line as an engine writer words it; {@code named} null for a line from before #686. */
  private static AdmissionJournal.Entry line(
      List<AdmissionJournal.Entry> lines,
      String recordId,
      AdmissionJournal.Outcome outcome,
      String otherId,
      String detail,
      List<String> named) {
    var last = lines.stream().mapToLong(AdmissionJournal.Entry::sequence).max().orElse(0);
    var entry =
        new AdmissionJournal.Entry(
            last + 1,
            T0,
            SCOPE.segmentKey(),
            recordId,
            outcome,
            Optional.empty(),
            Optional.empty(),
            Optional.ofNullable(otherId),
            detail,
            Optional.of(WriteAuthority.CONSOLIDATION));
    if (named != null) {
      entry = entry.naming(named);
    }
    lines.add(entry);
    return entry;
  }

  private static Optional<AdmissionJournal.Entry> seen(
      List<AdmissionJournal.Entry> view, AdmissionJournal.Entry line) {
    return view.stream().filter(e -> e.sequence() == line.sequence()).findFirst();
  }

  @Test
  void aDetailNamingAHiddenRecordIsWithheldWholeOrItsLineIsNotShown() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var memory = Memory.builder().embedder(DISTINCT).build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      remember(memory, "rec-12", "The kettle is in the kitchen.");
      remember(memory, "rec-1/v2", "The bike is in the shed.");
      var hiddenIds = List.of("rec-1", "plan: alpha/v2", "x=y.");
      for (var i = 0; i < hiddenIds.size(); i++) {
        hidden(memory, hiddenIds.get(i), i);
      }
      for (var id : hiddenIds) {
        assertThat(memory.get(SERVICE, SCOPE, id)).as(id).isEmpty();
      }

      var stale =
          line(
              lines,
              "rec-12",
              AdmissionJournal.Outcome.STALE_SOURCE,
              "plan: alpha/v2",
              "source plan: alpha/v2 retired (RETRACTED); still current, marked"
                  + " staleSource=rec-1,x=y.,plan: alpha/v2",
              List.of("plan: alpha/v2", "rec-1", "x=y."));
      var readableOnly =
          line(
              lines,
              "rec-12",
              AdmissionJournal.Outcome.STALE_SOURCE,
              "rec-1/v2",
              "source rec-1/v2 retired (RETRACTED); still current, marked staleSource=rec-1/v2",
              List.of("rec-1/v2"));
      var otherOnly =
          line(
              lines,
              "rec-12",
              AdmissionJournal.Outcome.SUPERSEDED,
              "rec-1",
              "later claim bounded the earlier one",
              List.of());
      var proposalHidden =
          line(
              lines,
              "(proposal)",
              AdmissionJournal.Outcome.PROPOSAL_ACCEPTED,
              "proposal-9",
              "proposal proposal-9 accepted by dana at state abc: 1 change; INVALIDATE x=y."
                  + " invalidated",
              List.of("x=y."));
      var proposalReadable =
          line(
              lines,
              "(proposal)",
              AdmissionJournal.Outcome.PROPOSAL_ACCEPTED,
              "proposal-10",
              "proposal proposal-10 accepted by dana at state abc: 1 change; VERIFY rec-1/v2"
                  + " verified",
              List.of("rec-1/v2"));
      var legacy =
          line(
              lines,
              "rec-12",
              AdmissionJournal.Outcome.RETIRED,
              null,
              "retired by SOURCE_RETIRED: every source of rec-12 is retired (last rec-1)",
              null);
      var legacyPartial =
          line(
              lines,
              "(proposal)",
              AdmissionJournal.Outcome.PROPOSAL_ACCEPTED,
              "proposal-11",
              "proposal proposal-11 PARTIALLY accepted by dana: 0 of 1 changes applied; change 0"
                  + " (VERIFY) failed: no memory rec-1",
              null);

      var journal = memory.journal(SERVICE, SCOPE).orElseThrow();
      var history = memory.journalHistory(SERVICE, SCOPE, "rec-12").orElseThrow();
      for (var view : List.of(journal, history)) {
        assertThat(seen(view, stale))
            .as("a detail naming hidden records, on a line about a readable one")
            .hasValueSatisfying(
                e -> {
                  assertThat(e.detail()).isEqualTo(WITHHELD);
                  assertThat(e.otherId()).isEmpty();
                  assertThat(e.toJsonLine()).doesNotContain("rec-1\"").doesNotContain("x=y.");
                });
        assertThat(seen(view, readableOnly)).contains(readableOnly);
        assertThat(seen(view, otherOnly))
            .as("a hidden otherId the detail does not name: the id withheld, the detail kept")
            .hasValueSatisfying(
                e -> {
                  assertThat(e.detail()).isEqualTo("later claim bounded the earlier one");
                  assertThat(e.otherId()).isEmpty();
                });
        assertThat(seen(view, legacy))
            .as("a line from before #686, to a reader who may not read every record")
            .hasValueSatisfying(e -> assertThat(e.detail()).isEqualTo(WITHHELD_LEGACY));
      }
      assertThat(seen(journal, proposalHidden)).as("about no record it reads").isEmpty();
      assertThat(seen(journal, proposalReadable)).contains(proposalReadable);
      assertThat(seen(journal, legacyPartial))
          .hasValueSatisfying(e -> assertThat(e.detail()).isEqualTo(WITHHELD_LEGACY));

      var full = memory.journal(USER, SCOPE).orElseThrow();
      assertThat(full)
          .as("a reader of every record sees every line as written, its old lines included")
          .contains(stale, readableOnly, otherOnly, proposalHidden, proposalReadable, legacy)
          .contains(legacyPartial);
    }
  }

  /**
   * Third review of #689: an admission that reasserts a closed reading appends {@code "; reasserts
   * closed reading <id>"} to its detail, which the format parser read as text, so another agent
   * read the id of a private memory. The line now names it, and its detail is withheld.
   */
  @Test
  void aReassertedPrivateReadingIsNotNamedToAnotherAgent() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    var team = MemoryScope.of("acme", "team");
    var owner = Principal.agent("owner", "acme", "team");
    var eve = Principal.agent("eve", "acme", "team");
    var user = Principal.user("team", "acme");
    try (var memory =
        Memory.builder()
            .embedder(DISTINCT)
            .clock(java.time.Clock.fixed(T0.plusSeconds(30), java.time.ZoneOffset.UTC))
            .build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
      var text = "The launch moves to Thursday.";
      memory.remember(
          owner,
          MemoryRecord.create(
              "secret-r1",
              team.withAgent("owner"),
              MemoryType.SEMANTIC,
              text,
              Map.of("authority", "AGENT"),
              T0));
      memory.invalidate(owner, team.withAgent("owner"), "secret-r1", InvalidationReason.RETRACTED);
      memory.remember(
          user,
          MemoryRecord.create(
              "open-r2",
              team,
              MemoryType.SEMANTIC,
              text,
              Map.of("authority", "HUMAN"),
              T0.plusSeconds(60)));
      assertThat(lines)
          .as("the reassertion is journalled, naming the closed reading")
          .anyMatch(
              e ->
                  e.recordId().equals("open-r2")
                      && e.detail().contains("reasserts closed reading secret-r1")
                      && e.namedIds().orElse(List.of()).contains("secret-r1"));
      assertThat(memory.get(eve, team, "open-r2")).isPresent();

      for (var e : memory.journal(eve, team).orElseThrow()) {
        assertThat(e.toJsonLine()).as("a line eve sees").doesNotContain("secret-r1");
      }
      assertThat(memory.journal(user, team).orElseThrow())
          .anyMatch(e -> e.detail().contains("reasserts closed reading secret-r1"));
    }
  }

  /**
   * #701 item 5: the reassertion line is a copy of the admission line with the closed reading
   * appended, and the copy dropped the line's agent, so under agent privacy an agent's own
   * reassertion read as a line no agent produced.
   */
  @Test
  void aReassertionKeepsTheAgentThatWroteIt() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    var team = MemoryScope.of("acme", "team");
    var owner = Principal.agent("owner", "acme", "team");
    try (var memory =
        Memory.builder()
            .embedder(DISTINCT)
            .clock(java.time.Clock.fixed(T0.plusSeconds(30), java.time.ZoneOffset.UTC))
            .build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      var text = "The launch moves to Thursday.";
      var own = team.withAgent("owner");
      memory.remember(
          owner,
          MemoryRecord.create(
              "own-r1", own, MemoryType.SEMANTIC, text, Map.of("authority", "AGENT"), T0));
      memory.invalidate(owner, own, "own-r1", InvalidationReason.RETRACTED);
      memory.remember(
          owner,
          MemoryRecord.create(
              "own-r2",
              own,
              MemoryType.SEMANTIC,
              text,
              Map.of("authority", "AGENT"),
              T0.plusSeconds(60)));
      assertThat(lines)
          .filteredOn(e -> e.detail().contains("reasserts closed reading own-r1"))
          .singleElement()
          .satisfies(
              e -> {
                assertThat(e.recordId()).isEqualTo("own-r2");
                assertThat(e.agent()).contains("owner");
              });
    }
  }

  /** {@code namedIds} round-trips through a line, whatever its ids hold; an old line has none. */
  @Test
  void namedIdsRoundTripAndAnOldLineSaysNothing() {
    var entry =
        new AdmissionJournal.Entry(
                7,
                T0,
                SCOPE.segmentKey(),
                "rec-12",
                AdmissionJournal.Outcome.STALE_SOURCE,
                Optional.empty(),
                Optional.empty(),
                Optional.of("a,b"),
                "detail",
                Optional.of(WriteAuthority.CONSOLIDATION))
            .naming(List.of("a,b", "plan: alpha/v2", "x=\"y\"", ""));
    assertThat(AdmissionJournal.Entry.parse(entry.toJsonLine())).isEqualTo(entry);
    var none = entry.naming(List.of());
    assertThat(AdmissionJournal.Entry.parse(none.toJsonLine()).namedIds()).contains(List.of());
    var old =
        "{\"v\":1,\"seq\":3,\"at\":\"2026-12-01T00:00:00Z\",\"scope\":\"s\",\"recordId\":\"r\","
            + "\"outcome\":\"RETIRED\",\"authority\":\"UNSPECIFIED\",\"detail\":\"d\"}";
    assertThat(AdmissionJournal.Entry.parse(old).namedIds()).isEmpty();
  }
}
