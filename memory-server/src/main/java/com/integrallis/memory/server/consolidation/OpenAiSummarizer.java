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
import com.integrallis.memory.server.ModelSnapshots;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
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

  /** The system instruction's fixed opening, shared with {@link LocalSummarizer} (#134). */
  static final String SYSTEM = "You are a faithful summarizer inside a memory system. ";

  /** How the texts are joined into the user message, shared with {@link LocalSummarizer}. */
  static final String SEPARATOR = "\n\n---\n\n";

  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
  private final ObjectMapper mapper = new ObjectMapper();
  private final String model;
  private final String key;
  private final URI endpoint;
  private volatile String resolvedModel = "";
  private final AtomicInteger responseModelMismatches = new AtomicInteger();
  private final AtomicInteger calls = new AtomicInteger();

  public OpenAiSummarizer(String model) {
    this(model, System.getenv());
  }

  /**
   * @param model the vendor's dated snapshot id, without the {@code openai:} prefix
   * @param environment {@code OPENAI_API_KEY}, and {@code OPENAI_BASE_URL} when the API is not the
   *     vendor's (#252)
   */
  public OpenAiSummarizer(String model, java.util.Map<String, String> environment) {
    com.integrallis.memory.server.HostedModels.constructing();
    this.model = ModelSnapshots.requireDated(model, "memory.server.summarizer.model");
    this.key = environment.get("OPENAI_API_KEY");
    if (key == null || key.isBlank()) {
      throw new IllegalStateException(
          "OPENAI_API_KEY is not set; consolidation with a hosted summarizer cannot run");
    }
    this.endpoint =
        com.integrallis.memory.server.HostedModels.chatCompletions(environment, "Summarizer");
  }

  /** The pinned snapshot id. */
  public String model() {
    return model;
  }

  /** The id the vendor reported on the latest response; empty before the first. */
  /** How many hosted calls this stage has made since the server started (W1.8, #79). */
  public int calls() {
    return calls.get();
  }

  public String resolvedModel() {
    return resolvedModel;
  }

  /** Responses that reported a model other than the pinned one. */
  public int responseModelMismatches() {
    return responseModelMismatches.get();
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
    system.put("content", SYSTEM + instruction);
    var user = messages.addObject();
    user.put("role", "user");
    user.put("content", String.join(SEPARATOR, texts));

    try {
      var request =
          HttpRequest.newBuilder(endpoint)
              .header("Authorization", "Bearer " + key)
              .header("Content-Type", "application/json")
              .timeout(Duration.ofSeconds(180))
              .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
              .build();
      calls.incrementAndGet();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        // The refusal's body can carry the key (a masked tail, the whole key, a Bearer header).
        throw new IllegalStateException(
            "summarizer call failed: HTTP "
                + response.statusCode()
                + " "
                + com.integrallis.memory.server.KeyRedaction.redact(response.body(), key));
      }
      var root = mapper.readTree(response.body());
      var reported =
          ModelSnapshots.noteResponseModel("summarizer", model, root, responseModelMismatches);
      if (!reported.isEmpty()) {
        resolvedModel = reported;
      }
      return root.path("choices").get(0).path("message").path("content").asString();
    } catch (java.io.IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw new IllegalStateException("summarizer call failed", e);
    }
  }
}
