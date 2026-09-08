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
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Choosing the vectors index actually installs it — asserted on the engine, not on the property.
 *
 * <p>This project has paid for the alternative. A property said {@code MEMORY_RERANK=true} and the
 * jar had no reranker in it; five hours and two thousand model calls compared a baseline against
 * itself. An index setting is worse, because brute force and ANN return <em>almost</em> the same
 * answers: a run that believed it was measuring the vectors index while running brute force would
 * produce entirely plausible numbers.
 */
@SpringBootTest(properties = {"memory.server.index=vectors", "memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class VectorsIndexTest {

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

  @Test
  void theRunningServerIsActuallyOnTheVectorsIndex(@Autowired Memory memory) throws Exception {
    // Asked of the engine's own object graph, which is the only thing that cannot be wrong.
    assertThat(memory.engine().describeSeams())
        .as("the engine's own report of what is installed, not the property that asked for it")
        .contains("index=" + VectorCollectionIndex.class.getSimpleName());
    // /config reports the engine's own class, not the property that asked for it. The two
    // desynchronised the moment the default flipped, which is why the endpoint stopped reading
    // the property at all.
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.index", is("VectorCollectionIndex")));
  }
}
