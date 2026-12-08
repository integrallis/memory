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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #15 over REST: {@code POST /api/v1/projection/sync} with {@code
 * memory.server.projection.write-back=true}. A caller's projection directory comes back with its
 * edits; each edit is an admission ({@code FILE_EDIT}, the file's path as writer), and the answer
 * is each changed file's outcome and the directory as it now stands. {@link
 * ProjectionSyncOffHttpTest} holds the default, off.
 */
@SpringBootTest(
    properties = {
      "memory.server.projection.write-back=true",
      "memory.server.projection.max-files=50"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProjectionSyncHttpTest {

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

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  private String remember(String user, String text, boolean pinned) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.put("userId", user);
    body.put("text", text);
    if (pinned) {
      body.put("pinned", true);
    }
    var response =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response).path("data").path("id").asString();
  }

  private JsonNode sync(String user, Map<String, String> files, int status) throws Exception {
    return sync(user, files, status, null);
  }

  private JsonNode sync(String user, Map<String, String> files, int status, Boolean confirm)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("files", files);
    if (confirm != null) {
      body.put("allowMassRetract", confirm);
    }
    var response =
        mvc.perform(
                post("/api/v1/projection/sync")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().is(status))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response);
  }

  private static Map<String, String> files(JsonNode answer) {
    var out = new TreeMap<String, String>();
    answer
        .path("data")
        .path("files")
        .properties()
        .forEach(e -> out.put(e.getKey(), e.getValue().asString()));
    return out;
  }

  @Test
  void anEditedFileIsAFileEditAdmissionAndTheOldReadingMovesToHistory() throws Exception {
    var id = remember("ps-jordan", "Deploys happen on Tuesdays.", false);

    var first = sync("ps-jordan", Map.of(), 200);
    var tree = files(first);
    assertThat(tree).containsKeys("index.md", "MEMORY.md", id + ".md");
    tree.put(id + ".md", tree.get(id + ".md").replace("on Tuesdays", "on Wednesdays"));
    var second = sync("ps-jordan", tree, 200);

    assertThat(second.path("data").path("changes").get(0).path("kind").asString())
        .isEqualTo("SUPERSEDED");
    var reading = second.path("data").path("changes").get(0).path("detail").asString();
    assertThat(files(second)).containsKeys("history/" + id + ".md", reading + ".md");
    assertThat(files(second).get(reading + ".md")).contains("on Wednesdays");
    // The test profile keeps no admission journal, so the authority is read from the record; the
    // file path in the journal is ProjectionSyncTest's (memory-facade) and scenario 190's.
    var stored =
        mvc.perform(get("/api/v1/memories/semantic/" + reading).param("userId", "ps-jordan"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(stored).contains("FILE_EDIT").contains("on Wednesdays");
  }

  @Test
  void anEditOfAPinnedMemoryIsRefusedAndTheFileRestored() throws Exception {
    var id = remember("ps-pinned", "Never deploy on Fridays.", true);
    var tree = files(sync("ps-pinned", Map.of(), 200));
    tree.put(id + ".md", tree.get(id + ".md").replace("on Fridays", "on Mondays"));

    var answer = sync("ps-pinned", tree, 200);

    assertThat(answer.path("data").path("changes").get(0).path("kind").asString())
        .isEqualTo("REFUSED");
    assertThat(answer.path("data").path("changes").get(0).path("detail").asString())
        .contains("pinned");
    assertThat(files(answer).get(id + ".md")).contains("on Fridays");
  }

  @Test
  void aPathThatIsNotAProjectionFileIsRefusedBeforeAnythingIsWritten() throws Exception {
    for (var path : new String[] {"../escape.md", "/etc/passwd.md", "notes/deep.md", "x.txt"}) {
      sync("ps-paths", Map.of(path, "text"), 400);
    }
  }

  @Test
  void theConfigurationReportsTheWritePathEnabled() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data['projection.writeBack']").value("enabled"))
        .andExpect(jsonPath("$.data['projection.maxFiles']").value("50"));
  }

  /** Review of #606: a sync is bounded as an OKF import is; more files is 413, nothing written. */
  @Test
  void moreFilesThanTheBoundIsRefusedBeforeAnythingIsWritten() throws Exception {
    var files = new TreeMap<String, String>();
    for (var i = 0; i < 51; i++) {
      files.put("note-" + i + ".md", "Note " + i + ".\n");
    }

    var answer = sync("ps-bound", files, 413);

    assertThat(answer.toString()).contains("memory.server.projection.max-files");
    mvc.perform(get("/api/v1/records").param("userId", "ps-bound"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.length()").value(0));
  }

  /** {@code n} index lines naming record files that are not in the body. */
  private static String forgedLines(int n) {
    var out = new StringBuilder();
    for (var i = 0; i < n; i++) {
      out.append("- [gone-").append(i).append("](gone-").append(i).append(".md) - forged\n");
    }
    return out.toString();
  }

  /**
   * #623 (pending an owner decision on the threshold and the field): a body whose index lists more
   * missing record files than one sync retracts unconfirmed is refused before anything is written,
   * and goes through once confirmed.
   */
  @Test
  void aMassRetractionIsRefusedUnlessConfirmed() throws Exception {
    var id = remember("ps-mass", "Deploys happen on Tuesdays.", false);
    var tree = files(sync("ps-mass", Map.of(), 200));
    tree.remove(id + ".md");
    tree.put("index.md", tree.get("index.md") + forgedLines(10));

    var refused = sync("ps-mass", tree, 409);

    assertThat(refused.toString()).contains("11 record files").contains("allowMassRetract");
    var stored =
        mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", "ps-mass"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(stored).doesNotContain("RETRACTED");

    var confirmed = sync("ps-mass", tree, 200, true);

    assertThat(confirmed.path("data").path("changes").toString())
        .contains("RETRACTED")
        .contains(id);
  }

  /** #623: up to the threshold, a sync needs no confirmation. */
  @Test
  void retractionsUpToTheThresholdNeedNoConfirmation() throws Exception {
    var id = remember("ps-few", "Standup is at 9:30.", false);
    var tree = files(sync("ps-few", Map.of(), 200));
    tree.remove(id + ".md");
    tree.put("index.md", tree.get("index.md") + forgedLines(9));

    var answer = sync("ps-few", tree, 200);

    assertThat(answer.path("data").path("changes").toString()).contains("RETRACTED").contains(id);
  }
}
