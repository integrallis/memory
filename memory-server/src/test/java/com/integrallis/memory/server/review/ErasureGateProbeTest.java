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
package com.integrallis.memory.server.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;

/**
 * Review of #454: with erasure disabled, every method and path variant under /api/v1/admin/erasure
 * must answer exactly what a path this build does not have answers.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"memory.server.facts.enabled=false"})
@ActiveProfiles("test")
class ErasureGateProbeTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @LocalServerPort int port;

  @Value("${memory.server.token}")
  String token;

  HttpResponse<String> send(String method, String path) throws Exception {
    var b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer " + token)
            .header("Content-Type", "application/json");
    b.method(
        method,
        method.equals("GET") || method.equals("HEAD") || method.equals("OPTIONS")
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString("{}"));
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  @ParameterizedTest(name = "{0} {1}")
  @CsvSource({
    "GET,/api/v1/admin/erasure",
    "PUT,/api/v1/admin/erasure",
    "DELETE,/api/v1/admin/erasure",
    "PATCH,/api/v1/admin/erasure",
    "OPTIONS,/api/v1/admin/erasure",
    "HEAD,/api/v1/admin/erasure",
    "POST,/api/v1/admin/erasure/R1",
    "DELETE,/api/v1/admin/erasure/R1",
    "PUT,/api/v1/admin/erasure/R1",
    "OPTIONS,/api/v1/admin/erasure/R1",
    "HEAD,/api/v1/admin/erasure/R1",
    "POST,/api/v1/admin/erasure/",
    "POST,/api/v1/admin/erasure;x=1",
    "POST,/api/v1/admin/%65rasure",
    "POST,/API/v1/admin/erasure",
  })
  void aDisabledErasureRouteLooksLikeAnAbsentOne(String method, String path) throws Exception {
    var absent =
        send(method, path.replace("erasure", "nothing-here").replace("%65rasure", "nothing-here"));
    var gated = send(method, path);
    assertThat(gated.statusCode()).as("status").isEqualTo(absent.statusCode());
    assertThat(gated.headers().firstValue("Allow"))
        .as("Allow")
        .isEqualTo(absent.headers().firstValue("Allow"));
    // The body names the request's own path and the moment it was answered, so two different
    // paths can never be byte-identical (two requests to one unknown path are not either): the
    // shape is compared, with those two fields normalised.
    assertThat(shape(gated.body(), path)).as("body").isEqualTo(shape(absent.body(), path));
  }

  private static String shape(String body, String path) {
    return body.replaceAll("\"timestamp\":\"[^\"]*\"", "\"timestamp\":\"T\"")
        .replaceAll("\"path\":\"[^\"]*\"", "\"path\":\"P\"");
  }
}
