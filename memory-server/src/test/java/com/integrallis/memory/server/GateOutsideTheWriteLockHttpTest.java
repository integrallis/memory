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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * With the typed decision gate on (#69), a request waiting on its classification holds no lock
 * other requests need: another user's write and a search both answer while it is pending.
 */
@SpringBootTest(properties = "memory.server.admission.decision-gate.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Timeout(60)
class GateOutsideTheWriteLockHttpTest {

  static final CountDownLatch ENTERED = new CountDownLatch(1);
  static final CountDownLatch RELEASE = new CountDownLatch(1);
  static final CountDownLatch PUT_ENTERED = new CountDownLatch(1);
  static final CountDownLatch PUT_RELEASE = new CountDownLatch(1);

  /** Blocks on the latch while classifying the claim that says "Bob". */
  static final class Blocking implements TypedDecisionGate {
    @Override
    public Result classify(MemoryRecord candidate, MemoryRecord incumbent) {
      if (candidate.content().contains("Bob")) {
        ENTERED.countDown();
        try {
          RELEASE.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      if (candidate.content().contains("Dana")) {
        PUT_ENTERED.countDown();
        try {
          PUT_RELEASE.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return new Result(Decision.NEW, 0.99);
    }
  }

  @TestConfiguration
  static class Toys {
    @Bean
    TypedDecisionGate blocking() {
      return new Blocking();
    }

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
  private final ObjectMapper json = new ObjectMapper();

  private int send(String path, Map<String, Object> body) {
    try {
      return mvc.perform(
              post(path)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(json.writeValueAsString(body)))
          .andReturn()
          .getResponse()
          .getStatus();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void anUpdatesClassificationDoesNotHoldTheWriteLock() throws Exception {
    var pool = Executors.newVirtualThreadPerTaskExecutor();
    try {
      var created =
          mvc.perform(
                  post("/api/v1/memories")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(
                          json.writeValueAsString(claim("lock-c", "Carol", "Carol owns gamma."))))
              .andReturn()
              .getResponse()
              .getContentAsString();
      var id = json.readTree(created).path("data").path("id").asString();
      // A second current claim on the key (the gate answers NEW), so the update has an incumbent
      // to ask about once the version it replaces is closed.
      assertThat(send("/api/v1/memories", claim("lock-c", "Erin", "Erin also owns gamma.")))
          .isEqualTo(201);
      var pending =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return mvc.perform(
                          org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                                  "/api/v1/memories/semantic/" + id)
                              .contentType(MediaType.APPLICATION_JSON)
                              .content(
                                  json.writeValueAsString(
                                      Map.of(
                                          "userId", "lock-c",
                                          "memoryType", "semantic",
                                          "authority", "HUMAN",
                                          "text", "Dana owns gamma."))))
                      .andReturn()
                      .getResponse()
                      .getStatus();
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
              },
              pool);
      assertThat(PUT_ENTERED.await(10, TimeUnit.SECONDS)).as("the gate was consulted").isTrue();
      var other =
          CompletableFuture.supplyAsync(
              () -> send("/api/v1/memories", claim("lock-d", "Sam", "Sam owns gamma.")), pool);
      assertThat(other.get(10, TimeUnit.SECONDS)).isEqualTo(201);
      PUT_RELEASE.countDown();
      assertThat(pending.get(10, TimeUnit.SECONDS)).isEqualTo(200);
    } finally {
      PUT_RELEASE.countDown();
      pool.shutdownNow();
    }
  }

  private static Map<String, Object> claim(String user, String object, String text) {
    return Map.of(
        "userId", user,
        "memoryType", "semantic",
        "authority", "HUMAN",
        "subject", "project-alpha",
        "predicate", "owner",
        "object", object,
        "text", text);
  }

  @Test
  void anotherUsersWriteAndASearchAnswerWhileAClassificationIsPending() throws Exception {
    var pool = Executors.newVirtualThreadPerTaskExecutor();
    try {
      assertThat(send("/api/v1/memories", claim("lock-a", "Alice", "Alice owns alpha.")))
          .isEqualTo(201);
      var pending =
          CompletableFuture.supplyAsync(
              () -> send("/api/v1/memories", claim("lock-a", "Bob", "Bob owns alpha.")), pool);
      assertThat(ENTERED.await(10, TimeUnit.SECONDS)).as("the gate was consulted").isTrue();

      var other =
          CompletableFuture.supplyAsync(
              () -> send("/api/v1/memories", claim("lock-b", "Sam", "Sam owns alpha.")), pool);
      assertThat(other.get(10, TimeUnit.SECONDS)).isEqualTo(201);
      var search =
          CompletableFuture.supplyAsync(
              () ->
                  send(
                      "/api/v1/memories/search",
                      Map.of("userId", "lock-a", "query", "who owns alpha", "limit", 5)),
              pool);
      assertThat(search.get(10, TimeUnit.SECONDS)).isEqualTo(200);

      RELEASE.countDown();
      assertThat(pending.get(10, TimeUnit.SECONDS)).isEqualTo(201);
    } finally {
      RELEASE.countDown();
      pool.shutdownNow();
    }
  }
}
