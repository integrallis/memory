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

import com.integrallis.memory.api.inference.Embedder;
import java.util.concurrent.ThreadFactory;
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
 * #537 item 1: the trust audit's thread failing to start (the JVM cannot create a native thread)
 * leaves {@code trust.raisedWithoutCredentialAtStart} at {@code failed}, never {@code pending}
 * forever, and the failure does not escape the {@code ApplicationReadyEvent} listener: the server
 * keeps serving. On main the error escaped the listener and the context did not load.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrustAuditThreadFailureHttpTest {

  @TestConfiguration
  static class NoThreads {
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

    /** A thread the JVM cannot start, as when it is out of native threads. */
    @Bean(name = "trustAuditThreads")
    ThreadFactory trustAuditThreads() {
      return task ->
          new Thread(task) {
            @Override
            public synchronized void start() {
              throw new OutOfMemoryError("unable to create native thread");
            }
          };
    }
  }

  @Autowired private MockMvc mvc;

  @Test
  void theServerKeepsServingAndConfigSaysFailed() throws Exception {
    var body = mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString();
    assertThat(
            new ObjectMapper()
                .readTree(body)
                .path("data")
                .path("trust.raisedWithoutCredentialAtStart")
                .asString())
        .isEqualTo("failed");
  }
}
