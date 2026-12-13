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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Ways an {@code expectedToFail} scenario, or a {@code parallel} step, could be satisfied for the
 * wrong reason, found in review of #465 and kept as tests: a gap must be pinned to its real cause,
 * and a harness failure must never count as the gap or as a pass. Resolved gaps retain historical
 * YAML fixtures here, so removing a scenario's marker does not remove the harness regression.
 */
class ExpectedFailureLoopholeTest {

  /** ent-02's marker before #476 implemented secured multi-partition recall. */
  private static ExpectedFailure multiScopeMarker() throws Exception {
    var file = java.nio.file.Files.createTempFile("ent-02-scopes", ".yaml");
    try {
      java.nio.file.Files.writeString(
          file,
          """
          name: ent-02
          source: test
          story: multi-partition recall before #476
          expectedToFail:
            issue: "#476"
            step: 4
            status: 400
            failure: "status 400, expected 200"
            bodyContains: "scopes"
            alsoFailing: ["is not in the top 2"]
            reason: no REST route reads more than one segment
          steps:
            - config: {}
          """);
      return Scenario.read(file).expectedToFail().orElseThrow();
    } finally {
      java.nio.file.Files.deleteIfExists(file);
    }
  }

  /**
   * ent-21's marker as it stood until #477 fixed the race (#466): the scenario no longer carries
   * it, and the harness must still refuse a dead server for any race marker of this shape.
   */
  private static ExpectedFailure raceMarker() throws Exception {
    var file = java.nio.file.Files.createTempFile("ent-21-race", ".yaml");
    try {
      java.nio.file.Files.writeString(
          file,
          "name: ent-21\nsource: test\nstory: race\n"
              + "expectedToFail:\n  issue: \"#466\"\n  step: 1\n  status: [400, 500]\n"
              + "  failure: \", expected 201\"\n"
              + "  bodyContains: [\"batchIndex out of range\", \"softmax input contains\","
              + " \"Internal Server Error\"]\n"
              + "  reason: r\nsteps:\n  - config: {}\n");
      return Scenario.read(file).expectedToFail().orElseThrow();
    } finally {
      java.nio.file.Files.deleteIfExists(file);
    }
  }

  private static int closedPort() throws Exception {
    try (var socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  @Test
  void aServerThatIsNotRunningDoesNotSatisfyTheEmbedderRace() throws Exception {
    var expected = raceMarker();
    var http = new ServerClient("http://127.0.0.1:" + closedPort(), Optional.empty());
    var tasks = new ArrayList<Runnable>();
    for (var i = 0; i < 4; i++) {
      tasks.add(() -> http.send("POST", "/api/v1/memories", ServerClient.JSON.createObjectNode()));
    }
    var thrown = catchThrowable(() -> ParallelStep.run(tasks));
    var failure =
        new ScenarioRunner.StepFailure(
            1, "parallel", "ent-21 step 1 (parallel): " + thrown.getMessage(), thrown);

    assertThatThrownBy(() -> expected.judge("ent-21", Optional.of(failure)))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  void aBadRequestForAnUnrelatedReasonDoesNotSatisfyTheAuthorGap() throws Exception {
    // ent-15's marker as it stood until #460 added the author selector: the scenario no longer
    // carries it, and a 400 for another reason must still not satisfy such a marker.
    var file = java.nio.file.Files.createTempFile("ent-15-author", ".yaml");
    ExpectedFailure expected;
    try {
      java.nio.file.Files.writeString(
          file,
          "name: ent-15\nsource: test\nstory: author\n"
              + "expectedToFail:\n  issue: \"#460\"\n  step: 3\n  status: 400\n"
              + "  failure: \"status 400, expected 200\"\n"
              + "  bodyContains: \"forget preview does not take [author]\"\n"
              + "  alsoFailing: [\"body does not contain\"]\n"
              + "  reason: r\nsteps:\n  - config: {}\n");
      expected = Scenario.read(file).expectedToFail().orElseThrow();
    } finally {
      java.nio.file.Files.deleteIfExists(file);
    }
    var failure =
        new ScenarioRunner.StepFailure(
            3,
            "request",
            "ent-15 step 3 (request): status 400, expected 200; body does not contain 'abc'"
                + "\n  response 400: {\"error\":\"User ID is required\"}");

    assertThatThrownBy(() -> expected.judge("ent-15", Optional.of(failure)))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  void theFailureTextIsNotMatchedInsideTheEchoedResponseBody() throws Exception {
    // ent-13's marker as it stood until #463 redacted secrets on write: the scenario no longer
    // carries it, and the harness must still not read the failure text inside an echoed body.
    var file = java.nio.file.Files.createTempFile("ent-13-secrets", ".yaml");
    ExpectedFailure expected;
    try {
      java.nio.file.Files.writeString(
          file,
          "name: ent-13\nsource: test\nstory: secrets\n"
              + "expectedToFail:\n  issue: \"#463\"\n  step: 2\n  status: 200\n"
              + "  failure: \"body contains 'sk-live-4f9c2b7e1a0d'\"\n"
              + "  reason: r\nsteps:\n  - config: {}\n");
      expected = Scenario.read(file).expectedToFail().orElseThrow();
    } finally {
      java.nio.file.Files.deleteIfExists(file);
    }
    var failure =
        new ScenarioRunner.StepFailure(
            2,
            "recall",
            "ent-13 step 2 (recall): status 500, expected 200"
                + "\n  response 500: {\"error\":\"rejected: body contains 'sk-live-4f9c2b7e1a0d'\"}");

    assertThatThrownBy(() -> expected.judge("ent-13", Optional.of(failure)))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  void aServerErrorDoesNotSatisfyANotInTheTopGap() throws Exception {
    var expected = multiScopeMarker();
    var failure =
        new ScenarioRunner.StepFailure(
            4,
            "recall",
            "ent-02 step 4 (recall): status 500, expected 200; 'ledger cutover happens on a"
                + " weekend' is not in the top 2: []");

    assertThatThrownBy(() -> expected.judge("ent-02", Optional.of(failure)))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  void aSubStepThatThrowsAnErrorOtherThanAssertionErrorFailsTheStep() {
    List<Runnable> tasks =
        List.of(
            () -> {},
            () -> {
              throw new StackOverflowError("sub-step blew up");
            },
            () -> {
              throw new NoClassDefFoundError("com/example/Missing");
            });

    assertThatThrownBy(() -> ParallelStep.run(tasks))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("2 of 3 parallel sub-steps failed")
        .hasMessageContaining("sub-step blew up")
        .hasMessageContaining("com/example/Missing");
  }

  @Test
  void aSneakyThrownCheckedExceptionFailsTheStep() {
    List<Runnable> tasks =
        List.of(
            () ->
                ExpectedFailureLoopholeTest.<RuntimeException>sneaky(
                    new java.io.IOException("connection reset")));

    assertThatThrownBy(() -> ParallelStep.run(tasks))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("connection reset");
  }

  @SuppressWarnings("unchecked")
  private static <E extends Throwable> void sneaky(Throwable t) throws E {
    throw (E) t;
  }

  @Test
  void aRepeatedSubStepMayNotSaveIntoOneSharedName() throws Exception {
    var args =
        ServerClient.JSON.readTree(
            "{\"repeat\": 3, \"steps\": [{\"remember\": {\"text\": \"t ${i}\"},"
                + " \"save\": {\"id\": \"data.id\"}}]}");

    assertThatThrownBy(() -> ParallelStep.expand(args))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("${i}");
  }

  @Test
  void aRepeatedSubStepSavesUnderOneNamePerRepeat() throws Exception {
    var args =
        ServerClient.JSON.readTree(
            "{\"repeat\": 3, \"steps\": [{\"remember\": {\"text\": \"t ${i}\"},"
                + " \"save\": {\"id-${i}\": \"data.id\"}}]}");

    var steps = ParallelStep.expand(args);

    assertThat(steps)
        .extracting(s -> s.path("save").fieldNames().next())
        .containsExactly("id-1", "id-2", "id-3");
  }

  @Test
  void anotherFailedAssertionBesideTheNamedOneIsNotIgnored() throws Exception {
    var expected = multiScopeMarker();
    var cause =
        new ScenarioRunner.CheckFailed(
            new ScenarioRunner.Outcome(
                400,
                "{\"error\":\"search does not take [scopes]\"}",
                List.of(
                    new ScenarioRunner.Assertion("status", "status 400, expected 200", ""),
                    new ScenarioRunner.Assertion(
                        "top", "'ledger cutover happens on a weekend' is not in the top 2", "[]"),
                    new ScenarioRunner.Assertion("excludes", "body contains 'map tiles'", ""))),
            "x");
    var failure = new ScenarioRunner.StepFailure(4, "recall", "m", cause);

    assertThatThrownBy(() -> expected.judge("ent-02", Optional.of(failure)))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("body contains 'map tiles'");
  }
}
