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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * #64, made exhaustive: for <em>every</em> kind of admission decision, what the decision tells the
 * caller agrees with what was persisted and with what the journal says.
 *
 * <p>#64 was a decision whose name and effect disagreed: a near duplicate was written under the
 * candidate's id while the caller was handed the neighbour's. The REST fix covered that one branch.
 * This test enumerates {@link AdmissionDecision}'s permitted subclasses, drives one scripted
 * admission into each on a real store, and fails if a kind is not exercised, so a decision kind
 * added later cannot ship without saying which record holds the posted text. For each decision:
 *
 * <ul>
 *   <li>the <b>holder</b> (the candidate's id for every kind that writes; the existing id for an
 *       exact duplicate; none for a refusal) is stored and holds exactly the posted content;
 *   <li>the stored-record count moves by one for every kind that writes and by zero otherwise;
 *   <li>the journal line names the candidate and, as {@code otherId}, the record the decision is
 *       about (the neighbour, the incumbent, the duplicate);
 *   <li>and replaying the journal's outcomes reproduces the stored-record count.
 * </ul>
 */
class AdmissionOutcomeConformanceTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final MemoryScope LOCKED = MemoryScope.of("acme", "locked");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Instant T2 = Instant.parse("2026-05-01T00:00:00Z");
  private static final int DIM = 16;

  /** The journal outcomes that store a record; the others store nothing. */
  private static final Set<AdmissionJournal.Outcome> STORING =
      EnumSet.of(
          AdmissionJournal.Outcome.ADMITTED,
          AdmissionJournal.Outcome.NEAR_DUPLICATE,
          AdmissionJournal.Outcome.SUPERSEDED,
          AdmissionJournal.Outcome.SUPERSESSION_REFUSED,
          AdmissionJournal.Outcome.POSSIBLE_UPDATE);

  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  private static float[] axis(int i) {
    var v = new float[DIM];
    v[i] = 1;
    return v;
  }

  private static MemoryRecord record(
      MemoryScope scope,
      String id,
      String content,
      Map<String, String> meta,
      WriteAuthority who,
      Instant validFrom) {
    var metadata = new HashMap<>(meta);
    metadata.put(WriteAuthority.KEY, who.name());
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, content, metadata, validFrom);
  }

  private static Map<String, String> claim(String subject, String... extra) {
    var meta = new HashMap<String, String>();
    meta.put("subject", subject);
    meta.put("predicate", "prefers");
    for (int i = 0; i + 1 < extra.length; i += 2) {
      meta.put(extra[i], extra[i + 1]);
    }
    return meta;
  }

  @Test
  void everyDecisionKindNamesTheRecordThatHoldsThePostedTextAndTheJournalAgrees() {
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(DIM),
            null,
            com.integrallis.memory.api.query.RetrievalSettings.defaults().semanticOnly())) {
      store.admissionJournal(AdmissionJournal.inMemory(lines));
      store.writePolicies(
          WritePolicies.of(
              WritePolicy.of("ALL", "HUMAN"),
              Map.of(LOCKED.segmentKey(), WritePolicy.of("HUMAN", "HUMAN"))));
      var defaults = AdmissionSettings.defaults();
      var seen = new HashSet<Class<?>>();

      // Admitted
      step(
          store,
          seen,
          defaults,
          record(SCOPE, "a1", "Jordan keeps a ficus.", Map.of(), WriteAuthority.HUMAN, T0),
          axis(0));
      // ExactDuplicate: the same bytes again, under another id
      step(
          store,
          seen,
          defaults,
          record(SCOPE, "a2", "Jordan keeps a ficus.", Map.of(), WriteAuthority.HUMAN, T0),
          axis(0));
      // NearDuplicate: the same vector, different text, same type
      step(
          store,
          seen,
          defaults,
          record(SCOPE, "n1", "Jordan keeps a ficus plant.", Map.of(), WriteAuthority.HUMAN, T0),
          axis(0));
      // Contradicts: a human claim on an incumbent's key, valid later
      step(
          store,
          seen,
          defaults,
          record(SCOPE, "c0", "Jordan prefers email.", claim("jordan"), WriteAuthority.HUMAN, T0),
          axis(1));
      step(
          store,
          seen,
          defaults,
          record(SCOPE, "c1", "Jordan prefers phone.", claim("jordan"), WriteAuthority.HUMAN, T1),
          axis(2));
      // Contradicts, bounded: an earlier claim arriving late is written and bounded
      step(
          store,
          seen,
          defaults,
          record(SCOPE, "c2", "Jordan prefers fax.", claim("jordan"), WriteAuthority.HUMAN, T0),
          axis(3));
      // ContradictsUntrusted: a reported claim against an authoritative incumbent
      step(
          store,
          seen,
          defaults,
          record(
              SCOPE,
              "u0",
              "Riley prefers tea.",
              claim("riley", "trust", "AUTHORITATIVE"),
              WriteAuthority.HUMAN,
              T0),
          axis(4));
      step(
          store,
          seen,
          defaults,
          record(
              SCOPE,
              "u1",
              "Riley prefers coffee.",
              claim("riley", "trust", "REPORTED"),
              WriteAuthority.HUMAN,
              T1),
          axis(5));
      // SupersessionDenied: an agent may admit here but not supersede
      step(
          store,
          seen,
          defaults,
          record(SCOPE, "s0", "Sam prefers trains.", claim("sam"), WriteAuthority.HUMAN, T0),
          axis(6));
      step(
          store,
          seen,
          defaults,
          record(SCOPE, "s1", "Sam prefers planes.", claim("sam"), WriteAuthority.AGENT, T1),
          axis(7));
      // PossibleUpdate: the update gate holds a claim without an update signal
      step(
          store,
          seen,
          defaults,
          record(SCOPE, "p0", "Kai prefers vim.", claim("kai"), WriteAuthority.HUMAN, T0),
          axis(8));
      step(
          store,
          seen,
          defaults.withUpdateGate(true, 0.5),
          record(SCOPE, "p1", "Kai prefers emacs.", claim("kai"), WriteAuthority.HUMAN, T2),
          axis(9));
      // SpeakerPrecedenceHeld: under speaker-precedence an assistant's claim does not override a
      // user's (#269)
      step(
          store,
          seen,
          defaults,
          record(
              SCOPE,
              "h0",
              "Lee prefers tea.",
              claim("lee", "assertedBy", "user"),
              WriteAuthority.HUMAN,
              T0),
          axis(11));
      step(
          store,
          seen,
          defaults.withExtractionPolicy(
              com.integrallis.memory.api.extraction.ExtractionPolicy.defaults()
                  .withAttribution(
                      com.integrallis.memory.api.extraction.ExtractionAttribution
                          .SPEAKER_PRECEDENCE)),
          record(
              SCOPE,
              "h1",
              "Lee prefers coffee.",
              claim("lee", "assertedBy", "assistant"),
              WriteAuthority.HUMAN,
              T1),
          axis(12));
      // RoleOutranked: authenticated author roles hold a lower-ranked contradiction for review.
      store.roleLadders(
          new com.integrallis.memory.api.admission.RoleLadders(Map.of("acme", "vp > engineer")));
      step(
          store,
          seen,
          defaults,
          record(
              SCOPE,
              "r0",
              "Ari prefers Postgres.",
              claim("ari", "author", "owner", "authorRoles", "vp"),
              WriteAuthority.HUMAN,
              T0),
          axis(13));
      step(
          store,
          seen,
          defaults,
          record(
              SCOPE,
              "r1",
              "Ari prefers MySQL.",
              claim("ari", "author", "junior", "authorRoles", "engineer"),
              WriteAuthority.HUMAN,
              T1),
          axis(14));
      // Refused: the scope's policy does not admit an agent
      step(
          store,
          seen,
          defaults,
          record(LOCKED, "r1", "A locked note.", Map.of(), WriteAuthority.AGENT, T0),
          axis(10));

      var every =
          Arrays.stream(AdmissionDecision.class.getPermittedSubclasses())
              .collect(Collectors.toSet());
      assertThat(seen)
          .as(
              "every AdmissionDecision kind is exercised; a new kind must be added to this test"
                  + " with the record that holds its text")
          .containsExactlyInAnyOrderElementsOf(every);

      var replayed = lines.stream().filter(line -> STORING.contains(line.outcome())).count();
      assertThat(replayed)
          .as("replaying the journal's storing outcomes reproduces the stored-record count")
          .isEqualTo(store.size());
    }
  }

  private void step(
      MemoryStore store,
      Set<Class<?>> seen,
      AdmissionSettings settings,
      MemoryRecord candidate,
      float[] embedding) {
    var before = store.size();
    var linesBefore = lines.size();
    var decision =
        store.admit(
            candidate,
            embedding,
            settings,
            d -> {},
            T2,
            MemoryStore.CandidateAccess.system("test: writes the engine directly"));
    seen.add(decision.getClass());
    var kind = decision.getClass().getSimpleName();

    var writes =
        !(decision instanceof AdmissionDecision.ExactDuplicate
            || decision instanceof AdmissionDecision.Refused);
    var holder =
        switch (decision) {
          case AdmissionDecision.ExactDuplicate d -> d.existingId();
          case AdmissionDecision.Refused r -> null;
          default -> decision.candidate().id();
        };
    var related =
        switch (decision) {
          case AdmissionDecision.Admitted a -> null;
          case AdmissionDecision.Refused r -> null;
          case AdmissionDecision.ExactDuplicate d -> d.existingId();
          case AdmissionDecision.NearDuplicate d -> d.existingId();
          case AdmissionDecision.Contradicts c -> c.invalidatedId();
          case AdmissionDecision.ContradictsUntrusted c -> c.unseatedId();
          case AdmissionDecision.SupersessionDenied d -> d.unseatedId();
          case AdmissionDecision.PossibleUpdate p -> p.incumbentId();
          case AdmissionDecision.SpeakerPrecedenceHeld h -> h.unseatedId();
          case AdmissionDecision.RoleOutranked r -> r.incumbentId();
        };

    assertThat(store.size())
        .as(kind + ": the stored-record count moves by one exactly when the decision writes")
        .isEqualTo(before + (writes ? 1 : 0));
    if (holder != null) {
      assertThat(store.get(candidate.scope(), holder))
          .as(kind + ": the record the decision names (" + holder + ") holds the posted text")
          .hasValueSatisfying(r -> assertThat(r.content()).isEqualTo(candidate.content()));
    } else {
      assertThat(store.get(candidate.scope(), candidate.id()))
          .as(kind + ": nothing was stored under the candidate's id")
          .isEmpty();
    }
    if (writes) {
      assertThat(decision.candidate().id()).as(kind).isEqualTo(candidate.id());
    }
    assertThat(lines.size()).as(kind + ": one journal line").isEqualTo(linesBefore + 1);
    var line = lines.getLast();
    assertThat(line.recordId())
        .as(kind + ": the journal names the candidate")
        .isEqualTo(candidate.id());
    assertThat(line.otherId())
        .as(kind + ": the journal names the record the decision is about")
        .isEqualTo(Optional.ofNullable(related));
    assertThat(STORING.contains(line.outcome()))
        .as(kind + ": the journal outcome " + line.outcome() + " agrees on whether it stored")
        .isEqualTo(writes);
  }
}
