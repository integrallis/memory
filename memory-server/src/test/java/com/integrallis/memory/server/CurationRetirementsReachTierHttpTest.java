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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * #567 over HTTP: what deduplication and lifecycle maintenance retire reaches the consolidation
 * tiers, as a forget's or a deletion's does. A section that condensed a retired restatement or a
 * stale episode is re-derived without it, and no source sits in more than one current section.
 *
 * <p>The duplicate-merge stand-in rule (#532) holds: a merged copy whose survivor is current
 * changes nothing derived, so the survivor's content stays in exactly one current section,
 * whichever section condensed the copy. The derived-source policy is {@code flag}, under which the
 * store's own cascade leaves what was derived from a merged copy alone.
 *
 * <p>The summariser is a toy that joins its inputs ({@link EngineWritesReachTierHttpTest.Toys}), so
 * a section's text is exactly what reached the tier. The section size is two and the arc size is
 * out of reach.
 */
@SpringBootTest(
    properties = {
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=50",
      "memory.server.facts.enabled=false",
      "memory.server.derived.on-source-retired=flag"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EngineWritesReachTierHttpTest.Toys.class)
class CurationRetirementsReachTierHttpTest {

  @Autowired MockMvc mvc;

  private final ObjectMapper json = new ObjectMapper();

  private JsonNode data(RequestBuilder request) throws Exception {
    var body = mvc.perform(request).andReturn().getResponse().getContentAsString();
    return json.readTree(body).path("data");
  }

  private String remember(String user, String text, String... more) throws Exception {
    var body = new HashMap<String, String>();
    body.putAll(
        Map.of("userId", user, "memoryType", "episodic", "authority", "HUMAN", "text", text));
    for (var i = 0; i + 1 < more.length; i += 2) {
      body.put(more[i], more[i + 1]);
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

  private JsonNode maintain(String user, boolean deduplicate) throws Exception {
    return data(
        post("/api/v1/memories/maintenance")
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                json.writeValueAsString(
                    Map.of("userId", user, "deduplicate", Boolean.toString(deduplicate)))));
  }

  /** The current {@code summary.section} records of the user's segment. */
  private List<JsonNode> sections(String user) throws Exception {
    var now = Instant.now().toString();
    var out = new ArrayList<JsonNode>();
    data(get("/api/v1/records").param("userId", user).param("validAt", now).param("knownAt", now))
        .forEach(
            r -> {
              if ("summary.section".equals(r.path("memoryType").asString())) {
                out.add(r);
              }
            });
    return out;
  }

  private List<String> sectionTexts(String user) throws Exception {
    return sections(user).stream().map(r -> r.path("text").asString()).toList();
  }

  /** Every source id the current sections condense, once per section that condenses it. */
  private List<String> condensed(String user) throws Exception {
    var out = new ArrayList<String>();
    for (var section : sections(user)) {
      out.addAll(List.of(section.path("metadata").path("derivedFrom").asString().split(",")));
    }
    return out;
  }

  /** How many times {@code text} occurs across the current sections' texts. */
  private int occurrences(String user, String text) throws Exception {
    var count = 0;
    for (var section : sectionTexts(user)) {
      for (var at = section.indexOf(text); at >= 0; at = section.indexOf(text, at + 1)) {
        count++;
      }
    }
    return count;
  }

  /**
   * The issue's own test: a section over two restatements, deduplicated, reflects only the
   * survivor.
   */
  @Test
  void aSectionOverTwoRestatementsReflectsOnlyTheSurvivorOnceDeduplicated() throws Exception {
    var user = "cur-dedup-one";
    var survivor = remember(user, "I moved to Lisbon last spring.");
    var copy = remember(user, "I moved to Lisbon, last spring!");
    assertThat(condensed(user)).containsExactlyInAnyOrder(survivor, copy);

    assertThat(maintain(user, true).path("deduplication").path("retired").asInt()).isEqualTo(1);

    assertThat(condensed(user)).as("sources of the current sections").containsExactly(survivor);
    assertThat(occurrences(user, "Lisbon")).as("current sections carrying Lisbon").isEqualTo(1);
  }

  /**
   * The copy and its survivor in different sections: the copy's section is re-derived without it,
   * and the survivor, which another section already condenses, is not condensed a second time
   * (#532: the merge changed nothing derived, so the survivor's content stays where it was).
   */
  @Test
  void aCopyInAnotherSectionLeavesItAndTheSurvivorIsCondensedOnce() throws Exception {
    var user = "cur-dedup-two";
    var survivor = remember(user, "I moved to Lisbon last spring.");
    var bike = remember(user, "I bought a red bike for commuting.");
    var copy = remember(user, "I moved to Lisbon, last spring!");
    var chess = remember(user, "I play chess on Fridays.");
    assertThat(sections(user)).hasSize(2);

    assertThat(maintain(user, true).path("deduplication").path("retired").asInt()).isEqualTo(1);

    assertThat(condensed(user))
        .as("sources of the current sections")
        .doesNotContain(copy)
        .doesNotHaveDuplicates()
        .containsExactlyInAnyOrder(survivor, bike, chess);
    assertThat(occurrences(user, "Lisbon")).as("current sections carrying Lisbon").isEqualTo(1);
  }

  /** Maintenance retires a stale episode; the section that condensed it is re-derived. */
  @Test
  void aMaintenanceRetirementRederivesTheSectionThatCondensedIt() throws Exception {
    var user = "cur-stale";
    var stale = remember(user, "I moved to Lisbon last spring.", "staleAfter", "2000-01-01");
    var bike = remember(user, "I bought a red bike for commuting.");
    assertThat(condensed(user)).containsExactlyInAnyOrder(stale, bike);

    assertThat(maintain(user, false).path("stale").asInt()).isEqualTo(1);

    assertThat(sectionTexts(user))
        .as("current sections after maintenance retired the stale episode")
        .noneMatch(text -> text.contains("Lisbon"))
        .anyMatch(text -> text.contains("red bike"));
    assertThat(condensed(user)).containsExactly(bike);
  }
}
