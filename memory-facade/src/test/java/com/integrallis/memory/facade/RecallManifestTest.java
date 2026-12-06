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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Validation;
import com.integrallis.memory.api.provenance.Validator;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RecallManifest;
import com.integrallis.memory.api.security.AgentGrant;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * #519: every recall through {@link Memory#recallWithManifest} says what it served and why each
 * other candidate it retrieved was left out, naming no record the caller may not read.
 */
class RecallManifestTest {

  private static final String TENANT = "acme";
  private static final MemoryScope JORDAN = MemoryScope.of(TENANT, "jordan");
  private static final MemoryScope PLANNER_SCOPE = JORDAN.withAgent("planner");
  private static final Principal USER = Principal.user("jordan", TENANT);
  private static final Principal PLANNER = Principal.agent("planner", TENANT, "jordan");
  private static final Principal CODER = Principal.agent("coder", TENANT, "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  static final String QUERY = "When does the release ship?";
  static final String FRIDAY = "Jordan: the release ships Friday.";
  static final String NOTES = "Jordan: the release notes are drafted.";
  static final String SECRET = "Planner: the release slips to Monday.";
  static final String OWNER_DANA = "Jordan: the release owner is Dana.";
  static final String OWNER_SAM = "Jordan: the release owner is Sam.";

  static final Embedder EMBEDDER =
      new Embedder() {
        private final Map<String, float[]> vectors =
            Map.of(
                QUERY, new float[] {1, 0, 0, 0},
                FRIDAY, new float[] {1, 0, 0, 0},
                SECRET, new float[] {1, 0, 0, 0},
                NOTES, new float[] {0.8f, 0.6f, 0, 0},
                OWNER_DANA, new float[] {0.6f, 0.8f, 0, 0},
                OWNER_SAM, new float[] {0.6f, 0.8f, 0, 0});

        @Override
        public float[] embed(String text) {
          var known = vectors.get(text);
          if (known != null) {
            return known.clone();
          }
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  /**
   * Jordan's two notes, a contradiction left standing for review (#84), and one of the planner's
   * that agent privacy hides from the coder.
   */
  static Memory seeded() {
    var memory = Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T1, ZoneOffset.UTC)).build();
    memory.engine().reviewQueue(true);
    memory.remember(USER, note("u-fri", JORDAN, FRIDAY, Map.of()));
    memory.remember(USER, note("u-notes", JORDAN, NOTES, Map.of()));
    memory.remember(
        USER,
        note(
            "r-old",
            JORDAN,
            OWNER_DANA,
            Map.of("subject", "release", "predicate", "owner", "trust", "authoritative")));
    memory.remember(
        USER,
        note(
            "r-new",
            JORDAN,
            OWNER_SAM,
            Map.of("subject", "release", "predicate", "owner", "trust", "untrusted")));
    memory.remember(PLANNER, note("p-secret", PLANNER_SCOPE, SECRET, Map.of()));
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
    return memory;
  }

  static MemoryRecord note(String id, MemoryScope scope, String text, Map<String, String> extra) {
    var metadata = new java.util.HashMap<>(extra);
    metadata.put(
        WriteAuthority.KEY, scope.agentId().isPresent() ? "AGENT" : WriteAuthority.HUMAN.name());
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, text, metadata, T0);
  }

  static Map<String, RecallManifest.Excluded> excludedById(RecallManifest manifest) {
    return manifest.excluded().stream()
        .collect(Collectors.toMap(RecallManifest.Excluded::id, Function.identity()));
  }

  @Test
  void theManifestNamesWhatWasServedAndWhyEachOtherCandidateWasLeftOut() {
    try (var memory = seeded()) {
      assertThat(
              memory
                  .engine()
                  .reviewItems(JORDAN, com.integrallis.memory.api.review.ReviewItem.Status.OPEN))
          .as("the contradiction is held for review")
          .hasSize(1);

      var recalled =
          memory.recallWithManifest(CODER, JORDAN, QUERY, 1, MemoryFilter.any(), false, "");
      var manifest = recalled.manifest();

      assertThat(recalled.records()).extracting(MemoryRecord::id).containsExactly("u-fri");
      assertThat(manifest.admitted()).hasSize(1);
      var admitted = manifest.admitted().getFirst();
      assertThat(admitted.id()).isEqualTo("u-fri");
      assertThat(admitted.typeId()).isEqualTo(MemoryType.SEMANTIC.id());
      assertThat(admitted.owner()).isEmpty();
      assertThat(admitted.recordedAt()).isEqualTo(T0);
      assertThat(admitted.version()).isEqualTo(recalled.records().getFirst().contentHash());
      assertThat(admitted.tokens()).isEqualTo((FRIDAY.length() + 3) / 4);

      var excluded = excludedById(manifest);
      assertThat(excluded.get("u-notes").rule()).isEqualTo(RecallManifest.Rule.BUDGET);
      assertThat(excluded.get("r-new").rule()).isEqualTo(RecallManifest.Rule.LIFECYCLE);
      assertThat(excluded.get("r-new").reason()).contains("review");
      assertThat(manifest.budget()).isEqualTo(1);

      // The planner's private note was a candidate (it matches best). An agent is not told even how
      // many candidates it may not read (owner decision 2026-12-06): that count would let it probe
      // whether other agents hold matching memories.
      assertThat(manifest.unreadable()).isEmpty();
      assertThat(manifest.toString()).doesNotContain("p-secret");
      assertThat(excluded).doesNotContainKey("p-secret");
    }
  }

  @Test
  void aCallerWhoMayReadEverythingCountsNothingUnreadable() {
    try (var memory = seeded()) {
      var manifest =
          memory
              .recallWithManifest(USER, JORDAN, QUERY, 1, MemoryFilter.any(), false, "")
              .manifest();
      assertThat(manifest.unreadable()).hasValue(0);
      var named =
          java.util.stream.Stream.concat(
                  manifest.admitted().stream().map(RecallManifest.Admitted::id),
                  manifest.excluded().stream().map(RecallManifest.Excluded::id))
              .toList();
      assertThat(named).contains("p-secret");
    }
  }

  @Test
  void aUserIsToldHowManyCandidatesItMayNotReadAndAnAgentIsNot() {
    try (var memory = seeded()) {
      // A note an HR service keeps private in Jordan's segment: a candidate Jordan may not read.
      var hr = Principal.service("hr", TENANT, "jordan");
      memory.remember(
          hr,
          MemoryRecord.create(
                  "u-conf",
                  JORDAN,
                  MemoryType.SEMANTIC,
                  "HR: the release bonus is confidential.",
                  Map.of(WriteAuthority.KEY, WriteAuthority.HUMAN.name()),
                  T0)
              .withAccess(com.integrallis.memory.api.security.AccessPolicy.ownedBy("hr")));
      assertThat(memory.engine().get(JORDAN, "u-conf")).as("stored").isPresent();
      // A budget of five: every note is a candidate on the keywords.
      var user =
          memory
              .recallWithManifest(USER, JORDAN, QUERY, 5, MemoryFilter.any(), false, "")
              .manifest();
      assertThat(user.unreadable()).hasValue(1);
      assertThat(user.toString()).doesNotContain("u-conf");

      var agent =
          memory
              .recallWithManifest(CODER, JORDAN, QUERY, 5, MemoryFilter.any(), false, "")
              .manifest();
      assertThat(agent.unreadable()).isEmpty();
    }
  }

  @Test
  void aRecordTheValidatorRefutesIsExcludedAsAConflict() {
    try (var memory = seeded()) {
      memory
          .secured()
          .validator(
              new Validator() {
                @Override
                public String id() {
                  return "release-calendar";
                }

                @Override
                public Validation validate(MemoryRecord record, Instant now) {
                  return record.content().contains("Friday")
                      ? new Validation(Validation.Outcome.REFUTED, "the calendar says Thursday")
                      : new Validation(Validation.Outcome.CONFIRMED, "");
                }
              });
      var recalled =
          memory.recallWithManifest(CODER, JORDAN, QUERY, 2, MemoryFilter.any(), false, "");
      assertThat(recalled.records()).extracting(MemoryRecord::id).doesNotContain("u-fri");
      var excluded = excludedById(recalled.manifest()).get("u-fri");
      assertThat(excluded.rule()).isEqualTo(RecallManifest.Rule.CONFLICT);
      assertThat(excluded.reason()).contains("release-calendar");
    }
  }

  @Test
  void theManifestRecordsTimesPolicyAndAStableRequestHash() {
    try (var memory = seeded()) {
      var first = memory.recallWithManifest(CODER, JORDAN, QUERY, 1, MemoryFilter.any(), true, "");
      var manifest = first.manifest();
      assertThat(manifest.evaluatedAt()).isEqualTo(T1);
      assertThat(manifest.validAt()).isEqualTo(T1);
      assertThat(manifest.knownAt()).isEqualTo(T1);
      assertThat(manifest.erasureEpoch()).isEqualTo(memory.engine().erasureEpoch(JORDAN.segment()));
      assertThat(manifest.policyVersion()).isEqualTo(memory.recallPolicyVersion()).isNotBlank();
      assertThat(manifest.requestHash()).hasSize(64);

      // The same request hashes the same whether or not it touched; another request does not.
      var again =
          memory
              .recallWithManifest(CODER, JORDAN, QUERY, 1, MemoryFilter.any(), false, "")
              .manifest();
      assertThat(again.requestHash()).isEqualTo(manifest.requestHash());
      assertThat(
              memory
                  .recallWithManifest(CODER, JORDAN, QUERY, 2, MemoryFilter.any(), false, "")
                  .manifest()
                  .requestHash())
          .isNotEqualTo(manifest.requestHash());
      assertThat(
              memory
                  .recallWithManifest(USER, JORDAN, QUERY, 1, MemoryFilter.any(), false, "")
                  .manifest()
                  .requestHash())
          .isNotEqualTo(manifest.requestHash());

      var asKnown =
          memory
              .recallWithManifest(
                  CODER, JORDAN, QUERY, 1, MemoryFilter.any().knownAt(T0), false, "")
              .manifest();
      assertThat(asKnown.knownAt()).isEqualTo(T0);
      assertThat(asKnown.requestHash()).isNotEqualTo(manifest.requestHash());

      // The policy version moves with the policy: a grant changes what the coder is served.
      var before = memory.recallPolicyVersion();
      memory
          .secured()
          .isolation(
              new IsolationPolicy(
                  false, false, true, List.of(new AgentGrant("coder", "planner", 10))));
      assertThat(memory.recallPolicyVersion()).isNotEqualTo(before);
    }
  }

  @Test
  void anErasedSegmentLeavesNothingForAManifestToName() {
    try (var memory = seeded()) {
      var before =
          memory
              .recallWithManifest(USER, JORDAN, QUERY, 2, MemoryFilter.any(), false, "")
              .manifest();
      assertThat(before.admitted()).isNotEmpty();

      memory.erase(USER, JORDAN, "DSAR-519");

      var after =
          memory
              .recallWithManifest(USER, JORDAN, QUERY, 2, MemoryFilter.any(), false, "")
              .manifest();
      assertThat(after.admitted()).isEmpty();
      assertThat(after.excluded()).isEmpty();
      assertThat(after.unreadable()).hasValue(0);
      assertThat(after.erasureEpoch()).isGreaterThan(before.erasureEpoch());
    }
  }
}
