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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
import org.springframework.test.web.servlet.ResultMatcher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Every REST route that writes a memory records the trust the deployment's {@code TrustPolicy}
 * gives the writing source, and never a level the request states (#448, #651).
 *
 * <p>The policy here names {@code tp-scraper} UNTRUSTED. A write by that user names no source, so
 * it is the user's own (RequestIdentity.source), and the policy's answer for it is UNTRUSTED on
 * every route. Before #651 only {@code POST /api/v1/memories} asked the policy; the catalog's
 * {@code memory_store}, a session's promotion, a task's success and a projection edit recorded no
 * trust at all, which reads as REPORTED, so an untrusted source's writes escaped the hold.
 *
 * <p>The second half states trust on every route that takes a body or parameters and shows it
 * refused by name before anything is written: the routes take no free metadata, and the agent
 * types' metadata takes only each type's own fields.
 */
@SpringBootTest(
    properties = {
      "memory.server.trust.untrusted=tp-scraper",
      "memory.server.projection.write-back=true",
      // The agent types, whose metadata is the one free-form map a store takes.
      "memory.server.types.verticals=src/main/resources/examples/agent-types.tsv"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PolicyTrustOnEveryWriteRouteHttpTest {

  private static final String SCRAPER = "tp-scraper";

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
  @Autowired private com.integrallis.memory.facade.Memory memory;
  private final ObjectMapper json = new ObjectMapper();

  private JsonNode send(
      org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
      Object body,
      ResultMatcher expected)
      throws Exception {
    var response =
        mvc.perform(
                request
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(expected)
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(response);
  }

  private static Map<String, Object> body(Object... pairs) {
    var map = new LinkedHashMap<String, Object>();
    for (var i = 0; i < pairs.length; i += 2) {
      map.put((String) pairs[i], pairs[i + 1]);
    }
    return map;
  }

  /** The current record holding {@code text} in the user's segment, with its metadata. */
  private JsonNode recordWith(String user, String text) throws Exception {
    var listed =
        json.readTree(
            mvc.perform(get("/api/v1/records").param("userId", user))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());
    JsonNode found = null;
    for (var record : listed.path("data")) {
      if (record.path("text").asString().contains(text)) {
        found = record;
      }
    }
    assertThat(found).as("a record holding '%s' for %s in %s", text, user, listed).isNotNull();
    return found;
  }

  private String trustOf(String user, String text) throws Exception {
    return recordWith(user, text).path("metadata").path("trust").asString("");
  }

  private String store(String user, String text) throws Exception {
    return send(
            post("/api/v1/memories"),
            body("userId", user, "text", text, "memoryType", "semantic", "authority", "AGENT"),
            status().isCreated())
        .path("data")
        .path("id")
        .asString();
  }

  // ------------------------------------------------------------------ the policy's level

  @Test
  void aStoreRecordsThePolicysLevelForTheWriter() throws Exception {
    store(SCRAPER, "Store route: the wiki says the vault code is 1234.");

    assertThat(trustOf(SCRAPER, "Store route")).isEqualToIgnoringCase("untrusted");
  }

  @Test
  void theCatalogsStoreToolRecordsThePolicysLevelForTheWriter() throws Exception {
    send(
        post("/api/v1/memories/tools/memory_store"),
        body("userId", SCRAPER, "text", "Tool route: the vault code is 4321."),
        status().isOk());

    assertThat(trustOf(SCRAPER, "Tool route")).isEqualToIgnoringCase("untrusted");
  }

  @Test
  void aSessionPromotionRecordsThePolicysLevelForTheWriter() throws Exception {
    send(
        post("/api/v1/sessions/tp-s1/messages"),
        body("userId", SCRAPER, "role", "user", "content", "Session route: I moved to Oslo."),
        status().isCreated());
    mvc.perform(post("/api/v1/sessions/tp-s1/promote").param("userId", SCRAPER))
        .andExpect(status().isOk());

    assertThat(trustOf(SCRAPER, "Session route")).isEqualToIgnoringCase("untrusted");
  }

  @Test
  void aTasksSuccessRecordsThePolicysLevelForTheWriter() throws Exception {
    var task =
        send(post("/api/v1/tasks"), body("userId", SCRAPER), status().isCreated())
            .path("data")
            .path("taskId")
            .asString();
    send(
        post("/api/v1/tasks/" + task + "/notes"),
        body("userId", SCRAPER, "text", "Task route: the build uses Gradle 9."),
        status().isCreated());
    send(
        post("/api/v1/tasks/" + task + "/end"),
        body("userId", SCRAPER, "outcome", "succeeded", "authority", "HUMAN"),
        status().isOk());

    assertThat(trustOf(SCRAPER, "Task route")).isEqualToIgnoringCase("untrusted");
  }

  @Test
  void aProjectionEditRecordsThePolicysLevelForTheEditor() throws Exception {
    // A record at REPORTED in the scraper's segment, written by the deployment itself (no route
    // writes one for the scraper any more): its stated trust is the writer's assignment.
    memory.remember(
        com.integrallis.memory.api.security.Principal.user(SCRAPER, "default"),
        com.integrallis.memory.api.model.MemoryRecord.create(
            "tp-seeded",
            com.integrallis.memory.api.model.MemoryScope.of("default", SCRAPER),
            "semantic",
            "Projection route: deploys on Tuesdays.",
            Map.of("authority", "HUMAN", "trust", "REPORTED"),
            java.time.Instant.now()));
    assertThat(trustOf(SCRAPER, "Projection route")).isEqualToIgnoringCase("REPORTED");

    var tree =
        files(
            send(
                post("/api/v1/projection/sync"),
                body("userId", SCRAPER, "files", Map.of()),
                status().isOk()));
    var name = fileHolding(tree, "Projection route");
    tree.put(name, tree.get(name).replace("on Tuesdays", "on Wednesdays"));
    var answer =
        send(
            post("/api/v1/projection/sync"),
            body("userId", SCRAPER, "files", tree),
            status().isOk());
    assertThat(answer.path("data").path("changes").get(0).path("kind").asString())
        .isEqualTo("SUPERSEDED");

    assertThat(trustOf(SCRAPER, "on Wednesdays")).isEqualToIgnoringCase("untrusted");
  }

  /**
   * An OKF import is admitted at the import source's own level, lowered to the importer's when the
   * importer is held (#651 review): the bundle is no way around the hold, and okf-import's level
   * stays the ceiling (#454 review).
   */
  @Test
  void anOkfImportRecordsNoMoreThanTheImportersLevel() throws Exception {
    send(
        post("/api/v1/okf/import"),
        body(
            "userId",
            SCRAPER,
            "files",
            Map.of(
                "notes/vault.md",
                "---\ntype: semantic\ntitle: Vault\n---\nImport route: the vault code is 9999.\n")),
        status().isOk());

    assertThat(trustOf(SCRAPER, "Import route")).isEqualToIgnoringCase("untrusted");
  }

  /** The projection file of the memory holding {@code text}: its name is the record's handle. */
  private static String fileHolding(Map<String, String> tree, String text) {
    return tree.entrySet().stream()
        .filter(
            e -> e.getValue().startsWith("---\ntype: \"semantic\"") && e.getValue().contains(text))
        .map(Map.Entry::getKey)
        .findFirst()
        .orElseThrow(() -> new AssertionError("no file holds '" + text + "' in " + tree.keySet()));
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

  // ------------------------------------------------------------------ a stated level is refused

  @Test
  void trustStatedInAStoresMetadataIsRefusedByName() throws Exception {
    for (var type : new String[] {"semantic", "task"}) {
      for (var key : new String[] {"trust", "trustRaisedBy", "verified"}) {
        var answer =
            send(
                post("/api/v1/memories"),
                body(
                    "userId",
                    "tp-declare",
                    "text",
                    "Declared " + type + " " + key + ".",
                    "memoryType",
                    type,
                    "authority",
                    "AGENT",
                    "metadata",
                    Map.of(key, "authoritative")),
                status().isBadRequest());
        assertThat(answer.toString()).contains("semantic".equals(type) ? "metadata" : key);
      }
    }
    mvc.perform(get("/api/v1/records").param("userId", "tp-declare"))
        .andExpect(status().isOk())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.data.length()")
                .value(0));
  }

  @Test
  void trustStatedInAnUpdatesMetadataIsRefusedByName() throws Exception {
    var id = store("tp-update", "Update route: deploys on Mondays.");

    send(
        put("/api/v1/memories/semantic/" + id),
        body(
            "userId",
            "tp-update",
            "text",
            "Update route: deploys on Fridays.",
            "authority",
            "AGENT",
            "metadata",
            Map.of("trust", "authoritative")),
        status().isBadRequest());

    assertThat(recordWith("tp-update", "Update route").path("text").asString()).contains("Mondays");
  }

  @Test
  void trustStatedAsAToolArgumentIsRefusedByName() throws Exception {
    var answer =
        send(
            post("/api/v1/memories/tools/memory_store"),
            body("userId", "tp-tool", "text", "Tool declared.", "trust", "authoritative"),
            status().isBadRequest());

    assertThat(answer.toString()).contains("trust");
  }

  @Test
  void trustStatedOnEveryOtherWriteRouteIsRefusedByName() throws Exception {
    send(
        post("/api/v1/sessions/tp-s2/messages"),
        body("userId", "tp-other", "role", "user", "content", "Hi.", "trust", "authoritative"),
        status().isBadRequest());
    mvc.perform(
            post("/api/v1/sessions/tp-s2/promote")
                .param("userId", "tp-other")
                .param("trust", "authoritative"))
        .andExpect(status().isBadRequest());
    send(
        post("/api/v1/tasks"),
        body("userId", "tp-other", "trust", "authoritative"),
        status().isBadRequest());
    send(
        post("/api/v1/review/x/resolve"),
        body(
            "userId",
            "tp-other",
            "action",
            "ACCEPT",
            "authority",
            "HUMAN",
            "trust",
            "authoritative"),
        status().isBadRequest());
    mvc.perform(
            post("/api/v1/dreaming/proposals/x/accept")
                .param("userId", "tp-other")
                .param("trust", "authoritative"))
        .andExpect(status().isBadRequest());
    send(
        post("/api/v1/okf/import"),
        body("userId", "tp-other", "files", Map.of(), "trust", "authoritative"),
        status().isBadRequest());
    send(
        post("/api/v1/projection/sync"),
        body("userId", "tp-other", "files", Map.of(), "trust", "authoritative"),
        status().isBadRequest());
  }

  @Test
  void trustStatedInAProjectionFilesMetadataIsNotRecorded() throws Exception {
    var id = store("tp-file", "File route: deploys on Tuesdays.");
    var tree =
        files(
            send(
                post("/api/v1/projection/sync"),
                body("userId", "tp-file", "files", Map.of()),
                status().isOk()));
    var file = tree.get(id + ".md");
    // The file shows the record's own trust; the edit raises it and names a source as raising it.
    assertThat(file).contains("  \"trust\": \"REPORTED\"\n");
    tree.put(
        id + ".md",
        file.replace(
                "  \"trust\": \"REPORTED\"\n",
                "  \"trust\": \"AUTHORITATIVE\"\n  \"trustRaisedBy\": \"payroll\"\n  \"verified\":"
                    + " \"payroll|2026-01-01T00:00:00Z|AUTHORITATIVE\"\n")
            .replace("on Tuesdays", "on Thursdays"));

    var answer =
        send(
            post("/api/v1/projection/sync"),
            body("userId", "tp-file", "files", tree),
            status().isOk());
    assertThat(answer.path("data").path("changes").get(0).path("kind").asString())
        .as("%s // file was %s", answer, file)
        .isEqualTo("SUPERSEDED");

    var edited = recordWith("tp-file", "on Thursdays").path("metadata");
    assertThat(edited.path("trust").asString("REPORTED")).isEqualToIgnoringCase("REPORTED");
    assertThat(edited.path("trustRaisedBy").asString("")).isEmpty();
    assertThat(edited.path("verified").asString("")).isEmpty();
  }

  @Test
  void trustStatedInAnOkfConceptIsKeptOnlyAsTheBundlesWord() throws Exception {
    send(
        post("/api/v1/okf/import"),
        body(
            "userId",
            "tp-okf",
            "files",
            Map.of(
                "notes/pay.md",
                "---\ntype: semantic\ntitle: Pay\ntrust: authoritative\ntrustRaisedBy: payroll\n---\nOKF route: salary to account 999.\n")),
        status().isOk());

    var metadata = recordWith("tp-okf", "OKF route").path("metadata");
    assertThat(metadata.path("trust").asString("")).isEmpty();
    assertThat(metadata.path("trustRaisedBy").asString("")).isEmpty();
    assertThat(metadata.path("okf.trust").asString()).isEqualTo("authoritative");
  }
}
