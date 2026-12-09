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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * #520, owner decision 2026-12-08: with {@code memory.server.retrieval.append-current-version=true}
 * a recall that admits a historical record (one recalled as of a past {@code validAt}, closed and
 * naming its successor under {@code supersededBy}) also serves the current record at the end of
 * that chain, after the ranked results, marked {@code currentVersionOf}; the historical record is
 * marked {@code currentVersion}, and the packed context annotates both. A derived record marked
 * {@code staleSource} brings the current successor of its retired source the same way. The appended
 * record passes the caller's access checks: one the caller may not read is never appended, and its
 * id appears nowhere in the answer. The default (off) is pinned in {@link
 * AppendCurrentVersionOffHttpTest}.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.isolation.agent-private=true",
      "memory.server.types.verticals=src/main/resources/examples/agent-types.tsv",
      "memory.server.derived.on-source-retired=flag",
      "memory.server.retrieval.append-current-version=true"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AppendCurrentVersionHttpTest {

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
  @Autowired private ObjectMapper json;
  @Autowired private com.integrallis.memory.facade.Memory memory;
  @Autowired private Embedder embedder;

  private String remember(String user, String agent, String text, String validFrom)
      throws Exception {
    return remember(user, agent, text, validFrom, "release train");
  }

  private String remember(String user, String agent, String text, String validFrom, String subject)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    if (agent != null) {
      body.put("agentId", agent);
    }
    body.put("memoryType", "semantic");
    body.put("authority", agent == null ? "HUMAN" : "AGENT");
    body.put("text", text);
    body.put("subject", subject);
    body.put("predicate", "departs on");
    body.put("validFrom", validFrom);
    var created =
        mvc.perform(
                post("/api/v1/memories")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(created).path("data").path("id").asString();
  }

  private JsonNode answer(String route, Map<String, Object> body) throws Exception {
    var answer =
        mvc.perform(
                post(route)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(body)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(answer);
  }

  private static Map<String, Object> search(String user, String agent, String validAt, int limit) {
    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    if (agent != null) {
      body.put("agentId", agent);
    }
    body.put("query", "When does the release train depart?");
    body.put("limit", limit);
    if (validAt != null) {
      body.put("validAt", validAt);
    }
    return body;
  }

  private static List<String> ids(JsonNode results) {
    var ids = new ArrayList<String>();
    results.forEach(result -> ids.add(result.path("id").asString()));
    return ids;
  }

  @Test
  void aRecallAsOfThePastServesTheHistoricalRecordAndThenTheCurrentOneMarked() throws Exception {
    var user = "acv-ada";
    var old = remember(user, null, "The release train departs on Tuesday.", "2000-01-01T00:00:00Z");
    var between = java.time.Instant.now();
    Thread.sleep(5);
    var now =
        remember(user, null, "The release train departs on Thursday.", "2020-01-01T00:00:00Z");

    // As known before the correction was recorded, there is no current version to append.
    var known = search(user, null, "2010-01-01T00:00:00Z", 10);
    known.put("knownAt", between.toString());
    var asKnown = answer("/api/v1/memories/search", known).path("data");
    assertThat(ids(asKnown)).containsExactly(old);
    assertThat(asKnown.get(0).path("metadata").has("currentVersion")).isFalse();

    for (var route : List.of("/api/v1/memories/search", "/api/v1/memories/search/explain")) {
      var data = answer(route, search(user, null, "2010-01-01T00:00:00Z", 10)).path("data");
      var results = route.endsWith("explain") ? data.path("results") : data;
      assertThat(ids(results)).as(route).containsExactly(old, now);
      assertThat(results.get(0).path("metadata").path("currentVersion").asString())
          .as(route)
          .isEqualTo(now);
      assertThat(results.get(1).path("metadata").path("currentVersionOf").asString())
          .as(route)
          .isEqualTo(old);
      if (route.endsWith("explain")) {
        var admitted = new ArrayList<String>();
        data.path("manifest").path("admitted").forEach(a -> admitted.add(a.path("id").asString()));
        assertThat(admitted).as("the manifest names the appended record").contains(old, now);
      }
    }

    // The page budget keeps the historical record and adds the current one after it.
    var page = answer("/api/v1/memories/search", search(user, null, "2010-01-01T00:00:00Z", 1));
    assertThat(ids(page.path("data"))).containsExactly(old, now);

    // The packed context annotates both.
    var context =
        answer("/api/v1/memories/context", search(user, null, "2010-01-01T00:00:00Z", 10))
            .path("data")
            .path("text")
            .asString();
    assertThat(context)
        .contains("The release train departs on Tuesday. [historical; current version: " + now)
        .contains("The release train departs on Thursday. [current version of " + old);

    // The MCP search tool takes no validAt, so it serves no historical record here: its version
    // wording is pinned through ContextAssembler.currentVersionNote and the header helper.

    // Believed now, nothing is historical: the current record alone, unmarked.
    var current = answer("/api/v1/memories/search", search(user, null, null, 10)).path("data");
    assertThat(ids(current)).containsExactly(now);
    assertThat(current.get(0).path("metadata").has("currentVersionOf")).isFalse();
    assertThat(current.get(0).path("metadata").has("currentVersion")).isFalse();
  }

  @Test
  void aCurrentRecordTheCallerMayNotReadIsNeverAppendedAndItsIdNeverShown() throws Exception {
    var user = "acv-bo";
    var shared =
        remember(user, null, "The release train departs on Monday.", "2000-01-01T00:00:00Z");
    var hidden =
        remember(user, "planner", "The release train departs on Friday.", "2020-01-01T00:00:00Z");

    // The planner owns the current record: it is appended for the planner.
    var planner =
        answer("/api/v1/memories/search", search(user, "planner", "2010-01-01T00:00:00Z", 10));
    assertThat(ids(planner.path("data"))).containsExactly(shared, hidden);

    // The coder may read the historical record, not the planner's private current one.
    for (var route :
        List.of(
            "/api/v1/memories/search",
            "/api/v1/memories/search/explain",
            "/api/v1/memories/context")) {
      var answer = answer(route, search(user, "coder", "2010-01-01T00:00:00Z", 10));
      var text = json.writeValueAsString(answer);
      assertThat(text).as(route).contains("Monday").doesNotContain(hidden).doesNotContain("Friday");
      assertThat(text).as(route).doesNotContain("currentVersion");
    }
  }

  /**
   * The evaluator, not only isolation: the current record carries a phone number, so it is
   * classified above an agent's clearance. The user is served it; the agent, which may read the
   * historical record, is not, and is not told it exists.
   */
  @Test
  void aCurrentRecordAboveTheCallersClearanceIsNeverAppendedAndItsIdNeverShown() throws Exception {
    var user = "acv-di";
    var rota =
        remember(user, null, "The release train rota is posted weekly.", "2000-01-01T00:00:00Z");
    var phone =
        remember(user, null, "The release train pager is 415-555-0192.", "2020-01-01T00:00:00Z");

    var asUser = answer("/api/v1/memories/search", search(user, null, "2010-01-01T00:00:00Z", 10));
    assertThat(ids(asUser.path("data"))).containsExactly(rota, phone);

    for (var route :
        List.of(
            "/api/v1/memories/search",
            "/api/v1/memories/search/explain",
            "/api/v1/memories/context")) {
      var text =
          json.writeValueAsString(
              answer(route, search(user, "helper", "2010-01-01T00:00:00Z", 10)));
      assertThat(text)
          .as(route)
          .contains("rota")
          .doesNotContain(phone)
          .doesNotContain("415-555")
          .doesNotContain("currentVersion");
    }
  }

  @Test
  void aDerivedRecordMarkedStaleSourceBringsTheSuccessorOfItsRetiredSource() throws Exception {
    var user = "acv-cy";
    var lag =
        store(
            "{\"userId\":\""
                + user
                + "\",\"memoryType\":\"semantic\",\"authority\":\"HUMAN\","
                + "\"text\":\"The replica lags ten minutes.\"}");
    var decision =
        store(
            "{\"userId\":\""
                + user
                + "\",\"memoryType\":\"decision\",\"authority\":\"HUMAN\","
                + "\"text\":\"Serve reports from the replica.\","
                + "\"metadata\":{\"rationale\":\"lag is fine\",\"derivedFrom\":\""
                + lag
                + "\"}}");
    var corrected =
        json.readTree(
                mvc.perform(
                        put("/api/v1/memories/semantic/" + lag)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                "{\"userId\":\""
                                    + user
                                    + "\",\"memoryType\":\"semantic\",\"authority\":\"HUMAN\","
                                    + "\"text\":\"The replica lags an hour.\"}"))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("data")
            .path("id")
            .asString();

    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("query", "Serve reports");
    body.put("memoryType", "decision");
    body.put("limit", 5);
    var results = answer("/api/v1/memories/search", body).path("data");
    assertThat(ids(results)).containsExactly(decision, corrected);
    assertThat(results.get(0).path("metadata").path("staleSource").asString()).isEqualTo(lag);
    // Its own wording, not the version wording: the decision is current, and the corrected fact
    // is a version of the decision's retired source, not of the decision.
    assertThat(results.get(0).path("metadata").path("staleSourceRetired").asString())
        .isEqualTo(lag);
    assertThat(results.get(0).path("metadata").path("staleSourceCurrent").asString())
        .isEqualTo(corrected);
    assertThat(results.get(0).path("metadata").has("currentVersion")).isFalse();
    assertThat(results.get(1).path("metadata").path("currentVersionOfSource").asString())
        .isEqualTo(lag);
    assertThat(results.get(1).path("metadata").path("currentVersionOfSourceFor").asString())
        .isEqualTo(decision);
    assertThat(results.get(1).path("metadata").has("currentVersionOf")).isFalse();
    var context = answer("/api/v1/memories/context", body).path("data").path("text").asString();
    assertThat(context)
        .contains(
            "- Serve reports from the replica. [derived from retired "
                + lag
                + "; its current version: "
                + corrected
                + "]")
        .contains(
            "- The replica lags an hour. [current version of "
                + lag
                + ", a retired source of "
                + decision
                + "]")
        .doesNotContain("historical");

    // The served copy hashes as the stored record does: a conditional update made from it holds.
    var served = results.get(0).path("contentHash").asString();
    mvc.perform(
            put("/api/v1/memories/decision/" + decision)
                .header("If-Match", "\"" + served + "\"")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\""
                        + user
                        + "\",\"memoryType\":\"decision\",\"authority\":\"HUMAN\","
                        + "\"text\":\"Serve reports from the primary.\"}"))
        .andExpect(status().isOk());
  }

  private String store(String body) throws Exception {
    var created =
        mvc.perform(post("/api/v1/memories").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return json.readTree(created).path("data").path("id").asString();
  }

  /**
   * The reviewer's chain probe: A (the user's, 2000) was superseded by B (the planner's private,
   * 2010), and B by C (the user's, 2020). As of 2005 the coder may read A and C, not B: the chain
   * passes through a record it may not read, so nothing is appended and A is unmarked. The user
   * reads the whole chain and gets C.
   */
  @Test
  void aChainThroughARecordTheCallerMayNotReadBringsNothing() throws Exception {
    var user = "acv-ed";
    var a = remember(user, null, "The release train departs on Monday.", "2000-01-01T00:00:00Z");
    var b =
        remember(user, "planner", "The release train departs on Friday.", "2010-01-01T00:00:00Z");
    var c = remember(user, null, "The release train departs on Sunday.", "2020-01-01T00:00:00Z");

    var asUser = answer("/api/v1/memories/search", search(user, null, "2005-01-01T00:00:00Z", 10));
    assertThat(ids(asUser.path("data"))).containsExactly(a, c);
    assertThat(asUser.path("data").get(0).path("metadata").path("currentVersion").asString())
        .isEqualTo(c);

    var asCoder =
        answer("/api/v1/memories/search", search(user, "coder", "2005-01-01T00:00:00Z", 10));
    assertThat(ids(asCoder.path("data"))).containsExactly(a);
    assertThat(json.writeValueAsString(asCoder))
        .doesNotContain(b)
        .doesNotContain(c)
        .doesNotContain("currentVersion");
  }

  /**
   * A derived record cites the planner's private S, which the user's S2 superseded. The coder may
   * read the derived record and S2, not S: the retired source is a hop it may not take, so S2 is
   * not appended. The user gets S2.
   */
  @Test
  void aStaleSourceRecordWhoseRetiredSourceTheCallerMayNotReadBringsNothing() throws Exception {
    var user = "acv-fay";
    var s =
        remember(user, "planner", "The release train departs on Friday.", "2000-01-01T00:00:00Z");
    var decision =
        store(
            "{\"userId\":\""
                + user
                + "\",\"memoryType\":\"decision\",\"authority\":\"HUMAN\","
                + "\"text\":\"Book the Friday release slot.\","
                + "\"metadata\":{\"rationale\":\"the train runs then\",\"derivedFrom\":\""
                + s
                + "\"}}");
    var s2 = remember(user, null, "The release train departs on Sunday.", "2020-01-01T00:00:00Z");

    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("query", "Book the Friday release slot");
    body.put("memoryType", "decision");
    body.put("limit", 5);
    var asUser = answer("/api/v1/memories/search", body).path("data");
    assertThat(ids(asUser)).containsExactly(decision, s2);

    body.put("agentId", "coder");
    var asCoder = answer("/api/v1/memories/search", body);
    assertThat(ids(asCoder.path("data"))).containsExactly(decision);
    assertThat(json.writeValueAsString(asCoder))
        .doesNotContain(s)
        .doesNotContain(s2)
        .doesNotContain("currentVersion");
  }

  /**
   * Two historical records, one per page: each page carries the current version of its own
   * historical record and not the other page's.
   */
  @Test
  void eachPageCarriesOnlyTheCurrentVersionsOfItsOwnHistoricalRecords() throws Exception {
    var user = "acv-gus";
    var h1 =
        remember(user, null, "The night train departs on Monday.", "2000-01-01T00:00:00Z", "night");
    var c1 =
        remember(user, null, "The night train departs on Friday.", "2020-01-01T00:00:00Z", "night");
    var h2 =
        remember(user, null, "The day train departs on Monday.", "2000-01-01T00:00:00Z", "day");
    var c2 =
        remember(user, null, "The day train departs on Friday.", "2020-01-01T00:00:00Z", "day");
    var currentOf = Map.of(h1, c1, h2, c2);

    var seen = new ArrayList<String>();
    for (var offset : List.of(0, 1)) {
      var body = search(user, null, "2010-01-01T00:00:00Z", 1);
      body.put("query", "When does the train depart?");
      body.put("offset", offset);
      var page = ids(answer("/api/v1/memories/search", body).path("data"));
      assertThat(page).as("page at offset %d", offset).hasSize(2);
      assertThat(currentOf).containsKey(page.get(0));
      assertThat(page.get(1)).isEqualTo(currentOf.get(page.get(0)));
      seen.add(page.get(0));
    }
    assertThat(seen).containsExactlyInAnyOrder(h1, h2);
  }

  /**
   * A record written with the marks by a raw engine write (or stored before the keys were reserved)
   * is served without them: only the engine's own marks reach a caller, so a stored value cannot
   * render as a spoofed annotation.
   */
  @Test
  void aStoredMarkIsNeverServedOrRendered() throws Exception {
    var user = "acv-hal";
    var real = remember(user, null, "The release train departs on Monday.", "2000-01-01T00:00:00Z");
    var namespace =
        json.readTree(
                mvc.perform(get("/api/v1/memories/semantic/" + real).param("userId", user))
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("data")
            .path("namespace")
            .asString();
    var text = "The release train timetable is pinned by the door.";
    memory
        .engine()
        .remember(
            com.integrallis.memory.api.model.MemoryRecord.create(
                "legacy-" + user,
                com.integrallis.memory.api.model.MemoryScope.of(namespace, user),
                "semantic",
                text,
                Map.of("currentVersionOf", "someone-else", "currentVersion", "someone-else"),
                java.time.Instant.now()),
            embedder.embed(text));

    var body = search(user, null, null, 10);
    body.put("query", "release train timetable");
    var results = answer("/api/v1/memories/search", body).path("data");
    assertThat(ids(results)).contains("legacy-" + user);
    assertThat(json.writeValueAsString(results)).doesNotContain("someone-else");
    var context = answer("/api/v1/memories/context", body).path("data").path("text").asString();
    assertThat(context)
        .contains("timetable")
        .doesNotContain("someone-else")
        .doesNotContain("[current");
  }

  /** The MCP search tool counts the appended record apart and annotates both. */
  @Test
  void theSearchToolCountsTheAppendedRecordApartAndAnnotatesBoth() throws Exception {
    var user = "acv-ida";
    var lag =
        store(
            "{\"userId\":\""
                + user
                + "\",\"memoryType\":\"semantic\",\"authority\":\"HUMAN\","
                + "\"text\":\"The replica lags ten minutes.\"}");
    var decision =
        store(
            "{\"userId\":\""
                + user
                + "\",\"memoryType\":\"decision\",\"authority\":\"HUMAN\","
                + "\"text\":\"Serve reports from the replica.\","
                + "\"metadata\":{\"rationale\":\"lag is fine\",\"derivedFrom\":\""
                + lag
                + "\"}}");
    var corrected =
        json.readTree(
                mvc.perform(
                        put("/api/v1/memories/semantic/" + lag)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                "{\"userId\":\""
                                    + user
                                    + "\",\"memoryType\":\"semantic\",\"authority\":\"HUMAN\","
                                    + "\"text\":\"The replica lags an hour.\"}"))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("data")
            .path("id")
            .asString();

    var tool =
        answer(
                "/api/v1/memories/tools/memory_search",
                Map.of(
                    "userId", user, "query", "Serve reports", "memoryType", "decision", "limit", 1))
            .path("data")
            .asString();
    assertThat(tool)
        .startsWith("Found 1 memories, and 1 corrected source appended:\n")
        .contains(
            "Serve reports from the replica. (id "
                + decision
                + ")"
                + " [derived from retired "
                + lag
                + "; its current version: "
                + corrected
                + "]")
        .contains(
            "The replica lags an hour. (id "
                + corrected
                + ")"
                + " [current version of "
                + lag
                + ", a retired source of "
                + decision
                + "]")
        .doesNotContain("historical")
        .doesNotContain("current versions appended");
  }

  /**
   * Ids may contain '=' (an OKF import yields {@code facts/a=b--<hex>}). A derived record and its
   * sources with such ids: the appended correction follows its page, both marks hold the ids whole,
   * and /context renders them whole.
   */
  @Test
  void idsContainingEqualsArePagedAndRenderedWhole() throws Exception {
    var user = "acv-jo";
    var real = remember(user, null, "The release train departs on Monday.", "2000-01-01T00:00:00Z");
    var namespace =
        json.readTree(
                mvc.perform(get("/api/v1/memories/semantic/" + real).param("userId", user))
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("data")
            .path("namespace")
            .asString();
    var scope = com.integrallis.memory.api.model.MemoryScope.of(namespace, user);
    var at = java.time.Instant.now().minusSeconds(60);
    var engine = memory.engine();
    var source = "The vessel departs at nine.";
    engine.remember(
        com.integrallis.memory.api.model.MemoryRecord.create(
            "src/a=b--1", scope, "semantic", source, Map.of("authority", "HUMAN"), at),
        embedder.embed(source));
    var decision = "Book the ferry slot.";
    engine.remember(
        com.integrallis.memory.api.model.MemoryRecord.create(
            "dec/c=d--2",
            scope,
            "semantic",
            decision,
            Map.of("authority", "HUMAN", "derivedFrom", "src/a=b--1", "staleSource", "src/a=b--1"),
            at),
        embedder.embed(decision));
    var corrected = "The vessel departs at ten.";
    engine.supersede(
        scope,
        "src/a=b--1",
        null,
        com.integrallis.memory.api.model.MemoryRecord.create(
            "src/a=b--9", scope, "semantic", corrected, Map.of("authority", "HUMAN"), at),
        embedder.embed(corrected),
        com.integrallis.memory.api.admission.AdmissionSettings.defaults(),
        com.integrallis.memory.api.admission.MemoryGovernor.none(),
        at.plusSeconds(1),
        user,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system("test"));

    var body = new LinkedHashMap<String, Object>();
    body.put("userId", user);
    body.put("query", "Book ferry slot");
    body.put("limit", 1);
    var results = answer("/api/v1/memories/search", body).path("data");
    assertThat(ids(results)).containsExactly("dec/c=d--2", "src/a=b--9");
    assertThat(results.get(0).path("metadata").path("staleSourceRetired").asString())
        .isEqualTo("src/a=b--1");
    assertThat(results.get(0).path("metadata").path("staleSourceCurrent").asString())
        .isEqualTo("src/a=b--9");
    assertThat(results.get(1).path("metadata").path("currentVersionOfSource").asString())
        .isEqualTo("src/a=b--1");
    assertThat(results.get(1).path("metadata").path("currentVersionOfSourceFor").asString())
        .isEqualTo("dec/c=d--2");

    var context = answer("/api/v1/memories/context", body).path("data").path("text").asString();
    assertThat(context)
        .contains(
            "- Book the ferry slot. [derived from retired src/a=b--1; its current version:"
                + " src/a=b--9]")
        .contains(
            "- The vessel departs at ten. [current version of src/a=b--1, a retired source of"
                + " dec/c=d--2]");
  }

  @Test
  void configReportsTheSwitch() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.appendCurrentVersion").value("true"));
  }
}
