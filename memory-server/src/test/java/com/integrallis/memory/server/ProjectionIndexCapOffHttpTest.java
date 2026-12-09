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

/**
 * The off arm of {@link ProjectionIndexCapOnHttpTest}: {@code
 * memory.server.projection.index-max-entries} unset, so /api/v1/config reports 0 and the served
 * {@code MEMORY.md} lists every one of 300 memories, past 200 lines, with no overflow page.
 */
@SpringBootTest(properties = {ProjectionIndexCapFixture.NO_FACTS})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProjectionIndexCapOffHttpTest {

  @TestConfiguration
  static class Vectors {
    @Bean
    Embedder embedder() {
      return ProjectionIndexCapFixture.embedder();
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;

  @Test
  void configReportsTheCapOff() throws Exception {
    mvc.perform(get("/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data['projection.indexMaxEntries']").value("0"));
  }

  @Test
  void everyMemoryIsListed() throws Exception {
    var user = "cap-off";
    ProjectionIndexCapFixture.remember(memory, user, 300);

    var index = ProjectionIndexCapFixture.file(mvc, user, "MEMORY.md");
    assertThat(index).contains("(n-0.md)").contains("(n-299.md)").doesNotContain("MORE-0.md");
    assertThat(ProjectionIndexCapFixture.lines(index)).isGreaterThan(300);
  }
}
