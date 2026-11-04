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
package com.integrallis.memory.server.rerank;

import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.server.ModelSnapshots;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.ObjectMapper;

/**
 * Listwise reranking over the chat completions API: the model sees the query and every numbered
 * candidate at once and answers with a ranked index list.
 *
 * <p>The engine's rerank stage tolerates invented, repeated and missing indices, so a malformed
 * model answer degrades to retrieval order instead of corrupting results. On any transport failure
 * this returns retrieval order for the same reason — a precision stage must never cost recall.
 */
public final class OpenAiReranker implements Reranker {

  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
  private final ObjectMapper mapper = new ObjectMapper();
  private final String model;
  private final String key;
  private final URI endpoint;
  private volatile String resolvedModel = "";
  private final AtomicInteger responseModelMismatches = new AtomicInteger();
  private final AtomicInteger calls = new AtomicInteger();

  public OpenAiReranker(String model) {
    this(model, System.getenv());
  }

  /**
   * @param model the vendor's dated snapshot id, without the {@code openai:} prefix
   * @param environment {@code OPENAI_API_KEY}, and {@code OPENAI_BASE_URL} when the API is not the
   *     vendor's (#252)
   */
  public OpenAiReranker(String model, java.util.Map<String, String> environment) {
    com.integrallis.memory.server.HostedModels.constructing();
    this.model = ModelSnapshots.requireDated(model, "memory.server.rerank.model");
    this.key = environment.get("OPENAI_API_KEY");
    if (key == null || key.isBlank()) {
      throw new IllegalStateException("OPENAI_API_KEY is not set; the hosted reranker cannot run");
    }
    this.endpoint =
        com.integrallis.memory.server.HostedModels.chatCompletions(environment, "Reranker");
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
  public List<Integer> rerank(String query, List<String> documents) {
    var numbered = new StringBuilder();
    for (var i = 0; i < documents.size(); i++) {
      var text = documents.get(i);
      numbered
          .append("[")
          .append(i)
          .append("] ")
          .append(text, 0, Math.min(text.length(), 1500))
          .append("\n\n");
    }
    var body = mapper.createObjectNode();
    body.put("model", model);
    body.put("temperature", 0.0);
    var messages = body.putArray("messages");
    var system = messages.addObject();
    system.put("role", "system");
    system.put(
        "content",
        "You rank passages by relevance to a query. Answer with ONLY a JSON array of the passage"
            + " indices, most relevant first, e.g. [2,0,5]. Include every index exactly once.");
    var user = messages.addObject();
    user.put("role", "user");
    user.put("content", "Query: " + query + "\n\nPassages:\n" + numbered);

    try {
      var request =
          HttpRequest.newBuilder(endpoint)
              .header("Authorization", "Bearer " + key)
              .header("Content-Type", "application/json")
              .timeout(Duration.ofSeconds(60))
              .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
              .build();
      calls.incrementAndGet();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        return retrievalOrder(documents.size());
      }
      var root = mapper.readTree(response.body());
      var reported =
          ModelSnapshots.noteResponseModel("rerank", model, root, responseModelMismatches);
      if (!reported.isEmpty()) {
        resolvedModel = reported;
      }
      var content = root.path("choices").get(0).path("message").path("content").asString();
      var start = content.indexOf('[');
      var end = content.lastIndexOf(']');
      if (start < 0 || end <= start) {
        return retrievalOrder(documents.size());
      }
      var order = new ArrayList<Integer>();
      for (var node : mapper.readTree(content.substring(start, end + 1))) {
        order.add(node.asInt());
      }
      return order;
    } catch (Exception e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      return retrievalOrder(documents.size());
    }
  }

  private static List<Integer> retrievalOrder(int size) {
    var order = new ArrayList<Integer>(size);
    for (var i = 0; i < size; i++) {
      order.add(i);
    }
    return order;
  }
}
