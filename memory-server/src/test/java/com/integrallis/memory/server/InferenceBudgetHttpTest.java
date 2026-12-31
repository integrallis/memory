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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.inference.ChatModel;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "memory.server.facts.enabled=true",
      "memory.facts.fail-on-error=false",
      "memory.server.inference.local-generation.workers=1",
      "memory.server.inference.local-generation.queue-capacity=1"
    })
@ActiveProfiles("test")
class InferenceBudgetHttpTest {
  @LocalServerPort int port;

  @Value("${memory.server.token}")
  String token;

  @Autowired InferenceBudget budget;
  @Autowired BlockingModel model;
  private static final JsonMapper JSON = JsonMapper.builder().build();

  static final class BlockingModel implements ChatModel {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final AtomicInteger calls = new AtomicInteger();

    public String id() {
      return "fixture";
    }

    public String complete(String system, String user, int cap) {
      calls.incrementAndGet();
      entered.countDown();
      try {
        if (!release.await(10, TimeUnit.SECONDS))
          throw new IllegalStateException("control timed out");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
      return "Ada | employer | one | Initech | Ada works at Initech.";
    }
  }

  @TestConfiguration
  static class Fixtures {
    @Bean
    BlockingModel blockingModel() {
      return new BlockingModel();
    }

    @Bean
    Embedder embedder() {
      return new Embedder() {
        public float[] embed(String text) {
          return new float[] {1};
        }

        public int dimension() {
          return 1;
        }
      };
    }

    @Bean
    @Primary
    LocalModels budgetTestModels(BlockingModel model) {
      return new LocalModels() {
        public ChatModel chat(String configured, int maxContextLength) {
          return model;
        }

        public Reranker reranker(String configured) {
          throw new AssertionError("not configured");
        }
      };
    }
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .timeout(Duration.ofSeconds(15))
        .header("Authorization", "Bearer " + token);
  }

  private HttpRequest remember(String user) {
    return request("/api/v1/memories")
        .header("Content-Type", "application/json")
        .POST(
            HttpRequest.BodyPublishers.ofString(
                "{\"memoryType\":\"semantic\",\"text\":\"Ada works at Initech.\",\"authority\":\"HUMAN\",\"userId\":\""
                    + user
                    + "\"}"))
        .build();
  }

  @Test
  @Timeout(25)
  void overloadIs503EvenWithLenientExtractionAndConfigShowsTheServingQueue() throws Exception {
    try (var http = HttpClient.newHttpClient()) {
      var first = http.sendAsync(remember("first"), HttpResponse.BodyHandlers.ofString());
      try {
        assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
        var second = http.sendAsync(remember("second"), HttpResponse.BodyHandlers.ofString());
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (budget.queued() != 1 && System.nanoTime() < deadline) Thread.sleep(5);
        assertThat(budget.queued()).isEqualTo(1);
        var config =
            JSON.readTree(
                    http.send(
                            request("/api/v1/config").GET().build(),
                            HttpResponse.BodyHandlers.ofString())
                        .body())
                .path("data");
        assertThat(config.path("localGenerationActive").asString()).isEqualTo("1");
        assertThat(config.path("localGenerationQueued").asString()).isEqualTo("1");
        var refused = http.send(remember("third"), HttpResponse.BodyHandlers.ofString());
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(503);
        assertThat(refused.body()).contains("capacity is full").doesNotContain("Initech");
        assertThat(model.calls).hasValue(1);
        model.release.countDown();
        assertThat(first.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(201);
        assertThat(second.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(201);
        assertThat(model.calls).hasValue(2);
      } finally {
        model.release.countDown();
      }
    }
  }
}
