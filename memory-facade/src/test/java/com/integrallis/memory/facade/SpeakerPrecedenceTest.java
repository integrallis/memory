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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.extraction.ExtractionAttribution;
import com.integrallis.memory.api.extraction.ExtractionPolicy;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.WorkingMemorySessions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * #269 {@code attribution=speaker-precedence}, through the facade. {@code assertedBy} is engine
 * provenance (owner decision 2026-12-08): the engine stamps it from a session turn's role on
 * promotion and as {@code document} on the document path, and a caller may never state it.
 *
 * <ul>
 *   <li>Under {@code speaker-precedence} an assistant-asserted claim never overrides a
 *       user-asserted claim: it is written beside it, the user's claim stays current, and the
 *       contradiction goes to review. No trust level changes.
 *   <li>Under {@code record} and {@code off} the same pair supersedes as before; a user claim
 *       supersedes an assistant claim in every mode.
 *   <li>A speaker that is neither ({@code document}, {@code unknown}, none) neither gains
 *       precedence over a user claim nor is blocked by it.
 *   <li>A user claim the assistant echoed is the user's; a user restating a claim stored as the
 *       assistant's makes it the user's.
 *   <li>A caller-written {@code assertedBy}, on any caller path, is refused and never stored.
 * </ul>
 */
class SpeakerPrecedenceTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-04-02T00:00:00Z");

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

  /** A clock each step moves on by a minute, so later statements are later in valid time too. */
  private static final class Ticking extends Clock {
    private final AtomicReference<Instant> now = new AtomicReference<>(NOW);

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now.get();
    }

    Instant tick() {
      return now.updateAndGet(t -> t.plusSeconds(60));
    }
  }

  private final Ticking clock = new Ticking();

  private Memory memory(ExtractionAttribution attribution) {
    var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .admission(
                AdmissionSettings.defaults()
                    .withExtractionPolicy(ExtractionPolicy.defaults().withAttribution(attribution)))
            .build();
    memory.engine().reviewQueue(true);
    return memory;
  }

  private static String text(String employer) {
    return "Jordan works at " + employer + ".";
  }

  /**
   * One session in which {@code roles} each say that Jordan works at {@code employer}, extracted as
   * one claim naming every one of those turns, and promoted.
   */
  private MemoryRecord said(Memory memory, String employer, MemoryMessage.Role... roles) {
    var session = JORDAN.withSession("s-" + UUID.randomUUID());
    var turns = new java.util.ArrayList<MemoryMessage>();
    for (var role : roles) {
      var turn = MemoryMessage.of(role, text(employer), clock.tick());
      memory.append(SELF, session, turn);
      turns.add(turn);
    }
    memory.extract(
        SELF,
        session,
        (messages, now) ->
            List.of(
                new ExtractedMemory(
                    "semantic",
                    text(employer),
                    List.of(),
                    List.of(),
                    Optional.empty(),
                    turns.stream().map(MemoryMessage::turnId).toList(),
                    Optional.of(
                        FactExtractor.Fact.single(
                            "jordan", "employer", employer, text(employer))))));
    clock.tick();
    memory.promote(SELF, session);
    return stored(memory, employer);
  }

  private MemoryRecord user(Memory memory, String employer) {
    return said(memory, employer, MemoryMessage.Role.USER);
  }

  private MemoryRecord assistant(Memory memory, String employer) {
    return said(memory, employer, MemoryMessage.Role.ASSISTANT);
  }

  private static Map<String, String> claim(String employer) {
    var metadata = new HashMap<String, String>();
    metadata.put("subject", "jordan");
    metadata.put("predicate", "employer");
    metadata.put("object", employer);
    metadata.put("authority", "AGENT");
    return metadata;
  }

  /** The current record saying Jordan works at {@code employer}, or the latest one. */
  private static MemoryRecord stored(Memory memory, String employer) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> r.content().equals(text(employer)))
        .max(
            java.util.Comparator.comparing((MemoryRecord r) -> r.validity().isOpenValidity())
                .thenComparing(r -> r.validity().recordedAt()))
        .orElseThrow(() -> new AssertionError("nothing says " + text(employer)));
  }

  private static boolean current(Memory memory, String employer) {
    return stored(memory, employer).validity().isOpenValidity();
  }

  private static List<ReviewItem> open(Memory memory) {
    return memory.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN);
  }

  @Test
  void anAssistantClaimDoesNotOverrideAUserClaimAndGoesToReview() {
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      var users = user(memory, "Acme");
      var assistants = assistant(memory, "Globex");

      assertThat(users.metadata()).containsEntry("assertedBy", "user");
      assertThat(assistants.metadata()).containsEntry("assertedBy", "assistant");
      assertThat(current(memory, "Acme")).isTrue();
      assertThat(current(memory, "Globex")).isTrue();
      assertThat(open(memory))
          .singleElement()
          .satisfies(
              item -> {
                assertThat(item.candidateId()).isEqualTo(assistants.id());
                assertThat(item.incumbentId()).contains(users.id());
                assertThat(item.evidence()).contains("assistant").contains("user");
              });
      // No trust level changed: neither claim states one.
      assertThat(stored(memory, "Acme").metadata()).doesNotContainKey("trust");
      assertThat(stored(memory, "Globex").metadata()).doesNotContainKey("trust");
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = ExtractionAttribution.class,
      names = {"OFF", "RECORD"})
  void withoutSpeakerPrecedenceTheAssistantClaimSupersedesAsBefore(
      ExtractionAttribution attribution) {
    try (var memory = memory(attribution)) {
      user(memory, "Acme");
      assistant(memory, "Globex");

      assertThat(current(memory, "Acme")).isFalse();
      assertThat(current(memory, "Globex")).isTrue();
      assertThat(open(memory)).isEmpty();
    }
  }

  @ParameterizedTest
  @EnumSource(ExtractionAttribution.class)
  void aUserClaimSupersedesAnAssistantClaimInEveryMode(ExtractionAttribution attribution) {
    try (var memory = memory(attribution)) {
      assistant(memory, "Globex");
      user(memory, "Acme");

      assertThat(current(memory, "Globex")).isFalse();
      assertThat(current(memory, "Acme")).isTrue();
      assertThat(open(memory)).isEmpty();
    }
  }

  @Test
  void aSpeakerThatIsNeitherIsNotBlockedAndGainsNoPrecedence() {
    // unknown: named turns with no user among them and two speakers.
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      user(memory, "Acme");
      var unknown = said(memory, "Globex", MemoryMessage.Role.ASSISTANT, MemoryMessage.Role.TOOL);
      assertThat(unknown.metadata()).containsEntry("assertedBy", "unknown");
      assertThat(current(memory, "Acme")).as("unknown over user").isFalse();
      user(memory, "Initech");
      assertThat(current(memory, "Globex")).as("user over unknown").isFalse();
      assertThat(open(memory)).isEmpty();
    }
    // document: the document path's extracted fact.
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      user(memory, "Acme");
      memory.rememberExtracted(
          SELF,
          MemoryRecord.create(
              "doc", JORDAN, "semantic", text("Globex"), claim("Globex"), clock.tick()));
      assertThat(stored(memory, "Globex").metadata()).containsEntry("assertedBy", "document");
      assertThat(current(memory, "Acme")).as("document over user").isFalse();
      user(memory, "Initech");
      assertThat(current(memory, "Globex")).as("user over document").isFalse();
      assertThat(open(memory)).isEmpty();
    }
    // none: a caller's own write, which states no speaker and so gains no precedence.
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      memory.remember(
          SELF,
          MemoryRecord.create(
              "plain", JORDAN, "semantic", text("Acme"), claim("Acme"), clock.tick()));
      assistant(memory, "Globex");
      assertThat(current(memory, "Acme")).as("assistant over no speaker").isFalse();
      assertThat(open(memory)).isEmpty();
    }
  }

  /**
   * A user's claim the assistant echoes in the same session: each turn's claim is extracted on its
   * own, under one id, and #72 merges the echo into the user's claim as support. The merge keeps it
   * the user's, so a later contradicting assistant claim is held against it.
   */
  @Test
  void aUserClaimTheAssistantEchoedStaysTheUsersAndHoldsAgainstTheAssistant() {
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      var session = JORDAN.withSession("s-echo");
      var user = MemoryMessage.user(text("Initech"), clock.tick());
      var echo = MemoryMessage.assistant(text("Initech"), clock.tick());
      memory.append(SELF, session, user);
      memory.append(SELF, session, echo);
      memory.extract(
          SELF,
          session,
          (messages, now) -> List.of(claimFrom("Initech", user), claimFrom("Initech", echo)));
      clock.tick();
      memory.promote(SELF, session);
      assertThat(stored(memory, "Initech").metadata()).containsEntry("assertedBy", "user");

      assistant(memory, "Globex");

      assertThat(current(memory, "Initech")).isTrue();
      assertThat(open(memory)).hasSize(1);
    }
  }

  /**
   * One claim the extractor sources from a user's question and the assistant's answer is not the
   * user's (review of #672): the user asked, the assistant asserted. Co-sourced from mixed turns in
   * one extraction it is {@code unknown}, which gains no precedence: a later assistant claim
   * supersedes it.
   */
  @Test
  void aClaimSourcedFromAUsersQuestionAndTheAssistantsAnswerIsNotTheUsers() {
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      var session = JORDAN.withSession("s-qa");
      var question = MemoryMessage.user("Where does Jordan work?", clock.tick());
      var answer = MemoryMessage.assistant(text("Initech"), clock.tick());
      memory.append(SELF, session, question);
      memory.append(SELF, session, answer);
      memory.extract(
          SELF,
          session,
          (messages, now) ->
              List.of(
                  new ExtractedMemory(
                      "semantic",
                      text("Initech"),
                      List.of(),
                      List.of(),
                      Optional.empty(),
                      List.of(question.turnId(), answer.turnId()),
                      Optional.of(
                          FactExtractor.Fact.single(
                              "jordan", "employer", "Initech", text("Initech"))))));
      clock.tick();
      memory.promote(SELF, session);
      assertThat(stored(memory, "Initech").metadata()).containsEntry("assertedBy", "unknown");

      assistant(memory, "Globex");

      assertThat(current(memory, "Initech")).isFalse();
      assertThat(open(memory)).isEmpty();
    }
  }

  /**
   * An extractor naming turn ids the pass did not offer (review of #672): its memory falls back to
   * every offered turn as its source, but no speaker can be said to have stated it, so it is {@code
   * unknown} even when every offered turn is the user's.
   */
  @Test
  void aMemoryNamingOnlyTurnsThePassDidNotOfferIsUnknown() {
    for (var roles :
        List.of(
            List.of(MemoryMessage.Role.USER, MemoryMessage.Role.ASSISTANT),
            List.of(MemoryMessage.Role.USER))) {
      try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
        var session = JORDAN.withSession("s-bogus");
        for (var role : roles) {
          memory.append(SELF, session, MemoryMessage.of(role, "Hi there.", clock.tick()));
        }
        memory.extract(
            SELF,
            session,
            (messages, now) ->
                List.of(
                    new ExtractedMemory(
                        "semantic",
                        text("Globex"),
                        List.of(),
                        List.of(),
                        Optional.empty(),
                        List.of("no-such-turn"),
                        Optional.of(
                            FactExtractor.Fact.single(
                                "jordan", "employer", "Globex", text("Globex"))))));
        clock.tick();
        memory.promote(SELF, session);
        assertThat(stored(memory, "Globex").metadata())
            .as("offered %s", roles)
            .containsEntry("assertedBy", "unknown");
      }
    }
  }

  /**
   * A user's correction after a held assistant claim (review of #672): user Acme, then the
   * assistant's Globex (held beside it), then the user's Initech. The user's claim closes the
   * user's earlier claim and the held assistant claim, and the held claim's review item is
   * withdrawn, so one value holds; with the review queue on or off.
   */
  @Test
  void aUsersCorrectionAfterAHeldAssistantClaimLeavesOnlyTheCorrectionCurrent() {
    for (var queue : new boolean[] {true, false}) {
      try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
        memory.engine().reviewQueue(queue);
        user(memory, "Acme");
        assistant(memory, "Globex");
        user(memory, "Initech");

        assertThat(current(memory, "Acme")).as("queue %s: Acme", queue).isFalse();
        assertThat(current(memory, "Globex")).as("queue %s: Globex", queue).isFalse();
        assertThat(current(memory, "Initech")).as("queue %s: Initech", queue).isTrue();
        assertThat(open(memory)).as("queue %s: open items", queue).isEmpty();
      }
    }
  }

  /**
   * The readings a user's correction closes beside the incumbent reach the derived-source cascade
   * (#267) as the incumbent does (review of #672). One derived memory cites the user's earlier
   * claim, one the held assistant claim; one of the two is the incumbent adjudication picks and the
   * other is closed beside it. After the correction both derived memories are in the same state
   * under the policy in force: flagged, or retired, or (off) left as they were.
   */
  @ParameterizedTest
  @EnumSource(com.integrallis.memory.api.model.DerivedSourcePolicy.class)
  void derivedMemoriesOfEveryReadingTheCorrectionClosesAreHandledAlike(
      com.integrallis.memory.api.model.DerivedSourcePolicy policy) {
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      memory.engine().derivedSourcePolicy(policy);
      var acme = user(memory, "Acme");
      var globex = assistant(memory, "Globex");
      var fromAcme = derivedFrom(memory, "fromAcme", acme);
      var fromGlobex = derivedFrom(memory, "fromGlobex", globex);

      user(memory, "Initech");
      assertThat(current(memory, "Acme")).isFalse();
      assertThat(current(memory, "Globex")).isFalse();

      var a = memory.engine().get(JORDAN, fromAcme).orElseThrow();
      var g = memory.engine().get(JORDAN, fromGlobex).orElseThrow();
      assertThat(isCurrentRecord(g)).as("%s: current", policy).isEqualTo(isCurrentRecord(a));
      assertThat(g.metadata().containsKey("staleSource"))
          .as("%s: flagged", policy)
          .isEqualTo(a.metadata().containsKey("staleSource"));
      if (policy != com.integrallis.memory.api.model.DerivedSourcePolicy.OFF) {
        assertThat(isCurrentRecord(a) && !a.metadata().containsKey("staleSource"))
            .as("%s: the cascade reached the incumbent's derived memory", policy)
            .isFalse();
      }
    }
  }

  private static boolean isCurrentRecord(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  /** A note derived from {@code source} alone, as a caller's derivation states it. */
  private String derivedFrom(Memory memory, String id, MemoryRecord source) {
    memory.remember(
        SELF,
        MemoryRecord.create(
            id,
            JORDAN,
            "semantic",
            "A note about " + source.content(),
            Map.of(
                "authority",
                "AGENT",
                com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY,
                source.id()),
            clock.tick()));
    return id;
  }

  /** The same three statements under {@code record}: each supersedes the one before, as always. */
  @Test
  void underRecordEachStatementSupersedesTheOneBefore() {
    try (var memory = memory(ExtractionAttribution.RECORD)) {
      user(memory, "Acme");
      assistant(memory, "Globex");
      user(memory, "Initech");

      assertThat(current(memory, "Acme")).isFalse();
      assertThat(current(memory, "Globex")).isFalse();
      assertThat(current(memory, "Initech")).isTrue();
    }
  }

  /**
   * The document path and a plain write of the same text are held to one admission pass (review of
   * #672): the same PII handling and its note, and each secret counted once.
   */
  @Test
  void rememberExtractedAdmitsAsRememberDoesWithOnlyTheSpeakerAdded() {
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      var pii = "Jordan's email is jordan.smith@example.com and phone 415-555-0132.";
      var secret = "Jordan's key is " + SecretRedactionFacadeTest.AWS_KEY + ".";
      var before = memory.secured().secretsRedacted();
      memory.remember(
          SELF, MemoryRecord.create("plain", JORDAN, "semantic", pii, claim("A"), clock.tick()));
      memory.remember(
          SELF,
          MemoryRecord.create("plainKey", JORDAN, "semantic", secret, claim("C"), clock.tick()));
      var plainSecrets = memory.secured().secretsRedacted() - before;
      memory.rememberExtracted(
          SELF, MemoryRecord.create("fact", JORDAN, "semantic", pii, claim("B"), clock.tick()));
      memory.rememberExtracted(
          SELF,
          MemoryRecord.create("factKey", JORDAN, "semantic", secret, claim("D"), clock.tick()));
      var factSecrets = memory.secured().secretsRedacted() - before - plainSecrets;

      var plain = memory.engine().get(JORDAN, "plain").orElseThrow();
      var fact = memory.engine().get(JORDAN, "fact").orElseThrow();
      assertThat(fact.content()).isEqualTo(plain.content());
      assertThat(fact.access().sensitivity()).isEqualTo(plain.access().sensitivity());
      var note = com.integrallis.memory.security.SecuredMemoryStore.PII_SENSITIVITY_METADATA_KEY;
      assertThat(fact.metadata().get(note)).isEqualTo(plain.metadata().get(note));
      assertThat(fact.metadata()).containsEntry("assertedBy", "document");
      assertThat(factSecrets).as("each secret counted once").isEqualTo(plainSecrets).isPositive();
      assertThat(memory.engine().get(JORDAN, "factKey").orElseThrow().content())
          .isEqualTo(memory.engine().get(JORDAN, "plainKey").orElseThrow().content());
    }
  }

  /**
   * A whole-session save is a caller's write (review of #672): it may not introduce or change the
   * speaker extraction stages. A staged memory saved with {@code wm.extractedSpeaker} is refused; a
   * session read and saved back unchanged keeps what extraction staged.
   */
  @Test
  void aSavedSessionCannotStateTheSpeakerExtractionStages() {
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      var session = JORDAN.withSession("s-forge");
      memory.append(SELF, session, MemoryMessage.assistant("Hello.", clock.tick()));
      var forged = new HashMap<>(claim("Acme"));
      forged.put(WorkingMemorySessions.EXTRACTED_SPEAKER, "user");
      var held = memory.sessions().get(session, clock.instant()).orElseThrow();
      var record = MemoryRecord.create("forged", session, "semantic", text("Acme"), forged, NOW);
      assertThatThrownBy(() -> memory.sessions().save(held.stage(record)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(WorkingMemorySessions.EXTRACTED_SPEAKER);
      assertThatThrownBy(
              () -> memory.sessions().update(session, clock.instant(), wm -> wm.stage(record)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(WorkingMemorySessions.EXTRACTED_SPEAKER);
      memory.promote(SELF, session);
      assertThat(memory.engine().records(JORDAN))
          .noneMatch(r -> "user".equals(r.metadata().get("assertedBy")));

      // Read and saved back unchanged: what extraction staged is kept, speaker and all.
      var real = JORDAN.withSession("s-roundtrip");
      var turn = MemoryMessage.user(text("Initech"), clock.tick());
      memory.append(SELF, real, turn);
      memory.extract(SELF, real, (messages, now) -> List.of(claimFrom("Initech", turn)));
      memory.sessions().save(memory.sessions().get(real, clock.instant()).orElseThrow());
      clock.tick();
      memory.promote(SELF, real);
      assertThat(stored(memory, "Initech").metadata()).containsEntry("assertedBy", "user");
    }
  }

  /**
   * A save may hand back what extraction staged only exactly as staged: the same id with another
   * speaker is refused, as is the same id with other words under the extracted speaker.
   */
  @Test
  void aSaveMayNotChangeTheSpeakerOrTheWordsOfAMemoryExtractionStaged() {
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      var session = JORDAN.withSession("s-change");
      var turn = MemoryMessage.assistant(text("Globex"), clock.tick());
      memory.append(SELF, session, turn);
      memory.extract(SELF, session, (messages, now) -> List.of(claimFrom("Globex", turn)));
      var held = memory.sessions().get(session, clock.instant()).orElseThrow();
      var staged = held.staged().getFirst();
      assertThat(staged.metadata())
          .containsEntry(WorkingMemorySessions.EXTRACTED_SPEAKER, "assistant");

      var asUser = staged.withMetadata(WorkingMemorySessions.EXTRACTED_SPEAKER, "user");
      assertThatThrownBy(() -> memory.sessions().save(replaceStaged(held, asUser)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(WorkingMemorySessions.EXTRACTED_SPEAKER);
      var reworded =
          MemoryRecord.create(
              staged.id(),
              staged.scope(),
              staged.typeId(),
              text("Initech"),
              staged.metadata(),
              staged.validity().validFrom());
      assertThatThrownBy(() -> memory.sessions().save(replaceStaged(held, reworded)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(WorkingMemorySessions.EXTRACTED_SPEAKER);

      clock.tick();
      memory.promote(SELF, session);
      assertThat(stored(memory, "Globex").metadata()).containsEntry("assertedBy", "assistant");
    }
  }

  /** {@code held} with its one staged memory replaced by {@code record}. */
  private static com.integrallis.memory.api.model.WorkingMemory replaceStaged(
      com.integrallis.memory.api.model.WorkingMemory held, MemoryRecord record) {
    return new com.integrallis.memory.api.model.WorkingMemory(
        held.scope(),
        held.messages(),
        held.summary(),
        List.of(record),
        held.data(),
        held.maxTokens(),
        held.ttl(),
        held.createdAt(),
        held.lastAccessedAt());
  }

  /** The engine's stamp on a caller's write may add provenance, never change the caller's words. */
  @Test
  void anEngineStampThatChangesTheTextIsRefused() {
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      var secured =
          com.integrallis.memory.security.SecuredMemoryStore.withDefaults(memory.engine());
      var token = secured.claimEngineToken();
      var record = MemoryRecord.create("w", JORDAN, "semantic", text("Acme"), claim("Acme"), NOW);

      assertThatThrownBy(
              () ->
                  secured.admitStamped(
                      token,
                      SELF,
                      record,
                      r ->
                          MemoryRecord.create(
                              r.id(), r.scope(), r.typeId(), text("Globex"), r.metadata(), NOW),
                      EMBEDDER::embed,
                      AdmissionSettings.defaults(),
                      com.integrallis.memory.api.admission.MemoryGovernor.none(),
                      NOW,
                      null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("may not change");
      assertThat(memory.engine().get(JORDAN, "w")).isEmpty();
    }
  }

  private static ExtractedMemory claimFrom(String employer, MemoryMessage turn) {
    return new ExtractedMemory(
        "semantic",
        text(employer),
        List.of(),
        List.of(),
        Optional.empty(),
        List.of(turn.turnId()),
        Optional.of(FactExtractor.Fact.single("jordan", "employer", employer, text(employer))));
  }

  /** Gap 5 of the #269 rework: the user restating what was stored as the assistant's claim. */
  @Test
  void aUserRestatingAClaimStoredAsTheAssistantsMakesItTheUsers() {
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      assertThat(assistant(memory, "Initech").metadata()).containsEntry("assertedBy", "assistant");

      user(memory, "Initech");

      var current =
          memory.engine().records(JORDAN).stream()
              .filter(r -> r.content().equals(text("Initech")) && r.validity().isOpenValidity())
              .toList();
      assertThat(current)
          .as("one current reading of the claim, now the user's")
          .singleElement()
          .satisfies(r -> assertThat(r.metadata()).containsEntry("assertedBy", "user"));

      assistant(memory, "Globex");
      assertThat(current(memory, "Initech")).isTrue();
      assertThat(open(memory)).hasSize(1);
    }
  }

  /** The other order: the assistant restating the user's claim never makes it the assistant's. */
  @ParameterizedTest
  @EnumSource(
      value = ExtractionAttribution.class,
      names = {"RECORD", "SPEAKER_PRECEDENCE"})
  void anAssistantRestatingAUsersClaimLeavesItTheUsers(ExtractionAttribution attribution) {
    try (var memory = memory(attribution)) {
      user(memory, "Initech");

      assistant(memory, "Initech");

      assertThat(
              memory.engine().records(JORDAN).stream()
                  .filter(r -> r.content().equals(text("Initech")) && r.validity().isOpenValidity())
                  .toList())
          .as("one current reading of the claim, still the user's")
          .singleElement()
          .satisfies(r -> assertThat(r.metadata()).containsEntry("assertedBy", "user"));
    }
  }

  @Test
  void aCallerWrittenSpeakerIsRefusedOnEveryCallerPathAndNeverStored() {
    try (var memory = memory(ExtractionAttribution.SPEAKER_PRECEDENCE)) {
      var forged = claim("Acme");
      forged.put("assertedBy", "user");
      var record = MemoryRecord.create("forged", JORDAN, "semantic", text("Acme"), forged, NOW);

      assertThatThrownBy(() -> memory.remember(SELF, record))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("assertedBy");
      assertThatThrownBy(() -> memory.rememberExtracted(SELF, record))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("assertedBy");

      var session = JORDAN.withSession("s-forged");
      memory.append(SELF, session, MemoryMessage.assistant("Hello.", clock.tick()));
      assertThatThrownBy(
              () -> memory.sessions().stage(session, record, clock.instant(), java.util.Map.of()))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("assertedBy");
      var viaStaging = new HashMap<>(claim("Acme"));
      viaStaging.put(WorkingMemorySessions.EXTRACTED_SPEAKER, "user");
      assertThatThrownBy(
              () ->
                  memory
                      .sessions()
                      .stage(
                          session,
                          MemoryRecord.create(
                              "staged", JORDAN, "semantic", text("Acme"), viaStaging, NOW),
                          clock.instant(),
                          java.util.Map.of()))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(WorkingMemorySessions.EXTRACTED_SPEAKER);

      assertThat(memory.engine().records(JORDAN))
          .as("nothing a caller wrote carries a speaker")
          .noneMatch(r -> r.metadata().containsKey("assertedBy"));

      // So a forged user claim cannot hold against the assistant: there is none to hold.
      memory.remember(
          SELF,
          MemoryRecord.create(
              "plain", JORDAN, "semantic", text("Acme"), claim("Acme"), clock.tick()));
      assistant(memory, "Globex");
      assertThat(current(memory, "Acme")).isFalse();
    }
  }

  /** One memory per turn it names, and one naming no turn, so the pass's speakers are mixed. */
  private List<MemoryRecord> promoted(ExtractionAttribution attribution) {
    try (var memory = memory(attribution)) {
      var session = JORDAN.withSession("s-speakers");
      var user = MemoryMessage.user("I moved to Lisbon.", T0);
      var assistant = MemoryMessage.assistant("Lisbon has good trams.", T0.plusSeconds(1));
      var tool = MemoryMessage.of(MemoryMessage.Role.TOOL, "weather: 21C", T0.plusSeconds(2));
      memory.append(SELF, session, user);
      memory.append(SELF, session, assistant);
      memory.append(SELF, session, tool);
      memory.extract(
          SELF,
          session,
          (messages, now) ->
              List.of(
                  of("User lives in Lisbon.", user),
                  of("Lisbon has good trams.", assistant),
                  of("Lisbon is 21C.", tool),
                  ExtractedMemory.semantic("User likes trams in Lisbon."),
                  // One memory co-sourced from a user turn and an assistant turn: no one speaker.
                  of("User moved to Lisbon.", user, assistant),
                  // Named turns with no user among them, and two speakers: no one speaker.
                  of("Lisbon weather is mild.", assistant, tool)));
      memory.promote(SELF, session);
      return List.of(
          promotedAs(memory, "User lives in Lisbon."),
          promotedAs(memory, "Lisbon has good trams."),
          promotedAs(memory, "Lisbon is 21C."),
          promotedAs(memory, "User likes trams in Lisbon."),
          promotedAs(memory, "User moved to Lisbon."),
          promotedAs(memory, "Lisbon weather is mild."));
    }
  }

  private static ExtractedMemory of(String text, MemoryMessage... turns) {
    return new ExtractedMemory(
        "semantic",
        text,
        List.of(),
        List.of(),
        Optional.empty(),
        Arrays.stream(turns).map(MemoryMessage::turnId).toList());
  }

  private static MemoryRecord promotedAs(Memory memory, String text) {
    return memory.engine().records(JORDAN).stream()
        .filter(r -> r.content().equals(text))
        .findFirst()
        .orElseThrow(() -> new AssertionError("not promoted: " + text));
  }

  @ParameterizedTest
  @EnumSource(
      value = ExtractionAttribution.class,
      names = {"RECORD", "SPEAKER_PRECEDENCE"})
  void aPromotedMemoryCarriesTheSpeakerOfItsTurn(ExtractionAttribution attribution) {
    assertThat(promoted(attribution))
        .extracting(r -> r.metadata().get("assertedBy"))
        .containsExactly("user", "assistant", "tool", "unknown", "unknown", "unknown");
  }

  @Test
  void withAttributionOffAPromotedMemoryCarriesNoSpeaker() {
    assertThat(promoted(ExtractionAttribution.OFF))
        .allSatisfy(r -> assertThat(r.metadata()).doesNotContainKey("assertedBy"));
  }
}
