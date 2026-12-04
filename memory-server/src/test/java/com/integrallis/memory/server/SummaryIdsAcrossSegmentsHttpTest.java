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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * #500 over HTTP, with ids no caller chose. The summary tier numbers its summaries per segment, so
 * every user whose memories consolidate gets a section {@code sum-s1}. The vector and text indexes
 * keyed entries by that bare id: the second user's summary replaced the first user's entry, so the
 * first user's search could not find their own summary, and erasing the first user deleted the
 * entry the second user's search needed. Run on both indexes the server offers.
 */
class SummaryIdsAcrossSegmentsHttpTest {

  @TestConfiguration
  static class Toys {
    /** Summaries, and the query "summary", on axis 0; every other text on one of axes 1 to 7. */
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          if (text.startsWith("SUMMARY") || text.equals("summary")) {
            v[0] = 1;
          } else {
            v[1 + Math.floorMod(text.hashCode(), 7)] = 1;
          }
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> "SUMMARY<" + String.join(" | ", texts) + ">";
    }
  }

  abstract static class Fixture {

    abstract String expectedIndex();

    @Autowired MockMvc mvc;
    final ObjectMapper json = new ObjectMapper();

    void remember(String user, String text) throws Exception {
      var body = new LinkedHashMap<String, Object>();
      body.put("userId", user);
      body.put("memoryType", "semantic");
      body.put("authority", "HUMAN");
      body.put("text", text);
      mvc.perform(
              post("/api/v1/memories")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(json.writeValueAsString(body)))
          .andExpect(status().isCreated());
    }

    void consolidate(String user) throws Exception {
      mvc.perform(
              post("/api/v1/memories/consolidate")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(json.writeValueAsString(Map.of("userId", user))))
          .andExpect(status().isOk());
    }

    /** The ids of the user's summary records, as the record listing reports them. */
    List<String> summaryIds(String user) throws Exception {
      var body =
          mvc.perform(get("/api/v1/records").param("userId", user))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();
      var ids = new ArrayList<String>();
      for (var record : json.readTree(body).path("data")) {
        if (record.path("memoryType").asString().startsWith("summary.")) {
          ids.add(record.path("id").asString());
        }
      }
      return ids;
    }

    List<String> search(String user) throws Exception {
      var body =
          mvc.perform(
                  post("/api/v1/memories/search")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(
                          json.writeValueAsString(
                              Map.of("query", "summary", "userId", user, "limit", 5))))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();
      var texts = new ArrayList<String>();
      for (var hit : json.readTree(body).path("data")) {
        texts.add(hit.path("text").asString());
      }
      return texts;
    }

    void erase(String user) throws Exception {
      mvc.perform(
              post("/api/v1/admin/erasure")
                  .header("X-Erasure-Credential", "correct-horse")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      """
                      {"tenantId":"default","subjectId":"%s","requestId":"DSAR-500-%s",\
                      "issuedBy":"dpo@acme","confirmSegment":"default/%s","dryRun":false}"""
                          .formatted(user, user, user)))
          .andExpect(status().isOk());
    }

    @Test
    void eachUserFindsTheirOwnSummaryAndKeepsItWhenAnotherUserIsErased() throws Exception {
      var config =
          json.readTree(
              mvc.perform(get("/api/v1/config"))
                  .andExpect(status().isOk())
                  .andReturn()
                  .getResponse()
                  .getContentAsString());
      assertThat(config.path("data").path("index").asString()).isEqualTo(expectedIndex());

      for (var user : List.of("ada", "bea")) {
        remember(user, "Note one from " + user + " about the lease.");
        remember(user, "Note two from " + user + " about the lease.");
        consolidate(user);
      }
      // The precondition that makes this #500: the server gave both users the same summary id.
      assertThat(summaryIds("ada")).as("ada's summary ids").contains("sum-s1");
      assertThat(summaryIds("bea")).as("bea's summary ids").contains("sum-s1");

      assertThat(search("ada"))
          .as("ada's search for her own summary")
          .anyMatch(text -> text.startsWith("SUMMARY<Note one from ada"));
      assertThat(search("bea"))
          .as("bea's search for her own summary")
          .anyMatch(text -> text.startsWith("SUMMARY<Note one from bea"));

      erase("ada");
      assertThat(search("ada")).as("ada after her erasure").isEmpty();
      assertThat(search("bea"))
          .as("bea's summary after ada's erasure, with no restart")
          .anyMatch(text -> text.startsWith("SUMMARY<Note one from bea"));
    }
  }

  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=vectors",
        "memory.server.consolidation.enabled=true",
        "memory.server.consolidation.section-size=2",
        "memory.server.erasure.enabled=true",
        "memory.server.erasure.shared-secret=correct-horse",
        "memory.server.facts.enabled=false"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  class OnTheVectorsIndex extends Fixture {
    @Override
    String expectedIndex() {
      return "VectorCollectionIndex";
    }
  }

  @Nested
  @SpringBootTest(
      properties = {
        "memory.server.index=brute",
        "memory.server.consolidation.enabled=true",
        "memory.server.consolidation.section-size=2",
        "memory.server.erasure.enabled=true",
        "memory.server.erasure.shared-secret=correct-horse",
        "memory.server.facts.enabled=false"
      })
  @AutoConfigureMockMvc
  @ActiveProfiles("test")
  @Import(Toys.class)
  class OnTheExactScan extends Fixture {
    @Override
    String expectedIndex() {
      return "BruteForceVectorIndex";
    }
  }
}
