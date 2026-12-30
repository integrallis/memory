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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.core.dreaming.Dream;
import com.integrallis.memory.core.dreaming.DreamStages;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #28 on a running server: each built-in dreaming stage is a property, {@code POST
 * /api/v1/dreaming/run} over a fixture built for one stage proposes that stage's change exactly
 * when its switch is on, and {@code /api/v1/config} reports which stages the job runs.
 *
 * <p>One server per switch setting: {@link AllOff} and one subclass per stage. Every subclass runs
 * all four fixtures, so each also shows that the stages it leaves off propose nothing on theirs.
 */
abstract class DreamStagesHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired com.integrallis.memory.facade.Memory memory;

  /** The one stage this server switches on; empty when none is. */
  abstract Optional<String> enabled();

  /** Every stage this server switches on, in run order; one or none unless overridden. */
  List<String> on() {
    return enabled().map(List::of).orElse(List.of());
  }

  private List<String> ran() {
    return on().isEmpty() ? List.of("identity") : on();
  }

  @Test
  void configReportsTheStagesTheJobRuns() throws Exception {
    var config = config();
    assertThat(config.get("dreaming.stages")).isEqualTo(String.join(",", ran()));
    assertThat(config.get("dreaming.dream"))
        .isEqualTo(on().isEmpty() ? "identity (default)" : "configured");
    for (var name : DreamStages.NAMES) {
      assertThat(config.get("dreaming.stage." + name))
          .as(name)
          .isEqualTo(String.valueOf(on().contains(name)));
    }
    assertThat(config.get("dreaming.stagesEvidence"))
        .isEqualTo("proposal applicability measured; reader quality unmeasured");
  }

  @Test
  void duplicateMergeSupersedesTheLaterCopy() throws Exception {
    var user = "u-dup";
    // Same type, same text, different topics: two records, as Compaction.deduplicate sees them.
    store(user, "Jordan prefers email.", "semantic", "chat");
    store(user, "Jordan prefers email.", "semantic", "import");
    expect(user, "duplicate-merge", "SUPERSEDE", "Jordan prefers email.");
  }

  @Test
  void staleInvalidationInvalidatesWhatATurnSaysIsWrong() throws Exception {
    var user = "u-stale";
    store(user, "Jordan works at Initech.", "semantic");
    append(user, "s1", "No, Jordan works at Initech.");
    expect(user, "stale-invalidation", "INVALIDATE", "Jordan works at Initech.");
  }

  @Test
  void verificationBackfillVerifiesWhatATurnConfirms() throws Exception {
    var user = "u-verify";
    store(user, "Jordan drinks tea.", "semantic");
    append(user, "s1", "Yes, Jordan drinks tea.");
    expect(user, "verification-backfill", "VERIFY", "Jordan drinks tea.");
  }

  @Test
  void patternNotesMintANoteForAMemorySeenInTwoSessions() throws Exception {
    var user = "u-pattern";
    store(user, "Jordan runs on Sundays.", "semantic");
    append(user, "s1", "Reminder: Jordan runs on Sundays.");
    append(user, "s2", "As always, Jordan runs on Sundays.");
    expect(user, "pattern-notes", "ADD", "Jordan runs on Sundays.");
  }

  /**
   * The dreaming invariant through REST: accept what a run proposed over a segment exercising every
   * stage, run again over the same inputs, and the run succeeds proposing nothing.
   */
  @Test
  void acceptingThenRunningAgainOverTheSameInputsProposesNothing() throws Exception {
    var user = "u-again";
    store(user, "Jordan prefers aisle seats.", "semantic", "travel");
    store(user, "Jordan prefers aisle seats.", "semantic", "flights");
    store(user, "Jordan works at Globex.", "semantic");
    store(user, "Jordan drinks black coffee.", "semantic");
    store(user, "Jordan swims on Mondays.", "semantic");
    append(user, "s1", "No, Jordan works at Globex.");
    append(user, "s1", "Yes, Jordan drinks black coffee.");
    append(user, "s2", "Reminder: Jordan swims on Mondays.");
    append(user, "s3", "As always, Jordan swims on Mondays.");

    var first = read(post("/api/v1/dreaming/run").param("userId", user));
    assertThat(first.path("changes").asInt()).isEqualTo(on().isEmpty() ? 0 : on().size());
    read(
        post("/api/v1/dreaming/proposals/" + first.path("id").asString() + "/accept")
            .param("userId", user));

    var second = read(post("/api/v1/dreaming/run").param("userId", user));
    assertThat(second.path("changes").asInt()).as("changes proposed after acceptance").isZero();
    assertThat(config().get("dreaming.failures")).isEqualTo("0");
  }

  /**
   * Runs dreaming over the user's segment and checks the stage's change is in the diff when, and
   * only when, the stage is on.
   */
  private void expect(String user, String stage, String op, String content) throws Exception {
    var run = read(post("/api/v1/dreaming/run").param("userId", user));
    var stages = new ArrayList<String>();
    run.path("stages").forEach(node -> stages.add(node.asString()));
    assertThat(stages).containsExactlyElementsOf(ran());
    var diff =
        read(
            get("/api/v1/dreaming/proposals/" + run.path("id").asString() + "/diff")
                .param("userId", user));
    var mine = new ArrayList<JsonNode>();
    diff.path("entries")
        .forEach(
            entry -> {
              if (entry.path("stage").asString().equals(stage)) {
                mine.add(entry);
              }
            });
    if (on().contains(stage)) {
      assertThat(mine).as("the change " + stage + " proposes").isNotEmpty();
      for (var entry : mine) {
        assertThat(entry.path("op").asString()).isEqualTo(op);
        assertThat(entry.path("authority").asString()).isEqualTo("CONSOLIDATION");
        var record = op.equals("ADD") ? entry.path("after") : entry.path("before");
        // A pattern note says that the memory recurs, so it never restates its source verbatim.
        // and names its source, so notes about two sources with the same text are not duplicates.
        if (op.equals("ADD")) {
          assertThat(record.path("content").asString())
              .startsWith("Recurs across 2 sessions (s1,s2) from ")
              .endsWith(": " + content);
        } else {
          assertThat(record.path("content").asString()).isEqualTo(content);
        }
      }
    } else {
      // Off, the stage never ran; and no other single stage makes a change on this fixture.
      assertThat(diff.path("entries")).as("entries with " + stage + " off").isEmpty();
      assertThat(run.path("changes").asInt()).isZero();
    }
  }

  String store(String user, String text, String type) throws Exception {
    return store(user, text, type, "general");
  }

  /** Stores a memory under one topic and answers with its id. */
  String store(String user, String text, String type, String topic) throws Exception {
    var body =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "userId",
                                user,
                                "text",
                                text,
                                "memoryType",
                                type,
                                "authority",
                                "AGENT",
                                "topics",
                                List.of(topic)))))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").path("id").asString();
  }

  void append(String user, String session, String content) throws Exception {
    mvc.perform(
            post("/api/v1/sessions/" + session + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", user, "role", "user", "content", content))))
        .andExpect(status().isCreated());
  }

  JsonNode read(org.springframework.test.web.servlet.RequestBuilder request) throws Exception {
    var body =
        mvc.perform(request)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data");
  }

  private Map<String, String> config() throws Exception {
    var data = read(get("/api/v1/config"));
    var out = new HashMap<String, String>();
    data.propertyNames().forEach(name -> out.put(name, data.path(name).asString()));
    return out;
  }

  // ------------------------------------------------------------------ one server per setting

  @SpringBootTest(properties = {"memory.server.facts.enabled=false"})
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  static class AllOff extends DreamStagesHttpTest {
    @Override
    Optional<String> enabled() {
      return Optional.empty();
    }
  }

  @SpringBootTest(
      properties = {
        "memory.server.facts.enabled=false",
        "memory.server.dreaming.stages.duplicate-merge=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  static class DuplicateMergeOn extends DreamStagesHttpTest {
    @Override
    Optional<String> enabled() {
      return Optional.of("duplicate-merge");
    }

    /**
     * An accepted merge leaves the earliest record as the one current holder of the text, closes
     * the later copy as SUPERSEDED naming it, and leaves nothing for the next run to merge.
     */
    @Test
    void anAcceptedMergeKeepsTheSurvivorAndTheNextRunProposesNoMerge() throws Exception {
      var user = "u-dup-accept";
      var text = "Jordan prefers phone calls.";
      var survivor = store(user, text, "semantic", "chat");
      var duplicate = store(user, text, "semantic", "import");
      assertThat(duplicate).isNotEqualTo(survivor);
      var scope = com.integrallis.memory.api.model.MemoryScope.of("default", user);

      var first = read(post("/api/v1/dreaming/run").param("userId", user));
      assertThat(first.path("changes").asInt()).isEqualTo(1);
      var id = first.path("id").asString();
      var diff = read(get("/api/v1/dreaming/proposals/" + id + "/diff").param("userId", user));
      var entry = diff.path("entries").get(0);
      assertThat(entry.path("op").asString()).isEqualTo("SUPERSEDE");
      assertThat(entry.path("target").asString()).isEqualTo(duplicate);
      assertThat(entry.path("after").path("id").asString()).isEqualTo(survivor);
      read(post("/api/v1/dreaming/proposals/" + id + "/accept").param("userId", user));

      var current =
          memory.engine().records(scope).stream()
              .filter(r -> r.content().equals(text))
              .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
              .map(com.integrallis.memory.api.model.MemoryRecord::id)
              .toList();
      assertThat(current).as("current holders of the text").containsExactly(survivor);
      var closed = memory.engine().get(scope, duplicate).orElseThrow();
      assertThat(closed.validity().isOpenValidity()).isFalse();
      assertThat(closed.validity().invalidations())
          .extracting(com.integrallis.memory.api.temporal.InvalidationClaim::reason)
          .containsExactly(com.integrallis.memory.api.temporal.InvalidationReason.SUPERSEDED);
      assertThat(closed.metadata())
          .containsEntry(com.integrallis.memory.core.MemoryStore.SUPERSEDED_BY_KEY, survivor);

      var second = read(post("/api/v1/dreaming/run").param("userId", user));
      assertThat(second.path("changes").asInt()).as("changes proposed by the second run").isZero();
    }
  }

  @SpringBootTest(
      properties = {
        "memory.server.facts.enabled=false",
        "memory.server.dreaming.stages.stale-invalidation=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  static class StaleInvalidationOn extends DreamStagesHttpTest {
    @Override
    Optional<String> enabled() {
      return Optional.of("stale-invalidation");
    }
  }

  @SpringBootTest(
      properties = {
        "memory.server.facts.enabled=false",
        "memory.server.dreaming.stages.verification-backfill=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  static class VerificationBackfillOn extends DreamStagesHttpTest {
    @Override
    Optional<String> enabled() {
      return Optional.of("verification-backfill");
    }
  }

  @SpringBootTest(
      properties = {
        "memory.server.facts.enabled=false",
        "memory.server.dreaming.stages.pattern-notes=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  static class PatternNotesOn extends DreamStagesHttpTest {
    @Override
    Optional<String> enabled() {
      return Optional.of("pattern-notes");
    }
  }

  @SpringBootTest(
      properties = {
        "memory.server.facts.enabled=false",
        "memory.server.dreaming.stages.duplicate-merge=true",
        "memory.server.dreaming.stages.stale-invalidation=true",
        "memory.server.dreaming.stages.verification-backfill=true",
        "memory.server.dreaming.stages.pattern-notes=true"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  static class AllOn extends DreamStagesHttpTest {
    @Override
    Optional<String> enabled() {
      return Optional.empty();
    }

    @Override
    List<String> on() {
      return DreamStages.NAMES;
    }

    // ---------------------------------------------------------------- review of #452 over REST

    private String runAcceptAndRerun(String user) throws Exception {
      var first = read(post("/api/v1/dreaming/run").param("userId", user));
      var id = first.path("id").asString();
      mvc.perform(post("/api/v1/dreaming/proposals/" + id + "/accept").param("userId", user))
          .andExpect(status().isOk());
      var second = read(post("/api/v1/dreaming/run").param("userId", user));
      assertThat(second.path("changes").asInt()).as("changes after acceptance").isZero();
      return id;
    }

    @Test
    void twoTurnsRetractingOneFactAreAcceptedWholeAndSettle() throws Exception {
      var user = "u-two-retractions";
      store(user, "Jordan works at Hooli.", "semantic");
      append(user, "s1", "No, Jordan works at Hooli.");
      append(user, "s2", "Wrong: Jordan works at Hooli.");
      runAcceptAndRerun(user);
    }

    @Test
    void aRetractedDuplicatePairIsAcceptedWholeAndSettles() throws Exception {
      var user = "u-dup-retracted";
      store(user, "Jordan works at Pied Piper.", "semantic", "work");
      store(user, "Jordan works at Pied Piper.", "semantic", "jobs");
      append(user, "s1", "No, Jordan works at Pied Piper.");
      var first = read(post("/api/v1/dreaming/run").param("userId", user));
      var diff =
          read(
              get("/api/v1/dreaming/proposals/" + first.path("id").asString() + "/diff")
                  .param("userId", user));
      var ops = new ArrayList<String>();
      diff.path("entries").forEach(e -> ops.add(e.path("op").asString()));
      assertThat(ops).containsExactly("INVALIDATE", "INVALIDATE");
      mvc.perform(
              post("/api/v1/dreaming/proposals/" + first.path("id").asString() + "/accept")
                  .param("userId", user))
          .andExpect(status().isOk());
      assertThat(read(post("/api/v1/dreaming/run").param("userId", user)).path("changes").asInt())
          .isZero();
    }

    @Test
    void aFactReassertedAfterItsRetractionStaysOpen() throws Exception {
      var user = "u-reasserted";
      store(user, "Jordan lives in Oslo.", "semantic", "home");
      append(user, "s1", "No, Jordan lives in Oslo.");
      runAcceptAndRerun(user);
      var again = store(user, "Jordan lives in Oslo.", "semantic", "home-2026");
      assertThat(read(post("/api/v1/dreaming/run").param("userId", user)).path("changes").asInt())
          .as("changes after the user re-asserted the fact")
          .isZero();
      var scope = com.integrallis.memory.api.model.MemoryScope.of("default", user);
      assertThat(memory.engine().get(scope, again).orElseThrow().validity().isOpenValidity())
          .isTrue();
    }

    @Test
    void aPatternNoteOfAClaimLeavesItsSourceOpen() throws Exception {
      var user = "u-claim-pattern";
      var body =
          mvc.perform(
                  post("/api/v1/memories")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(
                          json.writeValueAsString(
                              Map.of(
                                  "userId", user,
                                  "text", "Jordan cycles to work.",
                                  "memoryType", "semantic",
                                  "authority", "AGENT",
                                  "subject", "Jordan",
                                  "predicate", "commutes-by",
                                  "object", "bicycle"))))
              .andExpect(status().isCreated())
              .andReturn()
              .getResponse()
              .getContentAsString();
      var source = json.readTree(body).path("data").path("id").asString();
      append(user, "s1", "Reminder: Jordan cycles to work.");
      append(user, "s2", "Again, Jordan cycles to work.");
      runAcceptAndRerun(user);
      var scope = com.integrallis.memory.api.model.MemoryScope.of("default", user);
      assertThat(memory.engine().get(scope, source).orElseThrow().validity().isOpenValidity())
          .as("the source after accepting its pattern note")
          .isTrue();
    }
  }

  // ------------------------------------------------------------------ a stage beside a Dream bean

  /** An application's own job, which a switched-on stage cannot run beside. */
  static class OwnDream {
    @Bean
    Dream dream() {
      return Dream.noop(Clock.systemUTC());
    }
  }

  static class StageBesideADreamBean {
    @TempDir Path temp;

    @Test
    void stopsTheServerNamingTheStageAndTheBean() {
      assertThatThrownBy(
              () ->
                  new SpringApplicationBuilder(
                          MemoryServerApplication.class,
                          StructuredServerIntegrationTest.DeterministicInference.class,
                          OwnDream.class)
                      .profiles("test")
                      .run(
                          "--server.port=0",
                          "--memory.server.index=brute",
                          "--memory.server.data-dir=" + temp.resolve("data"),
                          "--memory.server.dreaming.stages.pattern-notes=true")
                      .close())
          .rootCause()
          .hasMessageContaining("memory.server.dreaming.stages.pattern-notes is on")
          .hasMessageContaining("Dream bean");
    }
  }
}
