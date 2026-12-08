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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
 * #267, E128 arm (d), owner decision 2026-11-09, over HTTP. After a {@code DELETE} or a scoped
 * forget of a claim, no current trunk cites it ({@code derivedFrom}) or states it (subject,
 * predicate and object on one narration line); every trunk that cited it was retired and written
 * again under the same anchor, so the claims still current stay covered; and a later {@code POST
 * /trunks} does not bring it back. A claim whose replacement was deleted stays closed and is
 * narrated without an end time; while the replacement stands, the end time is shown.
 *
 * <p>Every assertion reads the trunks' ids, {@code derivedFrom} and text from {@code GET /records}.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrunkForgetSafetyHttpTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[64];
          vector[Math.floorMod(text.hashCode(), 64)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };
    }
  }

  private static final String FAR_FUTURE = "2100-01-01T00:00:00Z";

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  private String claim(
      String user, String text, String subject, String predicate, String object, String validFrom)
      throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.put("userId", user);
    body.put("text", text);
    body.put("subject", subject);
    body.put("predicate", predicate);
    body.put("object", object);
    if (validFrom != null) {
      body.put("validFrom", validFrom);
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

  private List<String> rebuild(String user) throws Exception {
    var response =
        mvc.perform(
                post("/api/v1/memories/trunks")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("userId", user))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var ids = new ArrayList<String>();
    json.readTree(response).path("data").forEach(id -> ids.add(id.asString()));
    return ids;
  }

  /** The segment's trunks valid far in the future: the current ones. */
  private List<JsonNode> currentTrunks(String user) throws Exception {
    var response =
        mvc.perform(get("/api/v1/records").param("userId", user).param("validAt", FAR_FUTURE))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var out = new ArrayList<JsonNode>();
    json.readTree(response)
        .path("data")
        .forEach(
            record -> {
              if ("trunk".equals(record.path("memoryType").asString())) {
                out.add(record);
              }
            });
    return out;
  }

  private static List<String> derivedFrom(JsonNode trunk) {
    var named = trunk.path("metadata").path("derivedFrom").asString();
    return named.isBlank() ? List.of() : List.of(named.split(","));
  }

  private static String anchor(JsonNode trunk) {
    return trunk.path("metadata").path("trunkAnchor").asString();
  }

  /** Igor's spouse and her death place; returns {spouse id, death id}. */
  private String[] family(String user) throws Exception {
    var spouse =
        claim(
            user,
            "Igor of Kiev married Olga of Kiev.",
            "igor-of-kiev",
            "spouse",
            "Olga of Kiev",
            null);
    var death =
        claim(user, "Olga of Kiev died in Rodez.", "olga-of-kiev", "death-place", "Rodez", null);
    return new String[] {spouse, death};
  }

  /** No current trunk cites or states the removed claim, the spouse claim stays covered. */
  private void assertForgetSafe(String user, List<String> before, String spouse, String death)
      throws Exception {
    var trunks = currentTrunks(user);
    var cited = new HashSet<String>();
    for (var trunk : trunks) {
      cited.addAll(derivedFrom(trunk));
      assertThat(
              states(
                  trunk.path("text").asString(),
                  anchor(trunk),
                  "olga-of-kiev",
                  "death-place",
                  "Rodez"))
          .as("current trunk %s narrates the removed claim", trunk.path("id").asString())
          .isFalse();
    }
    assertThat(cited).doesNotContain(death).contains(spouse);
    if (before != null) {
      assertThat(trunks)
          .extracting(trunk -> trunk.path("id").asString())
          .doesNotContainAnyElementsOf(before);
      assertThat(trunks).extracting(TrunkForgetSafetyHttpTest::anchor).contains("igor-of-kiev");
    }
  }

  @Test
  void aDeletedClaimLeavesNoCurrentTrunkCitingOrNarratingItAndARebuildKeepsItThatWay()
      throws Exception {
    var user = "trunk-delete";
    var ids = family(user);
    var before = rebuild(user);
    assertThat(currentTrunks(user)).anyMatch(trunk -> derivedFrom(trunk).contains(ids[1]));

    mvc.perform(delete("/api/v1/memories/semantic/" + ids[1]).param("userId", user))
        .andExpect(status().isOk());

    assertForgetSafe(user, before, ids[0], ids[1]);
    rebuild(user);
    assertForgetSafe(user, null, ids[0], ids[1]);
  }

  @Test
  void aForgottenClaimLeavesNoCurrentTrunkCitingOrNarratingItAndARebuildKeepsItThatWay()
      throws Exception {
    var user = "trunk-forget";
    var ids = family(user);
    var before = rebuild(user);

    var preview =
        mvc.perform(
                post("/api/v1/memories/forget/preview")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of("userId", user, "predicate", "death-place"))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var previewId = json.readTree(preview).path("data").path("previewId").asString();
    mvc.perform(
            post("/api/v1/memories/forget/apply")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", user, "previewId", previewId, "authority", "HUMAN"))))
        .andExpect(status().isOk());

    assertForgetSafe(user, before, ids[0], ids[1]);
    rebuild(user);
    assertForgetSafe(user, null, ids[0], ids[1]);
  }

  @Test
  void aClaimWhoseReplacementWasDeletedIsNarratedWithoutAnEndTimeAndStaysClosed() throws Exception {
    var user = "trunk-end-hidden";
    var olga =
        claim(
            user,
            "Igor of Kiev married Olga of Kiev.",
            "igor-of-kiev",
            "spouse",
            "Olga of Kiev",
            "2020-01-01T00:00:00Z");
    var nadia =
        claim(
            user,
            "Igor of Kiev married Nadia of Kiev.",
            "igor-of-kiev",
            "spouse",
            "Nadia of Kiev",
            "2021-06-01T00:00:00Z");
    rebuild(user);
    assertThat(currentTrunks(user))
        .extracting(trunk -> trunk.path("text").asString())
        .anyMatch(text -> text.contains("Olga of Kiev [until 2021-06-01T00:00:00Z]"));

    mvc.perform(delete("/api/v1/memories/semantic/" + nadia).param("userId", user))
        .andExpect(status().isOk());

    for (var round = 0; round < 2; round++) {
      var igor =
          currentTrunks(user).stream()
              .filter(trunk -> "igor-of-kiev".equals(anchor(trunk)))
              .findFirst()
              .orElseThrow();
      assertThat(igor.path("text").asString())
          .contains("spouse: Olga of Kiev [not current]")
          .doesNotContain("[until", "Nadia");
      assertThat(derivedFrom(igor)).containsExactly(olga);
      rebuild(user); // and a later rebuild narrates it the same way
    }
    // The earlier claim stays closed: it is not among the records valid now.
    var current =
        mvc.perform(get("/api/v1/records").param("userId", user).param("validAt", FAR_FUTURE))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var ids = new HashSet<String>();
    json.readTree(current).path("data").forEach(r -> ids.add(r.path("id").asString()));
    assertThat(ids).doesNotContain(olga, nadia);
  }

  @Test
  void aClaimWhoseReplacementStandsKeepsItsEndTime() throws Exception {
    var user = "trunk-end-shown";
    claim(
        user,
        "Igor of Kiev married Olga of Kiev.",
        "igor-of-kiev",
        "spouse",
        "Olga of Kiev",
        "2020-01-01T00:00:00Z");
    claim(
        user,
        "Igor of Kiev married Nadia of Kiev.",
        "igor-of-kiev",
        "spouse",
        "Nadia of Kiev",
        "2021-06-01T00:00:00Z");
    var birth =
        claim(
            user,
            "Igor of Kiev was born in Novgorod.",
            "igor-of-kiev",
            "birth-place",
            "Novgorod",
            "2019-01-01T00:00:00Z");
    rebuild(user);

    mvc.perform(delete("/api/v1/memories/semantic/" + birth).param("userId", user))
        .andExpect(status().isOk());

    assertThat(currentTrunks(user))
        .extracting(trunk -> trunk.path("text").asString())
        .anyMatch(
            text ->
                text.contains(
                    "spouse: Olga of Kiev [until 2021-06-01T00:00:00Z], then Nadia of Kiev"
                        + " [current]"))
        .noneMatch(text -> text.contains("Novgorod"));
  }

  /**
   * #267, the supersede path: a trunk written before a claim was superseded must not keep narrating
   * the superseded version as current. Superseded by a stated correction (a later claim with the
   * same subject and predicate) or by an update ({@code PUT}, which keeps the claim and replaces
   * the text), the trunk that cited the claim is retired and written again citing the version that
   * replaced it; after a correction the earlier value is no longer narrated as current and the new
   * one is. The claim beside it stays covered, and a later rebuild agrees.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"correction", "update"})
  void aSupersededClaimIsNotNarratedAsCurrentByATrunkWrittenBeforeIt(String how) throws Exception {
    var user = "trunk-supersede-" + how;
    var olga =
        claim(
            user,
            "Igor of Kiev married Olga of Kiev.",
            "igor-of-kiev",
            "spouse",
            "Olga of Kiev",
            "2020-01-01T00:00:00Z");
    var birth =
        claim(
            user,
            "Igor of Kiev was born in Novgorod.",
            "igor-of-kiev",
            "birth-place",
            "Novgorod",
            "2019-01-01T00:00:00Z");
    var before = rebuild(user);
    assertThat(currentTrunks(user))
        .extracting(trunk -> trunk.path("text").asString())
        .anyMatch(text -> text.contains("spouse: Olga of Kiev [current]"));

    String nadia;
    if (how.equals("correction")) {
      nadia =
          claim(
              user,
              "Igor of Kiev married Nadia of Kiev.",
              "igor-of-kiev",
              "spouse",
              "Nadia of Kiev",
              "2021-06-01T00:00:00Z");
    } else {
      var body = new LinkedHashMap<String, Object>();
      body.put("memoryType", "semantic");
      body.put("authority", "HUMAN");
      body.put("userId", user);
      body.put("text", "Igor of Kiev wed Olga of Kiev in Kiev.");
      var response =
          mvc.perform(
                  org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                          "/api/v1/memories/semantic/" + olga)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(json.writeValueAsString(body)))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();
      nadia = json.readTree(response).path("data").path("id").asString();
    }
    assertThat(nadia).isNotEqualTo(olga);

    for (var round = 0; round < 2; round++) {
      var trunks = currentTrunks(user);
      assertThat(trunks)
          .as("round %d", round)
          .extracting(trunk -> trunk.path("text").asString())
          .anyMatch(text -> text.contains("birth-place: Novgorod [current]"));
      if (how.equals("correction")) {
        assertThat(trunks)
            .as("round %d: no current trunk narrates the superseded value as current", round)
            .extracting(trunk -> trunk.path("text").asString())
            .noneMatch(text -> text.contains("Olga of Kiev [current]"))
            .anyMatch(text -> text.contains("Nadia of Kiev [current]"));
      }
      var cited = new HashSet<String>();
      trunks.forEach(trunk -> cited.addAll(derivedFrom(trunk)));
      assertThat(cited).as("round %d", round).contains(nadia, birth);
      if (round == 0) {
        assertThat(trunks)
            .extracting(trunk -> trunk.path("id").asString())
            .doesNotContainAnyElementsOf(before);
      }
      rebuild(user);
    }
  }

  /**
   * A rebuild over claims that did not change leaves its trunks current. The previous generation is
   * retired at the instant the new one starts; retired any later, it is still valid at the new
   * trunks' start, so each new trunk is its exact duplicate and nothing is admitted.
   */
  @Test
  void aRebuildOverUnchangedClaimsLeavesTheTrunksCurrent() throws Exception {
    var user = "trunk-rebuild-twice";
    var ids = family(user);
    rebuild(user);
    var first = currentTrunks(user);
    assertThat(first).isNotEmpty();

    rebuild(user);

    var second = currentTrunks(user);
    assertThat(second).hasSameSizeAs(first);
    assertThat(second)
        .extracting(trunk -> trunk.path("id").asString())
        .doesNotContainAnyElementsOf(first.stream().map(t -> t.path("id").asString()).toList());
    var cited = new HashSet<String>();
    second.forEach(trunk -> cited.addAll(derivedFrom(trunk)));
    assertThat(cited).contains(ids[0], ids[1]);
  }

  /** E128's strict check: a property line with this subject and predicate carries the object. */
  static boolean states(
      String narrative, String anchor, String subject, String predicate, String object) {
    var lines = narrative.split("\n");
    for (var i = 1; i < lines.length; i++) {
      var line = lines[i];
      if (!line.startsWith("  ") || !line.contains(": ")) {
        continue;
      }
      var body = line.substring(2);
      var head = body.substring(0, body.indexOf(": "));
      var space = head.lastIndexOf(' ');
      var lineSubject =
          space < 0 ? anchor : head.substring(0, space).toLowerCase(Locale.ROOT).replace(' ', '-');
      var linePredicate = space < 0 ? head : head.substring(space + 1);
      if (!lineSubject.equals(subject) || !linePredicate.equals(predicate)) {
        continue;
      }
      for (var value : body.substring(body.indexOf(": ") + 2).split(", then ", -1)) {
        if (value.replaceFirst(" \\[[^\\]]*\\]$", "").equals(object)) {
          return true;
        }
      }
    }
    return false;
  }
}
