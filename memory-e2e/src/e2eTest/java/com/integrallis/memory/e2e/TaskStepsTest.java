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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;

/**
 * The {@code task.*} steps' plumbing without a server: the route, method and body each builds for
 * {@code /api/v1/tasks} (TaskController.java:159-235), and the status a scenario expects by
 * default.
 */
class TaskStepsTest {

  private static com.fasterxml.jackson.databind.JsonNode json(String text) throws Exception {
    return ServerClient.JSON.readTree(text);
  }

  @Test
  void beginPostsTheWholeBodyToTheCollection() throws Exception {
    var request =
        TaskSteps.request(
            "task.begin",
            json("{\"userId\": \"ana\", \"agentId\": \"coder\", \"contextQuery\": \"deploy\"}"));

    assertThat(request.method()).isEqualTo("POST");
    assertThat(request.path()).isEqualTo("/api/v1/tasks");
    assertThat(request.body().toString())
        .isEqualTo("{\"userId\":\"ana\",\"agentId\":\"coder\",\"contextQuery\":\"deploy\"}");
  }

  @Test
  void noteAndEndTakeTheTaskIdIntoThePathAndOutOfTheBody() throws Exception {
    var note =
        TaskSteps.request(
            "task.note", json("{\"taskId\": \"t 1\", \"userId\": \"ana\", \"text\": \"tried X\"}"));
    assertThat(note.method()).isEqualTo("POST");
    assertThat(note.path()).isEqualTo("/api/v1/tasks/t+1/notes");
    assertThat(note.body().toString()).isEqualTo("{\"userId\":\"ana\",\"text\":\"tried X\"}");

    var end =
        TaskSteps.request(
            "task.end",
            json(
                "{\"taskId\": \"t1\", \"userId\": \"ana\", \"outcome\": \"succeeded\","
                    + " \"authority\": \"VERIFIER\", \"exitCode\": 0}"));
    assertThat(end.path()).isEqualTo("/api/v1/tasks/t1/end");
    assertThat(end.body().toString())
        .isEqualTo(
            "{\"userId\":\"ana\",\"outcome\":\"succeeded\",\"authority\":\"VERIFIER\","
                + "\"exitCode\":0}");
  }

  @Test
  void statusIsAGetWithTheCallerInTheQuery() throws Exception {
    var status =
        TaskSteps.request(
            "task.status",
            json("{\"taskId\": \"t1\", \"userId\": \"ana\", \"agentId\": \"coder\"}"));
    assertThat(status.method()).isEqualTo("GET");
    assertThat(status.path()).isEqualTo("/api/v1/tasks/t1?userId=ana&agentId=coder");
    assertThat(status.body()).isNull();
  }

  @Test
  void aStepThatNeedsATaskIdRefusesToRunWithoutOne() throws Exception {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> TaskSteps.request("task.end", json("{\"userId\": \"ana\"}")))
        .withMessageContaining("taskId");
  }

  @Test
  void beginAndNoteAnswer201AndTheRest200ByDefault() {
    assertThat(TaskSteps.defaultStatus("task.begin")).isEqualTo(201);
    assertThat(TaskSteps.defaultStatus("task.note")).isEqualTo(201);
    assertThat(TaskSteps.defaultStatus("task.end")).isEqualTo(200);
    assertThat(TaskSteps.defaultStatus("task.status")).isEqualTo(200);
  }
}
