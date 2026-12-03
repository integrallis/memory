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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #293 over HTTP: {@code POST /api/v1/memories/task-revert/preview} and {@code /apply} undo the
 * direct writes of one task, named by its writer (the request's agent, and session when given) and
 * the instant it started. The preview changes nothing; the apply is bound to the preview's
 * fingerprint, so a segment that moved since is a 409 and nothing is retired.
 */
@SpringBootTest(properties = {"memory.server.admission.policy.may-supersede=HUMAN,AGENT"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(AdmissionResponseConformanceHttpTest.Toys.class)
class TaskRevertHttpTest {

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private JsonNode send(String path, Map<String, Object> body, int status) throws Exception {
    var response =
        mvc.perform(
                post(path)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andReturn()
            .getResponse();
    assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
    return json.readTree(response.getContentAsString());
  }

  private String claim(String user, String object, String validFrom) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("agentId", "coder");
    body.put("memoryType", "semantic");
    body.put("authority", "AGENT");
    body.put("text", "The build command is " + object + ".");
    body.put("subject", "build");
    body.put("predicate", "command");
    body.put("object", object);
    body.put("validFrom", validFrom);
    return send("/api/v1/memories", body, 201).path("data").path("id").asString();
  }

  private String createdAt(String user, String id) throws Exception {
    var body =
        mvc.perform(
                get("/api/v1/memories/semantic/" + id)
                    .param("userId", user)
                    .param("agentId", "coder"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").path("createdAt").asString();
  }

  private String text(String user, String id) throws Exception {
    var body =
        mvc.perform(
                get("/api/v1/memories/semantic/" + id)
                    .param("userId", user)
                    .param("agentId", "coder"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(body).path("data").path("text").asString(null);
  }

  private static Map<String, Object> task(String user, String since) {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("agentId", "coder");
    body.put("since", since);
    return body;
  }

  @Test
  void previewThenApplyReinstatesTheBeliefTheTaskSuperseded() throws Exception {
    var before = claim("rv-1", "./gradlew build", "2026-11-01T09:00:00Z");
    var superseding = claim("rv-1", "make all", "2026-11-02T09:00:00Z");
    var since = createdAt("rv-1", superseding);

    var preview = send("/api/v1/memories/task-revert/preview", task("rv-1", since), 200);
    var plan = preview.path("data");
    assertThat(plan.path("retire").toString()).contains(superseding).doesNotContain(before);
    assertThat(plan.path("reinstate").get(0).path("incumbentId").asString()).isEqualTo(before);
    assertThat(preview.path("message").asString()).contains("dry run");

    var apply = task("rv-1", since);
    apply.put("fingerprint", plan.path("fingerprint").asString());
    apply.put("authority", "AGENT");
    var outcome = send("/api/v1/memories/task-revert/apply", apply, 200).path("data");
    assertThat(outcome.path("retired").toString()).contains(superseding);
    var restored = outcome.path("reinstated").get(0).path("restoredId").asString();
    assertThat(text("rv-1", restored)).isEqualTo("The build command is ./gradlew build.");

    var again = send("/api/v1/memories/task-revert/preview", task("rv-1", since), 200).path("data");
    assertThat(again.path("empty").asBoolean()).as("a second revert has nothing to do").isTrue();
  }

  @Test
  void anApplyWhoseSegmentMovedSinceThePreviewIsA409AndRetiresNothing() throws Exception {
    claim("rv-2", "./gradlew build", "2026-11-01T09:00:00Z");
    var superseding = claim("rv-2", "make all", "2026-11-02T09:00:00Z");
    var since = createdAt("rv-2", superseding);
    var fingerprint =
        send("/api/v1/memories/task-revert/preview", task("rv-2", since), 200)
            .path("data")
            .path("fingerprint")
            .asString();
    claim("rv-2", "bazel build", "2026-11-03T09:00:00Z");

    var apply = task("rv-2", since);
    apply.put("fingerprint", fingerprint);
    apply.put("authority", "AGENT");
    send("/api/v1/memories/task-revert/apply", apply, 409);
    var current =
        send("/api/v1/memories/task-revert/preview", task("rv-2", since), 200).path("data");
    assertThat(current.path("retire").size()).as("nothing was retired").isEqualTo(1);
  }

  @Test
  void malformedRequestsAre400s() throws Exception {
    var noSince = task("rv-3", "yesterday");
    send("/api/v1/memories/task-revert/preview", noSince, 400);
    var unknown = task("rv-3", "2026-11-01T00:00:00Z");
    unknown.put("ids", java.util.List.of("x"));
    send("/api/v1/memories/task-revert/preview", unknown, 400);
    var noAuthority = task("rv-3", "2026-11-01T00:00:00Z");
    noAuthority.put("fingerprint", "f");
    send("/api/v1/memories/task-revert/apply", noAuthority, 400);
  }

  /**
   * Review N6 (decision): the segment's user may revert their agent's task, naming it as {@code
   * writerAgentId}; an agent may revert only its own writes.
   */
  @Test
  void theUserRevertsTheirAgentsTaskAndAnAgentCannotRevertAnothersTask() throws Exception {
    claim("rv-4", "./gradlew build", "2026-11-01T09:00:00Z");
    var superseding = claim("rv-4", "make all", "2026-11-02T09:00:00Z");
    var since = createdAt("rv-4", superseding);

    var asOther = task("rv-4", since);
    asOther.put("agentId", "planner");
    asOther.put("writerAgentId", "coder");
    send("/api/v1/memories/task-revert/preview", asOther, 403);

    var asUser = new LinkedHashMap<String, Object>();
    asUser.put("userId", "rv-4");
    asUser.put("writerAgentId", "coder");
    asUser.put("since", since);
    var plan = send("/api/v1/memories/task-revert/preview", asUser, 200).path("data");
    assertThat(plan.path("retire").toString()).contains(superseding);
    asUser.put("fingerprint", plan.path("fingerprint").asString());
    asUser.put("authority", "HUMAN");
    var outcome = send("/api/v1/memories/task-revert/apply", asUser, 200).path("data");
    assertThat(outcome.path("retired").toString()).contains(superseding);
  }
}
