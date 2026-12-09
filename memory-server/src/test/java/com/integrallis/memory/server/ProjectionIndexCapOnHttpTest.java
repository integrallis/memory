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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.facade.Memory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * {@code memory.server.projection.index-max-entries=200} (#135), through the server: /api/v1/config
 * reports it, and over 10,000 memories the served {@code MEMORY.md} stays within 200 lines and
 * 25,000 bytes (the loader ceilings #135's 2026-11-07 comment cites), lists the most recent
 * memories, links the overflow page, and a memory it leaves out is still found by an HTTP search.
 * The off arm is {@link ProjectionIndexCapOffHttpTest}.
 */
@SpringBootTest(
    properties = {
      ProjectionIndexCapFixture.NO_FACTS,
      "memory.server.projection.index-max-entries=200"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProjectionIndexCapOnHttpTest {

  @TestConfiguration
  static class Vectors {
    @Bean
    Embedder embedder() {
      return ProjectionIndexCapFixture.embedder();
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;
  @Autowired private ObjectMapper json;

  @Test
  void configReportsTheCap() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data['projection.indexMaxEntries']").value("200"));
  }

  @Test
  void tenThousandMemoriesRenderAnIndexWithinTheCeilingsAndTheRestStaySearchable()
      throws Exception {
    var user = "cap-on";
    ProjectionIndexCapFixture.remember(memory, user, 10_000);

    var index = ProjectionIndexCapFixture.file(mvc, user, "MEMORY.md");
    assertThat(ProjectionIndexCapFixture.lines(index)).isLessThanOrEqualTo(200);
    assertThat(ProjectionIndexCapFixture.bytes(index)).isLessThanOrEqualTo(25_000);
    assertThat(index).contains("(n-9999.md)").doesNotContain("(n-0.md)");
    assertThat(index).contains("[More memories](MORE-0.md)");
    assertThat(ProjectionIndexCapFixture.file(mvc, user, "MORE-0.md")).contains("Note ");

    assertThat(ProjectionIndexCapFixture.search(mvc, json, user, ProjectionIndexCapFixture.text(0)))
        .as("a memory MEMORY.md leaves out is reachable by search")
        .contains("n-0");
  }
}
