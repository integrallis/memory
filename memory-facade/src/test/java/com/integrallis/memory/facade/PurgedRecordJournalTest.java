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
import com.integrallis.memory.api.security.Principal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #684: the journal's visibility rules acted on an id a line names only while that id was a stored
 * record. Once a record is purged its id is no longer stored, and a line about a candidate that was
 * never stored (a duplicate of the purged record, a refused supersession of it) was shown to every
 * principal of the segment, with the candidate's subject, predicate and detail, which describe the
 * purged record.
 *
 * <p>A line now names a record that is no longer stored when its {@code namedIds} lists an id that
 * is not stored ({@code namedIds} lists only ids that were stored when the line was written), or
 * when it is about a candidate that was not stored and its {@code otherId} names nothing stored.
 * Such a line is treated as naming a record its reader may not read, unless the reader may read
 * every record of the segment: the rule a line from before {@code namedIds} already follows. Lines
 * whose {@code otherId} is not a record by their kind (a task, a proposal, a forget preview, a
 * session turn on a line about a stored record) are unchanged.
 *
 * <p>The lines are written straight into the journal: a record leaves the store only by segment
 * erasure, whose earlier lines are hidden by their epoch, so the shape reaches a reader only
 * through a write that raced the erasure or a restore. The test holds the rule for the shape
 * itself.
 */
class PurgedRecordJournalTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Principal USER = Principal.user("dana", "acme");

  /** Cleared below the PII one stored record holds, so it may not read every record. */
  private static final Principal SERVICE = Principal.service("svc", "acme", "dana");

  private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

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
                Optional.of("office"),
                Optional.of("city"),
                Optional.ofNullable(otherId),
                detail,
                Optional.of(WriteAuthority.HUMAN))
            .naming(named);
    lines.add(entry);
    return entry;
  }

  private static Optional<AdmissionJournal.Entry> seen(
      List<AdmissionJournal.Entry> view, AdmissionJournal.Entry line) {
    return view.stream().filter(e -> e.sequence() == line.sequence()).findFirst();
  }

  @Test
  void aLineNamingARecordNoLongerStoredIsWithheldFromAPartialReader() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var memory = Memory.builder().embedder(DISTINCT).build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      remember(memory, "rec-open", "The kettle is in the kitchen.");
      remember(memory, "rec-pii", "Page the desk at 415-555-0110.");
      assertThat(memory.get(SERVICE, SCOPE, "rec-pii")).isEmpty();

      var duplicate =
          line(
              lines,
              "cand-1",
              AdmissionJournal.Outcome.NEAR_DUPLICATE,
              "purged-1",
              "near duplicate of purged-1 (similarity=0.990)",
              List.of("purged-1"));
      var refused =
          line(
              lines,
              "cand-2",
              AdmissionJournal.Outcome.SUPERSESSION_REFUSED,
              "purged-2",
              "incumbent outranks the candidate",
              List.of());
      var namedInDetail =
          line(
              lines,
              "rec-open",
              AdmissionJournal.Outcome.STALE_SOURCE,
              null,
              "source purged-3 retired (RETRACTED); still current, marked staleSource=purged-3",
              List.of("purged-3"));
      var task =
          line(
              lines,
              "(task)",
              AdmissionJournal.Outcome.TASK_SETTLED,
              "task-7",
              "task task-7 succeeded: 0 promoted",
              List.of());
      var proposal =
          line(
              lines,
              "(proposal)",
              AdmissionJournal.Outcome.PROPOSAL_ACCEPTED,
              "proposal-9",
              "proposal proposal-9 accepted by dana at state abc: 0 changes",
              List.of());
      var turn =
          line(
              lines,
              "rec-open",
              AdmissionJournal.Outcome.RETIRED,
              "2026-12-01T00:00:05Z",
              "retired by SOURCE_RETIRED: no supporting session turn of rec-open is left (last"
                  + " forgotten 2026-12-01T00:00:05Z)",
              List.of());

      var journal = memory.journal(SERVICE, SCOPE).orElseThrow();
      assertThat(seen(journal, duplicate))
          .as("a duplicate of a record no longer stored, its claim and detail describing it")
          .isEmpty();
      assertThat(seen(journal, refused))
          .as("a refused supersession of a record no longer stored, its id not in the detail")
          .isEmpty();
      assertThat(seen(journal, namedInDetail))
          .as("a line about a readable record whose detail names a record no longer stored")
          .hasValueSatisfying(
              e -> {
                assertThat(e.detail()).isEqualTo(Memory.WITHHELD_DETAIL);
                assertThat(e.namedIds()).contains(List.of());
              });
      assertThat(seen(journal, task)).as("a task id is not a record").contains(task);
      assertThat(seen(journal, proposal)).as("a proposal id is not a record").contains(proposal);
      assertThat(seen(journal, turn))
          .as("a session turn on a line about a readable record is not a record")
          .contains(turn);

      var history = memory.journalHistory(SERVICE, SCOPE, "rec-open").orElseThrow();
      assertThat(seen(history, namedInDetail))
          .hasValueSatisfying(e -> assertThat(e.detail()).isEqualTo(Memory.WITHHELD_DETAIL));
      assertThat(seen(history, turn)).contains(turn);

      assertThat(memory.journal(USER, SCOPE).orElseThrow())
          .as("a reader of every record of the segment sees every line as written")
          .contains(duplicate, refused, namedInDetail, task, proposal, turn);
    }
  }
}
