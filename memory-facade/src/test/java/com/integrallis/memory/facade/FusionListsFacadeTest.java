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
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.TemporalValidity;
import com.integrallis.memory.core.retrieval.RecallTrace;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The temporal window (#68) and the entity boost (#71) reached the way an application reaches them:
 * {@link Memory#builder()} with the switch in its {@link RetrievalSettings}, and recall through the
 * facade, with and without a {@link RecallTrace} (#71's {@code explain}).
 */
class FusionListsFacadeTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Principal DANA = Principal.user("dana", "acme");
  private static final Instant RECORDED = Instant.parse("2026-04-01T00:00:00Z");
  private static final String NEAR = "Cooked lasagna with Priya";
  private static final String MARCH = "Cooked risotto with Marco";
  private static final String QUESTION = "What did Marco and I cook in March 2026?";

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return switch (text) {
            case NEAR, QUESTION -> new float[] {1, 0, 0};
            case MARCH -> new float[] {0.8f, 0.6f, 0};
            default -> new float[] {0, 0, 1};
          };
        }

        @Override
        public int dimension() {
          return 3;
        }
      };

  private static Memory seeded(RetrievalSettings settings) {
    var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .retrieval(settings.semanticOnly().withoutRecency())
            .build();
    memory.remember(
        DANA,
        MemoryRecord.create("near", SCOPE, "episodic", NEAR, Map.of("authority", "HUMAN"), RECORDED)
            .withValidity(
                TemporalValidity.startingAt(Instant.parse("2026-01-10T19:00:00Z"), RECORDED)));
    memory.remember(
        DANA,
        MemoryRecord.create(
                "march",
                SCOPE,
                "episodic",
                MARCH,
                Map.of("authority", "HUMAN", "entities", "Marco"),
                RECORDED)
            .withValidity(
                TemporalValidity.startingAt(Instant.parse("2026-03-14T19:00:00Z"), RECORDED)));
    return memory;
  }

  private static List<String> ids(Memory memory) {
    return memory.recall(DANA, SCOPE, QUESTION, 2, MemoryFilter.any(), false).stream()
        .map(MemoryRecord::id)
        .toList();
  }

  @Test
  void eachSwitchOnTheBuilderChangesWhichMemoryLeads() {
    try (var off = seeded(RetrievalSettings.defaults());
        var temporal = seeded(RetrievalSettings.defaults().withTemporalWindow(true));
        var entity = seeded(RetrievalSettings.defaults().withEntityBoost(true))) {
      assertThat(ids(off)).containsExactly("near", "march");
      assertThat(ids(temporal)).containsExactly("march", "near");
      assertThat(ids(entity)).containsExactly("march", "near");
    }
  }

  @Test
  void aTracedRecallReturnsTheSameAndExplainsEachSignal() {
    try (var memory =
        seeded(RetrievalSettings.defaults().withTemporalWindow(true).withEntityBoost(true))) {
      var trace = new RecallTrace();
      var traced =
          memory.recall(DANA, SCOPE, QUESTION, 2, MemoryFilter.any(), false, trace).stream()
              .map(MemoryRecord::id)
              .toList();
      assertThat(traced).isEqualTo(ids(memory));
      assertThat(trace.explain("march").keySet())
          .containsExactly("semantic", "temporalWindow", "entity", "fusion");
      assertThat(trace.explain("near").keySet()).containsExactly("semantic", "fusion");
      assertThat(trace.window().map(Object::toString))
          .contains("2026-03-01T00:00:00Z/2026-04-01T00:00:00Z");
    }
  }

  /**
   * Under agent-private isolation another agent's private memory naming Marco is not counted: the
   * coder's own memory naming Marco scores the boost of an entity on one memory, 0.5, not the 0.5 /
   * 1.001 two memories would give, so the score does not reveal that the private memory exists.
   */
  @Test
  void anotherAgentsPrivateMemoryDoesNotCountTowardAnEntitysSpread() {
    var team = MemoryScope.of("acme", "team");
    var planner = Principal.agent("planner", "acme", "team");
    var coder = Principal.agent("coder", "acme", "team");
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .retrieval(
                RetrievalSettings.defaults().semanticOnly().withoutRecency().withEntityBoost(true))
            .build()) {
      memory
          .secured()
          .isolation(
              new com.integrallis.memory.api.security.IsolationPolicy(
                  false, false, true, List.of()));
      memory.remember(
          planner,
          MemoryRecord.create(
              "private",
              team.withAgent("planner"),
              "semantic",
              NEAR,
              Map.of("authority", "AGENT", "entities", "Marco"),
              RECORDED));
      memory.remember(
          coder,
          MemoryRecord.create(
              "own",
              team.withAgent("coder"),
              "semantic",
              MARCH,
              Map.of("authority", "AGENT", "entities", "Marco"),
              RECORDED));
      var trace = new RecallTrace();
      var served =
          memory.recall(
              coder, team.withAgent("coder"), QUESTION, 2, MemoryFilter.any(), false, trace);
      assertThat(served).extracting(MemoryRecord::id).containsExactly("own");
      assertThat(trace.explain("own").get("entity").score()).isEqualTo(0.5);
      assertThat(trace.explain("private")).isEmpty();
    }
  }

  /**
   * A grant's cap bounds what both further channels read, as it bounds what recall serves: the
   * planner grants the coder one record, so of the planner's two March memories naming Marco only
   * one takes a place in the window's ranking, and only one counts toward Marco's spread (n = 2
   * with the coder's own memory, not 3).
   */
  @Test
  void aGrantsCapBoundsWhatTheWindowAndTheEntityChannelsCount() {
    var team = MemoryScope.of("acme", "team");
    var planner = Principal.agent("planner", "acme", "team");
    var coder = Principal.agent("coder", "acme", "team");
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .retrieval(
                RetrievalSettings.defaults()
                    .semanticOnly()
                    .withoutRecency()
                    .withTemporalWindow(true)
                    .withEntityBoost(true))
            .build()) {
      memory
          .secured()
          .isolation(
              new com.integrallis.memory.api.security.IsolationPolicy(
                  false,
                  false,
                  true,
                  List.of(
                      new com.integrallis.memory.api.security.AgentGrant("coder", "planner", 1))));
      for (var id : List.of("granted-1", "granted-2")) {
        memory.remember(
            planner,
            MemoryRecord.create(
                    id,
                    team.withAgent("planner"),
                    "episodic",
                    MARCH + " " + id,
                    Map.of("authority", "AGENT", "entities", "Marco"),
                    RECORDED)
                .withValidity(
                    TemporalValidity.startingAt(Instant.parse("2026-03-10T19:00:00Z"), RECORDED)));
      }
      memory.remember(
          coder,
          MemoryRecord.create(
                  "own",
                  team.withAgent("coder"),
                  "episodic",
                  MARCH,
                  Map.of("authority", "AGENT", "entities", "Marco"),
                  RECORDED)
              .withValidity(
                  TemporalValidity.startingAt(Instant.parse("2026-03-14T19:00:00Z"), RECORDED)));
      var trace = new RecallTrace();
      memory.recall(coder, team.withAgent("coder"), QUESTION, 3, MemoryFilter.any(), false, trace);
      var windowed =
          List.of("granted-1", "granted-2").stream()
              .filter(id -> trace.explain(id).containsKey("temporalWindow"))
              .count();
      assertThat(windowed).as("granted records in the window's ranking").isEqualTo(1);
      assertThat(trace.explain("own").get("entity").score())
          .as("Marco on 2 countable memories")
          .isEqualTo((double) (float) (0.5 / 1.001));
    }
  }
}
