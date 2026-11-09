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
package com.integrallis.memory.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.integrallis.memory.server.KeyRedaction;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Embeddings from the OpenAI API, used strictly as a benchmark oracle.
 *
 * <p>The product embeds in-process; this adapter exists to estimate the <b>ceiling</b> that a
 * frontier hosted model reaches on the same task, which the in-process ladder alone cannot reveal.
 * If the ladder's top rung matches this oracle, in-process inference concedes nothing; if a gap
 * remains, its size is the measured price of staying local. Either answer is worth having, and
 * neither is obtainable from local models alone.
 *
 * <p>Speaks the documented REST API directly over {@link HttpClient} — no SDK dependency for a
 * bench-only adapter. Inputs are batched (the API takes up to 2,048 per request), retried with
 * backoff on 429/5xx, and the key is read from the environment and never logged.
 *
 * <p>Determinism caveat, recorded because our local stack was measured bit-deterministic across
 * machines: API embeddings carry no such guarantee, so oracle numbers are point-in-time and the
 * cache is the record of the exact vectors a result was computed from.
 */
final class OpenAiEmbedder implements CloseableEmbedder {

  private static final int BATCH = 1024;

  private final HttpClient client;
  private final ObjectMapper mapper = new ObjectMapper();
  private final String model;
  private final String key;
  private final URI endpoint;
  private volatile int dimension = -1;

  private OpenAiEmbedder(String model, String key, URI endpoint) {
    this.model = model;
    this.key = key;
    this.endpoint = endpoint;
    this.client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
  }

  /** Opens the adapter for a model such as {@code text-embedding-3-small}. */
  static OpenAiEmbedder open(String model) {
    var key = System.getenv("OPENAI_API_KEY");
    if (key == null || key.isBlank()) {
      throw new IllegalStateException(
          "OPENAI_API_KEY is not set; the oracle embedder cannot run without it");
    }
    var embedder =
        new OpenAiEmbedder(model, key, URI.create("https://api.openai.com/v1/embeddings"));
    embedder.dimension = embedder.embed("dimension probe").length;
    return embedder;
  }

  /** An adapter on {@code endpoint} with no dimension probe, for a test's stub endpoint. */
  static OpenAiEmbedder at(String model, String key, URI endpoint) {
    return new OpenAiEmbedder(model, key, endpoint);
  }

  @Override
  public int dimension() {
    return dimension;
  }

  @Override
  public float[] embed(String text) {
    return embedAll(List.of(text)).getFirst();
  }

  @Override
  public List<float[]> embedAll(List<String> texts) {
    var out = new ArrayList<float[]>(texts.size());
    for (var from = 0; from < texts.size(); from += BATCH) {
      out.addAll(request(texts.subList(from, Math.min(texts.size(), from + BATCH))));
    }
    return List.copyOf(out);
  }

  private List<float[]> request(List<String> texts) {
    // The API caps inputs at 8,192 tokens and chars-per-token varies by content, so no fixed clip
    // is provably safe. Start at a length safe for typical prose and, if the API still refuses the
    // batch for length, halve and retry — the same converge-don't-guess approach the local ladder
    // uses. Both sides of the comparison face a window discipline; neither counts is reported here
    // because the clip touches only extreme outliers (the corpus median turn is ~430 characters).
    for (var clip = 20000; ; clip /= 2) {
      if (clip < 256) {
        throw new IllegalStateException("could not clip a batch to the API's input limit");
      }
      var body = mapper.createObjectNode();
      body.put("model", model);
      ArrayNode input = body.putArray("input");
      final var limit = clip;
      texts.forEach(text -> input.add(text.length() > limit ? text.substring(0, limit) : text));
      var vectors = send(body, texts.size());
      if (vectors != null) {
        return vectors;
      }
    }
  }

  /** Sends one request; returns null only for a length rejection, which the caller re-clips. */
  private List<float[]> send(com.fasterxml.jackson.databind.node.ObjectNode body, int expected) {
    for (var attempt = 1; ; attempt++) {
      try {
        var response =
            client.send(
                HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofMinutes(4))
                    .header("Authorization", "Bearer " + key)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 200) {
          return parse(response.body(), expected);
        }
        if (response.statusCode() == 400 && response.body().contains("maximum input length")) {
          return null;
        }
        if ((response.statusCode() == 429 || response.statusCode() >= 500) && attempt < 6) {
          Thread.sleep(Duration.ofSeconds(1L << attempt));
          continue;
        }
        // The refusal's body can carry the key (a masked tail, the whole key, a Bearer header):
        // redacted first, then cut, so a cut cannot leave a fragment the redaction would have seen.
        var said = KeyRedaction.redact(response.body(), key);
        throw new IllegalStateException(
            "OpenAI embeddings returned HTTP "
                + response.statusCode()
                + ": "
                + said.substring(0, Math.min(300, said.length())));
      } catch (IOException e) {
        if (attempt < 6) {
          try {
            Thread.sleep(Duration.ofSeconds(1L << attempt));
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while embedding", interrupted);
          }
          continue;
        }
        throw new IllegalStateException("OpenAI embeddings failed after retries", e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while embedding", e);
      }
    }
  }

  private List<float[]> parse(String body, int expected) {
    try {
      JsonNode root = mapper.readTree(body);
      var data = root.path("data");
      if (data.size() != expected) {
        throw new IllegalStateException(
            "asked for " + expected + " embeddings, received " + data.size());
      }
      var out = new ArrayList<float[]>(expected);
      // The API documents no ordering guarantee strong enough to bet a benchmark on; place by the
      // index field rather than by array position.
      var vectors = new float[expected][];
      for (var item : data) {
        var embedding = item.path("embedding");
        var vector = new float[embedding.size()];
        for (var i = 0; i < vector.length; i++) {
          vector[i] = (float) embedding.get(i).asDouble();
        }
        vectors[item.path("index").asInt()] = vector;
      }
      for (var vector : vectors) {
        if (vector == null) {
          throw new IllegalStateException("response was missing an index");
        }
        out.add(vector);
      }
      return out;
    } catch (IOException e) {
      throw new IllegalStateException("unparseable embeddings response", e);
    }
  }

  @Override
  public void close() {
    client.close();
  }
}
