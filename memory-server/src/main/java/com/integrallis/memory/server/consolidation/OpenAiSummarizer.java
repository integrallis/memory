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
package com.integrallis.memory.server.consolidation;

import com.integrallis.memory.api.inference.Summarizer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import tools.jackson.databind.ObjectMapper;

/**
 * A hosted-model {@link Summarizer} over the chat completions API.
 *
 * <p>The consolidation tier's quality ceiling is the summarizer's quality, so the server's default
 * tier for it is a hosted model while the local generation models grow into the job — measured on
 * the benchmark, like every other model choice. Only the summary text leaves the process;
 * embeddings and storage stay local.
 */
public final class OpenAiSummarizer implements Summarizer {

  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
  private final ObjectMapper mapper = new ObjectMapper();
  private final String model;
  private final String key;

  public OpenAiSummarizer(String model) {
    this.model = model;
    this.key = System.getenv("OPENAI_API_KEY");
    if (key == null || key.isBlank()) {
      throw new IllegalStateException(
          "OPENAI_API_KEY is not set; consolidation with a hosted summarizer cannot run");
    }
  }

  @Override
  public String summarize(List<String> texts, String instruction) {
    // One transient-failure retry: a single hosted-API hiccup must not fail a whole flush.
    try {
      return summarizeOnce(texts, instruction);
    } catch (IllegalStateException first) {
      try {
        Thread.sleep(2000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw first;
      }
      return summarizeOnce(texts, instruction);
    }
  }

  private String summarizeOnce(List<String> texts, String instruction) {
    var body = mapper.createObjectNode();
    body.put("model", model);
    body.put("temperature", 0.0);
    var messages = body.putArray("messages");
    var system = messages.addObject();
    system.put("role", "system");
    system.put("content", "You are a faithful summarizer inside a memory system. " + instruction);
    var user = messages.addObject();
    user.put("role", "user");
    user.put("content", String.join("\n\n---\n\n", texts));

    try {
      var request =
          HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/chat/completions"))
              .header("Authorization", "Bearer " + key)
              .header("Content-Type", "application/json")
              .timeout(Duration.ofSeconds(180))
              .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
              .build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        throw new IllegalStateException(
            "summarizer call failed: HTTP " + response.statusCode() + " " + response.body());
      }
      return mapper
          .readTree(response.body())
          .path("choices")
          .get(0)
          .path("message")
          .path("content")
          .asString();
    } catch (java.io.IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw new IllegalStateException("summarizer call failed", e);
    }
  }
}
