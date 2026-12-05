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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.facade.Memory;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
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
 * The trust audit (#515 review) decodes every record, history included, so its cost grows with the
 * store. It ran while the server's beans were created, so a large store held start-up for it
 * (#529). It now runs on its own thread after start-up, and {@code /api/v1/config} reports {@code
 * trust.raisedWithoutCredentialAtStart} as {@code pending} until it is done, never a number it has
 * not counted.
 *
 * <p>The audit's thread comes from the {@code trustAuditThreads} factory; this test's factory is a
 * real one whose thread waits for the test before it runs the count. The context loading at all
 * while that thread waits is the proof that start-up does not wait for the audit.
 */
@SpringBootTest(properties = {"memory.server.facts.enabled=false"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrustAuditStartupHttpTest {

  private static final CountDownLatch RELEASE = new CountDownLatch(1);

  @TestConfiguration
  static class HeldAudit {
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

    /** Threads that wait for the test before running what they were given. */
    @Bean(name = "trustAuditThreads")
    ThreadFactory trustAuditThreads() {
      return task ->
          Thread.ofPlatform()
              .daemon()
              .name("trust-audit-held")
              .unstarted(
                  () -> {
                    try {
                      RELEASE.await();
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return;
                    }
                    task.run();
                  });
    }
  }

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;

  private String reported() throws Exception {
    var body = mvc.perform(get("/api/v1/config")).andReturn().getResponse().getContentAsString();
    return JSON.readTree(body).path("data").path("trust.raisedWithoutCredentialAtStart").asString();
  }

  @Test
  void startUpDoesNotWaitForTheAuditAndConfigSaysPendingUntilItHasCounted() throws Exception {
    assertThat(reported()).as("the audit has not run: no number yet").isEqualTo("pending");

    // A record raised before trust was bound to a credential, written straight into the engine
    // (no route the server serves writes one), while the audit is still waiting.
    var scope = MemoryScope.of("acme", "lee");
    memory
        .engine()
        .remember(
            MemoryRecord.create(
                "legacy",
                scope,
                "semantic",
                "Lee's manager is Priya.",
                Map.of(Trust.TRUST_KEY, "AUTHORITATIVE", "authority", "HUMAN"),
                Instant.parse("2026-01-01T00:00:00Z")),
            new float[] {1, 0, 0, 0, 0, 0, 0, 0});
    assertThat(reported()).isEqualTo("pending");

    RELEASE.countDown();
    var deadline = Instant.now().plus(Duration.ofSeconds(30));
    var value = reported();
    while (value.equals("pending") && Instant.now().isBefore(deadline)) {
      Thread.sleep(20);
      value = reported();
    }
    assertThat(value).as("the count, once taken").isEqualTo("1");
  }
}
