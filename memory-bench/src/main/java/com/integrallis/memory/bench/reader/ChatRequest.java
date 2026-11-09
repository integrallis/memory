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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One {@code POST /v1/chat/completions} body, validated. Only the fields the harness's runners send
 * are accepted (grep of {@code memory-bench/harness}: {@code model}, {@code messages}, {@code
 * temperature}, {@code max_tokens}, {@code max_completion_tokens}, {@code n}, {@code
 * response_format}), plus {@code top_p}, {@code seed}, {@code stop} and {@code stream=false}, which
 * map one-to-one onto the runtime's sampling options. Every other field is a 400 naming it.
 *
 * @param model the requested model id
 * @param messages the conversation, in order
 * @param temperature softmax temperature; {@code 0} is greedy decoding
 * @param topP nucleus threshold
 * @param maxTokens the completion budget
 * @param maxTokensDefaulted whether the request named no budget and the server's default applied
 * @param seed the sampling seed, or {@code null}
 * @param stop stop sequences, possibly empty
 * @param jsonObject whether {@code response_format} asked for a JSON object
 */
public record ChatRequest(
    String model,
    List<Turn> messages,
    double temperature,
    double topP,
    int maxTokens,
    boolean maxTokensDefaulted,
    Long seed,
    List<String> stop,
    boolean jsonObject) {

  /** The request fields the server accepts. */
  public static final List<String> FIELDS =
      List.of(
          "model",
          "messages",
          "temperature",
          "top_p",
          "max_tokens",
          "max_completion_tokens",
          "n",
          "seed",
          "stop",
          "response_format",
          "stream");

  /** The message roles the server accepts. */
  public static final Set<String> ROLES = Set.of("system", "user", "assistant");

  /** OpenAI's defaults for the two sampling fields a request may leave out. */
  static final double DEFAULT_TEMPERATURE = 1.0;

  static final double DEFAULT_TOP_P = 1.0;

  /**
   * One message.
   *
   * @param role {@code system}, {@code user} or {@code assistant}
   * @param content the text
   */
  public record Turn(String role, String content) {}

  /**
   * Validates a parsed JSON body.
   *
   * @param body the body as Jackson parsed it ({@code Map}, {@code List}, {@code String}, numbers,
   *     {@code Boolean}, {@code null})
   * @param defaultMaxTokens the budget applied when the request names none
   * @return the request
   * @throws RequestError a 400 naming the field at fault
   */
  public static ChatRequest parse(Object body, int defaultMaxTokens) throws RequestError {
    if (!(body instanceof Map<?, ?> map)) {
      throw RequestError.invalid(null, "the request body must be a JSON object");
    }
    for (var key : map.keySet()) {
      if (!FIELDS.contains(String.valueOf(key))) {
        throw RequestError.unsupported(String.valueOf(key));
      }
    }
    if (!(map.get("model") instanceof String model) || model.isBlank()) {
      throw RequestError.invalid("model", "'model' is required and must be a string");
    }
    var messages = messages(map.get("messages"));
    double temperature = number(map, "temperature", DEFAULT_TEMPERATURE);
    if (temperature < 0 || temperature > 2) {
      throw RequestError.invalid("temperature", "'temperature' must be between 0 and 2");
    }
    double topP = number(map, "top_p", DEFAULT_TOP_P);
    if (!(topP > 0) || topP > 1) {
      throw RequestError.invalid("top_p", "'top_p' must be in (0, 1]");
    }
    if (map.containsKey("max_tokens") && map.containsKey("max_completion_tokens")) {
      throw RequestError.invalid(
          "max_completion_tokens",
          "name one of 'max_tokens' and 'max_completion_tokens', not both");
    }
    var budgetField = map.containsKey("max_tokens") ? "max_tokens" : "max_completion_tokens";
    Long budget = integer(map, budgetField);
    if (budget != null && (budget < 1 || budget > Integer.MAX_VALUE)) {
      throw RequestError.invalid(budgetField, "'" + budgetField + "' must be a positive integer");
    }
    Long n = integer(map, "n");
    if (n != null && n != 1) {
      throw RequestError.invalid("n", "only n=1 is supported: one completion per request");
    }
    Long seed = integer(map, "seed");
    if (Boolean.TRUE.equals(map.get("stream"))) {
      throw RequestError.invalid(
          "stream", "streaming is not supported; send stream=false or omit it");
    }
    if (map.containsKey("stream") && !(map.get("stream") instanceof Boolean)) {
      throw RequestError.invalid("stream", "'stream' must be a boolean");
    }
    return new ChatRequest(
        model,
        messages,
        temperature,
        topP,
        budget == null ? defaultMaxTokens : budget.intValue(),
        budget == null,
        seed,
        stop(map.get("stop")),
        jsonObject(map.get("response_format")));
  }

  private static List<Turn> messages(Object value) throws RequestError {
    if (!(value instanceof List<?> list) || list.isEmpty()) {
      throw RequestError.invalid("messages", "'messages' must be a non-empty array");
    }
    var out = new ArrayList<Turn>(list.size());
    for (int i = 0; i < list.size(); i++) {
      var param = "messages[" + i + "]";
      if (!(list.get(i) instanceof Map<?, ?> message)) {
        throw RequestError.invalid(param, param + " must be an object");
      }
      for (var key : message.keySet()) {
        if (!"role".equals(key) && !"content".equals(key)) {
          throw RequestError.unsupported(param + "." + key);
        }
      }
      if (!(message.get("role") instanceof String role) || !ROLES.contains(role)) {
        throw RequestError.invalid(
            param + ".role", param + ".role must be one of " + String.join(", ", ROLES));
      }
      if (!(message.get("content") instanceof String content)) {
        throw RequestError.invalid(
            param + ".content", param + ".content must be a string (content parts are refused)");
      }
      out.add(new Turn(role, content));
    }
    return List.copyOf(out);
  }

  private static double number(Map<?, ?> map, String field, double fallback) throws RequestError {
    if (!map.containsKey(field) || map.get(field) == null) {
      return fallback;
    }
    if (!(map.get(field) instanceof Number value) || !Double.isFinite(value.doubleValue())) {
      throw RequestError.invalid(field, "'" + field + "' must be a number");
    }
    return value.doubleValue();
  }

  private static Long integer(Map<?, ?> map, String field) throws RequestError {
    var value = map.get(field);
    if (value == null) {
      return null;
    }
    if (value instanceof Integer || value instanceof Long || value instanceof Short) {
      return ((Number) value).longValue();
    }
    if (value instanceof BigInteger big && big.bitLength() < 64) {
      return big.longValue();
    }
    if (value instanceof Number number) {
      try {
        return new BigDecimal(number.toString()).longValueExact();
      } catch (ArithmeticException | NumberFormatException e) {
        // falls through to the refusal
      }
    }
    throw RequestError.invalid(field, "'" + field + "' must be an integer");
  }

  private static List<String> stop(Object value) throws RequestError {
    if (value == null) {
      return List.of();
    }
    var items = value instanceof List<?> list ? list : List.of(value);
    if (items.size() > 4) {
      throw RequestError.invalid("stop", "'stop' takes at most 4 sequences");
    }
    var out = new ArrayList<String>();
    for (var item : items) {
      if (!(item instanceof String text) || text.isEmpty()) {
        throw RequestError.invalid("stop", "'stop' must be a non-empty string or array of them");
      }
      out.add(text);
    }
    return List.copyOf(out);
  }

  private static boolean jsonObject(Object value) throws RequestError {
    if (value == null) {
      return false;
    }
    if (!(value instanceof Map<?, ?> format)) {
      throw RequestError.invalid("response_format", "'response_format' must be an object");
    }
    for (var key : format.keySet()) {
      if (!"type".equals(key)) {
        throw RequestError.unsupported("response_format." + key);
      }
    }
    return switch (String.valueOf(format.get("type"))) {
      case "text" -> false;
      case "json_object" -> true;
      default ->
          throw RequestError.invalid(
              "response_format.type",
              "response_format.type must be 'text' or 'json_object'; '"
                  + format.get("type")
                  + "' (e.g. json_schema) is not supported");
    };
  }
}
