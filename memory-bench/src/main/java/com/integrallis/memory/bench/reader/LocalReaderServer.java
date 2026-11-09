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
package com.integrallis.memory.bench.reader;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * An OpenAI-compatible endpoint over a local ModelJars model, so the benchmark harness's {@code
 * local:<id>} route (#255, {@code memory-bench/harness/model_ids.py}) measures our own stack.
 *
 * <ul>
 *   <li>{@code POST /v1/chat/completions}: the fields {@link ChatRequest} accepts; anything else is
 *       a 400 naming the field. The response carries {@code usage} with the runtime's own prompt
 *       and completion token counts, which the harness's cost columns read.
 *   <li>{@code POST /v1/embeddings}: when an embedding model is configured; {@code input} as a
 *       string or an array of strings, {@code encoding_format} {@code float} or {@code base64}
 *       (little-endian float32, what the OpenAI Python client asks for by default). No {@code
 *       usage} is returned: the embedding runtime exposes no tokenizer through ModelJars, and a
 *       count this server did not make is not reported.
 *   <li>{@code GET /v1/models}: the served ids, each with a {@code modeljars} block naming its
 *       coordinate, runtime route and loaded jars. The harness records this block in every result's
 *       {@code models} entry for a local model.
 * </ul>
 *
 * <p>{@code response_format: {"type": "json_object"}} is <b>validated, not constrained</b>: the
 * ModelJars runtime offers no general JSON grammar for decoding, so the completion is generated as
 * usual and refused with a 500 ({@code code: json_mode_unsatisfied}) when it does not parse as one
 * JSON object. It is never repaired.
 *
 * <p>The server binds a loopback address only and refuses any other, including the wildcard: it has
 * no authentication, and it is a measurement instrument, not a service.
 */
public final class LocalReaderServer implements AutoCloseable {

  /** The largest request body read; a long-context prompt fits well inside it. */
  static final int MAX_BODY_BYTES = 256 * 1024 * 1024;

  private final HttpServer server;
  private final ExecutorService executor;
  private final ReaderBackend chat;
  private final ReaderBackend.Embeddings embeddings;
  private final int defaultMaxTokens;
  private final ObjectMapper json = new ObjectMapper();
  private final AtomicLong sequence = new AtomicLong();

  private LocalReaderServer(
      HttpServer server,
      ExecutorService executor,
      ReaderBackend chat,
      ReaderBackend.Embeddings embeddings,
      int defaultMaxTokens) {
    this.server = server;
    this.executor = executor;
    this.chat = chat;
    this.embeddings = embeddings;
    this.defaultMaxTokens = defaultMaxTokens;
  }

  /**
   * Starts the server.
   *
   * @param host a loopback IP literal ({@code 127.0.0.1}, {@code ::1}); anything else is refused
   * @param port the port, {@code 0} for any free one
   * @param chat the generation model
   * @param embeddings the embedding model, or {@code null} for none
   * @param defaultMaxTokens the completion budget when a request names none
   * @return the running server
   * @throws IOException when the port cannot be bound
   * @throws IllegalArgumentException when {@code host} is not a loopback literal
   */
  public static LocalReaderServer start(
      String host,
      int port,
      ReaderBackend chat,
      ReaderBackend.Embeddings embeddings,
      int defaultMaxTokens)
      throws IOException {
    var address = loopback(host);
    if (defaultMaxTokens < 1) {
      throw new IllegalArgumentException("the default completion budget must be positive");
    }
    var server = HttpServer.create(new InetSocketAddress(address, port), 0);
    var executor = Executors.newVirtualThreadPerTaskExecutor();
    var reader = new LocalReaderServer(server, executor, chat, embeddings, defaultMaxTokens);
    server.createContext("/", reader::handle);
    server.setExecutor(executor);
    server.start();
    return reader;
  }

  /**
   * The loopback address {@code host} names, or a refusal. Only an IP literal is accepted, so no
   * name lookup can turn it into another interface.
   *
   * @param host the configured host
   * @return the address
   * @throws IllegalArgumentException when it is not a loopback IP literal
   */
  static InetAddress loopback(String host) {
    InetAddress address;
    try {
      address = InetAddress.ofLiteral(host == null ? "" : host.strip());
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(
          "the local reader binds a loopback IP literal only (127.0.0.1 or ::1), not '"
              + host
              + "': a host name is not resolved, so it cannot select another interface",
          e);
    }
    if (!address.isLoopbackAddress()) {
      throw new IllegalArgumentException(
          "the local reader binds loopback only (127.0.0.1 or ::1), not "
              + host
              + ": it has no authentication and must not be reachable from another machine");
    }
    return address;
  }

  /**
   * The base URL the harness's {@code MEMORY_BENCH_LOCAL_BASE_URL} takes.
   *
   * @return {@code http://<loopback>:<port>/v1}
   */
  public URI baseUrl() {
    var address = server.getAddress();
    var host = address.getAddress().getHostAddress();
    if (host.contains(":")) {
      host = "[" + host + "]";
    }
    return URI.create("http://" + host + ":" + address.getPort() + "/v1");
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      var path = exchange.getRequestURI().getPath();
      var method = exchange.getRequestMethod();
      try {
        switch (path) {
          case "/v1/chat/completions" -> {
            requireMethod(method, "POST");
            send(exchange, 200, chatCompletion(readBody(exchange)));
          }
          case "/v1/embeddings" -> {
            requireMethod(method, "POST");
            send(exchange, 200, embeddings(readBody(exchange)));
          }
          case "/v1/models" -> {
            requireMethod(method, "GET");
            send(exchange, 200, models());
          }
          default ->
              throw new RequestError(
                  404,
                  "invalid_request_error",
                  null,
                  "not_found",
                  "no route " + method + " " + path);
        }
      } catch (RequestError e) {
        send(exchange, e.status(), e.body());
      } catch (RuntimeException e) {
        var error =
            new RequestError(
                500, "server_error", null, "local_runtime_error", String.valueOf(e.getMessage()));
        send(exchange, 500, error.body());
      }
    }
  }

  private static void requireMethod(String method, String expected) throws RequestError {
    if (!expected.equals(method)) {
      throw new RequestError(
          405, "invalid_request_error", null, "method_not_allowed", "use " + expected);
    }
  }

  private Object readBody(HttpExchange exchange) throws IOException, RequestError {
    byte[] bytes;
    try (InputStream in = exchange.getRequestBody()) {
      bytes = in.readNBytes(MAX_BODY_BYTES + 1);
    }
    if (bytes.length > MAX_BODY_BYTES) {
      throw new RequestError(
          413, "invalid_request_error", null, "body_too_large", "request body over 256 MiB");
    }
    try {
      return json.readValue(bytes, Object.class);
    } catch (JacksonException e) {
      throw RequestError.invalid(null, "the request body is not valid JSON");
    }
  }

  private Map<String, Object> chatCompletion(Object body) throws RequestError {
    var request = ChatRequest.parse(body, defaultMaxTokens);
    requireModel(request.model(), chat.id());
    long started = System.nanoTime();
    var completion = chat.complete(request);
    long millis = (System.nanoTime() - started) / 1_000_000;
    if (request.jsonObject()) {
      requireJsonObject(completion.text());
    }
    long number = sequence.incrementAndGet();
    System.out.printf(
        "[local-reader] completion %d: %d prompt + %d completion tokens, %s, %d ms%n",
        number,
        completion.promptTokens(),
        completion.completionTokens(),
        completion.finishReason(),
        millis);
    var message = new LinkedHashMap<String, Object>();
    message.put("role", "assistant");
    message.put("content", completion.text());
    var choice = new LinkedHashMap<String, Object>();
    choice.put("index", 0);
    choice.put("message", message);
    choice.put("finish_reason", completion.finishReason());
    choice.put("logprobs", null);
    var usage = new LinkedHashMap<String, Object>();
    usage.put("prompt_tokens", completion.promptTokens());
    usage.put("completion_tokens", completion.completionTokens());
    usage.put("total_tokens", completion.promptTokens() + completion.completionTokens());
    var detail = new LinkedHashMap<String, Object>();
    detail.put("runtime", chat.describe().get("runtime"));
    detail.put("stop_reason", completion.stopReason());
    detail.put("stripped_thinking", completion.strippedThinking());
    detail.put("max_tokens", request.maxTokens());
    detail.put("max_tokens_defaulted", request.maxTokensDefaulted());
    detail.put("temperature", request.temperature());
    detail.put("top_p", request.topP());
    detail.put("seed", request.seed());
    detail.put("json_mode", request.jsonObject() ? "validated" : "off");
    var out = new LinkedHashMap<String, Object>();
    out.put("id", "chatcmpl-local-" + number);
    out.put("object", "chat.completion");
    out.put("created", Instant.now().getEpochSecond());
    out.put("model", chat.id());
    out.put("system_fingerprint", String.valueOf(chat.describe().get("runtime")));
    out.put("choices", List.of(choice));
    out.put("usage", usage);
    out.put("modeljars", detail);
    return out;
  }

  private void requireJsonObject(String text) throws RequestError {
    try {
      if (json.readValue(text, Object.class) instanceof Map<?, ?>) {
        return;
      }
    } catch (JacksonException e) {
      // falls through to the refusal
    }
    var shown = text.length() > 200 ? text.substring(0, 200) + "..." : text;
    throw new RequestError(
        500,
        "server_error",
        "response_format",
        "json_mode_unsatisfied",
        "response_format json_object is validated, not constrained, by the local reader, and the"
            + " model's output is not one JSON object: "
            + shown);
  }

  private static void requireModel(String requested, String served) throws RequestError {
    var asked = requested.startsWith("modeljars:") ? requested.substring(10) : requested;
    if (!served.equals(asked)) {
      throw new RequestError(
          404,
          "invalid_request_error",
          "model",
          "model_not_found",
          "this local reader serves " + served + ", not " + requested);
    }
  }

  private Map<String, Object> embeddings(Object body) throws RequestError {
    if (embeddings == null) {
      throw new RequestError(
          404,
          "invalid_request_error",
          "model",
          "model_not_found",
          "this local reader serves no embedding model; start it with an embedding model");
    }
    if (!(body instanceof Map<?, ?> map)) {
      throw RequestError.invalid(null, "the request body must be a JSON object");
    }
    for (var key : map.keySet()) {
      if (!List.of("model", "input", "encoding_format").contains(String.valueOf(key))) {
        throw RequestError.unsupported(String.valueOf(key));
      }
    }
    if (!(map.get("model") instanceof String model)) {
      throw RequestError.invalid("model", "'model' is required and must be a string");
    }
    requireModel(model, embeddings.id());
    var inputs = new ArrayList<String>();
    var input = map.get("input");
    List<?> items =
        input instanceof List<?> list ? list : input == null ? List.of() : List.of(input);
    for (var item : items) {
      if (!(item instanceof String text)) {
        throw RequestError.invalid(
            "input", "'input' must be a string or an array of strings (token arrays are refused)");
      }
      inputs.add(text);
    }
    if (inputs.isEmpty()) {
      throw RequestError.invalid("input", "'input' must not be empty");
    }
    var format = map.containsKey("encoding_format") ? map.get("encoding_format") : "float";
    if (!"float".equals(format) && !"base64".equals(format)) {
      throw RequestError.invalid(
          "encoding_format", "'encoding_format' must be 'float' or 'base64'");
    }
    var vectors = embeddings.embedAll(inputs);
    var data = new ArrayList<Map<String, Object>>(vectors.size());
    for (int i = 0; i < vectors.size(); i++) {
      var entry = new LinkedHashMap<String, Object>();
      entry.put("object", "embedding");
      entry.put("index", i);
      entry.put("embedding", "base64".equals(format) ? base64(vectors.get(i)) : vectors.get(i));
      data.add(entry);
    }
    var out = new LinkedHashMap<String, Object>();
    out.put("object", "list");
    out.put("data", data);
    out.put("model", embeddings.id());
    return out;
  }

  static String base64(float[] vector) {
    var buffer = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
    for (float v : vector) {
      buffer.putFloat(v);
    }
    return Base64.getEncoder().encodeToString(buffer.array());
  }

  private Map<String, Object> models() {
    var data = new ArrayList<Map<String, Object>>();
    data.add(modelEntry(chat.id(), chat.describe()));
    if (embeddings != null) {
      data.add(modelEntry(embeddings.id(), embeddings.describe()));
    }
    var out = new LinkedHashMap<String, Object>();
    out.put("object", "list");
    out.put("data", data);
    return out;
  }

  private static Map<String, Object> modelEntry(String id, Map<String, Object> described) {
    var entry = new LinkedHashMap<String, Object>();
    entry.put("id", id);
    entry.put("object", "model");
    entry.put("created", 0);
    entry.put("owned_by", "modeljars");
    entry.put("modeljars", described);
    return entry;
  }

  private void send(HttpExchange exchange, int status, Object body) throws IOException {
    byte[] bytes = json.writeValueAsBytes(body);
    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
  }

  @Override
  public void close() {
    server.stop(0);
    executor.close();
  }
}
