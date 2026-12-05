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
package com.integrallis.memory.core.dreaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #27: the serialised proposal format, version 1, pinned by a committed fixture (documented in
 * docs/dreaming.md). The fixture is written from proposals built here and read back to the same
 * values, so a change to either the encoding or the decoding fails until the version is bumped and
 * a new fixture committed.
 *
 * <p>On a mismatch the actual encoding is written to {@code build/proposal-v1-actual.ndjson}, so a
 * deliberate format change can be inspected before the fixture is replaced.
 */
class ProposalFormatV1Test {

  private static final String FIXTURE = "/dreaming/proposal-v1-fixture.ndjson";
  private static final String SURVIVOR_FIXTURE = "/dreaming/proposal-v1-survivor.ndjson";
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-05-01T00:00:00Z"), ZoneOffset.UTC);

  @Test
  void theCommittedV1FixtureIsWhatTheseProposalsSerialiseToAndReadsBackToThem() throws Exception {
    var expected = List.of(everyOperation(), identityWithoutJournal());
    var actual = String.join("\n", expected.stream().map(ProposedGeneration::toJson).toList());

    var fixture = fixture();
    if (!fixture.strip().equals(actual)) {
      Files.writeString(
          Path.of("build", "proposal-v1-actual.ndjson"), actual + "\n", StandardCharsets.UTF_8);
    }
    var lines = fixture.lines().filter(l -> !l.isBlank()).toList();
    assertThat(lines).hasSize(2);
    for (var i = 0; i < lines.size(); i++) {
      assertThat(expected.get(i).toJson()).isEqualTo(lines.get(i));
      var read = ProposedGeneration.parse(lines.get(i));
      assertThat(read).isEqualTo(expected.get(i));
      assertThat(read.toJson()).isEqualTo(lines.get(i));
    }
    assertThat(ProposedGeneration.FORMAT_VERSION).isEqualTo(1);
  }

  @Test
  void theFixturePinsEveryOperationAndBothKindsOfCitation() throws Exception {
    var line = fixture().lines().findFirst().orElseThrow();
    var proposal = ProposedGeneration.parse(line);

    assertThat(proposal.changes())
        .extracting(Change::operation)
        .containsExactly(
            Change.Operation.ADD,
            Change.Operation.SUPERSEDE,
            Change.Operation.INVALIDATE,
            Change.Operation.VERIFY);
    assertThat(proposal.changes())
        .flatExtracting(c -> c.deliberation().inputs())
        .hasAtLeastOneElementOfType(Citation.RecordInput.class)
        .hasAtLeastOneElementOfType(Citation.TranscriptSpan.class);
    assertThat(line).startsWith("{\"v\":1,\"id\":\"" + proposal.id() + "\",");
  }

  @Test
  void aVersion1LineWrittenBeforeTheStateFieldStillReadsWithNoState() throws Exception {
    // The basis gained "state" (#29); a field added is not a version bumped, so a line without it
    // is still a version-1 proposal. It reads back with no state, and acceptance refuses it.
    String old;
    try (var in = getClass().getResourceAsStream("/dreaming/proposal-v1-without-state.ndjson")) {
      old = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    for (var line : old.lines().filter(l -> !l.isBlank()).toList()) {
      var read = ProposedGeneration.parse(line);
      assertThat(read.basis().state()).isEmpty();
      assertThat(read.toJson()).isEqualTo(line);
    }
    assertThat(fixture()).contains("\"state\":\"");
  }

  @Test
  void anotherVersionOrAnEditedProposalIsRefusedRatherThanHalfRead() throws Exception {
    var line = fixture().lines().findFirst().orElseThrow();

    assertThatThrownBy(() -> ProposedGeneration.parse(line.replaceFirst("\"v\":1", "\"v\":2")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("version 2");
    // The id is a hash of the content: an edit anywhere else no longer matches it.
    assertThatThrownBy(
            () ->
                ProposedGeneration.parse(
                    line.replace("\"op\":\"VERIFY\"", "\"op\":\"INVALIDATE\"")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("does not match its content");
    assertThatThrownBy(() -> ProposedGeneration.parse(line + "x"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> ProposedGeneration.parse(line.substring(0, line.length() / 2)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aSupersedeNamingASurvivorIsPinnedByItsOwnFixtureAndTheOriginalLinesAreUnchanged()
      throws Exception {
    // "survivor" (#28) was added to version 1 as "state" was (#29): optional and omitted when
    // absent, so every line written before it reads and hashes as it did. The original fixture
    // above is unchanged and still passes; this line pins the new member.
    var expected = duplicateMerge();
    String pinned;
    try (var in = getClass().getResourceAsStream(SURVIVOR_FIXTURE)) {
      assertThat(in).as("fixture " + SURVIVOR_FIXTURE).isNotNull();
      pinned = new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
    }
    if (!pinned.equals(expected.toJson())) {
      Files.writeString(
          Path.of("build", "proposal-v1-survivor-actual.ndjson"),
          expected.toJson() + "\n",
          StandardCharsets.UTF_8);
    }
    assertThat(expected.toJson()).isEqualTo(pinned);
    var read = ProposedGeneration.parse(pinned);
    assertThat(read).isEqualTo(expected);
    assertThat(read.changes().getFirst().survivor()).hasValue("m1");
    assertThat(read.changes().getFirst().record()).isEmpty();
    assertThat(pinned).contains("\"survivor\":\"m1\"");
    assertThat(fixture()).doesNotContain("\"survivor\"");
  }

  /** The duplicate-merge stage over two identical records: one SUPERSEDE naming a survivor. */
  private static ProposedGeneration duplicateMerge() {
    var m1 = record("m1", "Jordan prefers email.", T0);
    var m2 =
        MemoryRecord.create(
            "m2",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan prefers email.",
            Map.of(WriteAuthority.KEY, "AGENT", "topics", "contact"),
            T1);
    var generation = new Generation(SCOPE, List.of(m1, m2), Optional.empty());
    return Dream.staged(CLOCK, List.of(DreamStages.of(CLOCK).duplicateMerge()))
        .propose(SCOPE, generation, List.of());
  }

  private static String fixture() throws Exception {
    try (var in = ProposalFormatV1Test.class.getResourceAsStream(FIXTURE)) {
      assertThat(in).as("fixture " + FIXTURE).isNotNull();
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** A journalled two-record generation, a transcript, and one change of every operation. */
  private static ProposedGeneration everyOperation() {
    var m1 = record("m1", "Jordan prefers email.", T0);
    var m2 = record("m2", "Jordan works at \"Initech\".\nSince 2024.", T0);
    var journal =
        List.of(
            entry(0, T0, "m1", AdmissionJournal.Outcome.ADMITTED),
            entry(1, T0, "m2", AdmissionJournal.Outcome.ADMITTED));
    var generation = new Generation(SCOPE, List.of(m1, m2), Optional.of(journal));
    var transcript =
        new Transcript(
            "s1",
            java.util.Optional.empty(),
            List.of(
                MemoryMessage.user("I left Initech last month.", T1),
                MemoryMessage.assistant("Noted. Where are you now?", T1.plusSeconds(5)),
                MemoryMessage.user("Phone me, email is dead to me.", T1.plusSeconds(30))),
            java.util.Optional.empty());
    var m1Input = new Citation.RecordInput("m1", m1.contentHash());
    var m2Input = new Citation.RecordInput("m2", m2.contentHash());
    var stage =
        new DreamStage() {
          @Override
          public String name() {
            return "fixture";
          }

          @Override
          public List<Change> propose(Generation g, List<Transcript> t) {
            return List.of(
                Change.add(
                    record(
                        "n1",
                        "Jordan changes contact preferences \"often\".\nSeen in two sessions.",
                        T1),
                    Deliberation.of(
                        name(),
                        List.of(m1Input, new Citation.TranscriptSpan("s1", 2, 3)),
                        "recurs across sessions")),
                Change.supersede(
                    "m1",
                    record("n2", "Jordan prefers phone.", T1),
                    Deliberation.of(
                        name(),
                        List.of(m1Input, new Citation.TranscriptSpan("s1", 2, 3)),
                        "the user said \"phone me\"")),
                Change.invalidate(
                    "m2",
                    Deliberation.of(
                        name(),
                        List.of(m2Input, new Citation.TranscriptSpan("s1", 0, 1)),
                        "the user left Initech")),
                Change.verify(
                    "m1",
                    Deliberation.of(
                        name(),
                        List.of(m1Input, new Citation.TranscriptSpan("s1", 0, 3)),
                        "email was the preference until this session")));
          }
        };
    return Dream.staged(CLOCK, List.of(DreamStage.identity(), stage))
        .propose(SCOPE, generation, List.of(transcript));
  }

  /** The identity: a stage ran over a journal-less generation and proposed nothing. */
  private static ProposedGeneration identityWithoutJournal() {
    var generation =
        new Generation(SCOPE, List.of(record("m1", "Jordan prefers email.", T0)), Optional.empty());
    return Dream.staged(CLOCK, List.of(DreamStage.identity()))
        .propose(SCOPE, generation, List.of());
  }

  private static MemoryRecord record(String id, String content, Instant at) {
    return MemoryRecord.create(
        id, SCOPE, MemoryType.SEMANTIC, content, Map.of(WriteAuthority.KEY, "AGENT"), at);
  }

  private static AdmissionJournal.Entry entry(
      long seq, Instant at, String id, AdmissionJournal.Outcome outcome) {
    return new AdmissionJournal.Entry(
        seq,
        at,
        SCOPE.segmentKey(),
        id,
        outcome,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        "stored",
        Optional.of(WriteAuthority.AGENT));
  }
}
