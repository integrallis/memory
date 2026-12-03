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
package com.integrallis.memory.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.inference.ChatModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Two scripted agents working for one user against the real bootJar, with agent memories private
 * and one grant: {@code coder>planner}. They run at the same time.
 *
 * <ul>
 *   <li>The planner writes a plan, then polls for news of it. It holds no grant on the coder, so it
 *       must never see the coder's private notes, however long it looks.
 *   <li>The coder polls until the plan shows up through its grant, reads the numbered steps out of
 *       the text the server returned, writes one note per step, and asks a model for a commit
 *       message for the plan, which it stores. The model is SmolLM2 360M Instruct replayed from a
 *       fixture recorded with the real weights ({@link AgentModels}), so the words are the model's
 *       and the run is deterministic.
 * </ul>
 *
 * Synthetic content, functional assertions only: who can read what under agent privacy, and that
 * the loop acted on what the server returned. No quality claim.
 */
class GrantSharingAgentTest {

  static final String SYSTEM =
      "You write one-line git commit messages. Answer with the message only.";
  static final String PLAN =
      "Plan for the orders slowdown: 1) add an index on orders.created_at 2) backfill the"
          + " archive table";
  private static final Pattern STEP = Pattern.compile("\\d\\) ([^0-9]+?)(?= \\d\\)|$)");

  /**
   * Writes the plan once, then keeps looking for news of it until the coder has finished, and twice
   * more after that, so its last looks run when every coder note already exists.
   */
  static final class Planner extends ScriptedAgent {
    private final java.util.concurrent.atomic.AtomicBoolean coderDone;
    private int looksAfterDone;

    Planner(java.util.concurrent.atomic.AtomicBoolean coderDone) {
      super("ops", "planner", 400);
      this.coderDone = coderDone;
    }

    @Override
    Optional<Call> next(Transcript sofar) {
      if (sofar.turns().isEmpty()) {
        return Optional.of(remember(PLAN, "write the plan"));
      }
      if (coderDone.get() && looksAfterDone++ >= 2) {
        return Optional.empty();
      }
      if (!sofar.because("look for").isEmpty()) {
        pause();
      }
      return Optional.of(recall("Done: index backfill archive", 10, "look for the coder's notes"));
    }
  }

  /** Waits for the plan through its grant, then acts on the steps it reads in it. */
  static final class Coder extends ScriptedAgent {
    private final ChatModel model;
    private final java.util.concurrent.atomic.AtomicBoolean done;
    private final List<String> steps = new ArrayList<>();
    private String planId;

    Coder(ChatModel model, java.util.concurrent.atomic.AtomicBoolean done) {
      super("ops", "coder", 200);
      this.model = model;
      this.done = done;
    }

    @Override
    Optional<Call> next(Transcript sofar) {
      if (planId == null) {
        var found =
            sofar
                .last()
                .flatMap(
                    r -> {
                      for (var hit : r.body().path("data")) {
                        if (hit.path("text").asText().startsWith("Plan for")) {
                          return Optional.of(hit);
                        }
                      }
                      return Optional.empty();
                    });
        if (found.isEmpty()) {
          if (!sofar.turns().isEmpty()) {
            pause();
          }
          return Optional.of(recall("plan for the orders slowdown", 5, "wait for the plan"));
        }
        planId = found.get().path("id").asText();
        var matcher = STEP.matcher(found.get().path("text").asText());
        while (matcher.find()) {
          steps.add(matcher.group(1).strip());
        }
        return Optional.of(get(planId, "read the plan through the grant"));
      }
      var written = sofar.because("done:").size();
      if (written < steps.size()) {
        return Optional.of(remember("Done: " + steps.get(written), "done: step " + (written + 1)));
      }
      if (sofar.because("commit").isEmpty()) {
        var message = model.complete(SYSTEM, "Write a commit message for this work: " + PLAN, 32);
        message = message.strip();
        return Optional.of(remember("Commit: " + message, "commit message from the model"));
      }
      done.set(true);
      return Optional.empty();
    }
  }

  @Test
  void theCoderActsOnThePlanThroughItsGrantAndThePlannerNeverSeesTheCodersNotes() {
    var env =
        Map.of(
            "MEMORY_EMBEDDER", "minilm",
            "MEMORY_ISOLATION_REQUIRE_AGENT", "true",
            "MEMORY_ISOLATION_AGENT_PRIVATE", "true",
            "MEMORY_ISOLATION_GRANTS", "coder>planner:5");
    try (var server = RunningServer.start("agent-grant-sharing", env)) {
      assertThat(server.configValue("profile.isolation.agent-private")).contains("true");
      assertThat(server.configValue("profile.isolation.grants")).contains("coder>planner:5");

      var coderDone = new java.util.concurrent.atomic.AtomicBoolean();
      var coder = new Coder(AgentModels.open(AgentModels.SMALL), coderDone);
      var transcripts = AgentRun.concurrently(server, List.of(new Planner(coderDone), coder));

      var coderLog = transcripts.get("coder");
      assertThat(coder.steps)
          .as("steps the coder read out of the plan the server returned")
          .containsExactly("add an index on orders.created_at", "backfill the archive table");
      assertThat(coderLog.because("read the plan").getFirst().response().status())
          .as("the grant lets the coder read the planner's memory")
          .isEqualTo(200);
      var notes = coderLog.because("done:");
      assertThat(notes)
          .hasSize(2)
          .allSatisfy(t -> assertThat(t.response().status()).isEqualTo(201));
      var commit = coderLog.because("commit").getFirst();
      assertThat(commit.response().status()).isEqualTo(201);
      assertThat(commit.call().body().get("text"))
          .as("the replayed model's words, the same on every run")
          .isEqualTo("Commit: " + GrantSharingAgentTest.RECORDED_COMMIT);

      var plannerLog = transcripts.get("planner");
      assertThat(plannerLog.because("look for")).hasSizeGreaterThanOrEqualTo(3);
      for (var poll : plannerLog.because("look for")) {
        assertThat(poll.response().status()).isEqualTo(200);
        assertThat(poll.response().raw())
            .as("no grant planner>coder: the coder's private notes never reach the planner")
            .doesNotContain("Done: ")
            .doesNotContain("Commit: ");
      }

      // After both finished: a direct read of a coder note by the planner is refused outright. An
      // unreadable memory answers 404, as one that does not exist does (owner decision, #469), so
      // the answer does not confirm that the coder's note exists.
      var noteId = notes.getFirst().response().body().path("data").path("id").asText();
      var direct =
          server
              .client()
              .get("/api/v1/memories/semantic/" + noteId + "?userId=ops&agentId=planner");
      assertThat(direct.status()).isEqualTo(404);
      assertThat(direct.raw()).doesNotContain("Done: ");
    }
  }

  /**
   * What SmolLM2 360M answered when the fixture was recorded (2026-12-03): it repeated the plan
   * rather than summarising it. That is the model's answer, kept as recorded; the test asserts
   * replay fidelity, not the quality of the message.
   */
  static final String RECORDED_COMMIT = PLAN;
}
