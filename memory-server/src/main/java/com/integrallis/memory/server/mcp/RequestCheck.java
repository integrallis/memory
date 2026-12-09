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
package com.integrallis.memory.server.mcp;

import static java.util.Map.entry;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The shape of a JSON-RPC body, checked before the SDK's transport reads it (review of #692). The
 * SDK answered some malformed requests with its exception text, and some with a 500 and Tomcat's
 * async-state message after its own handling failed part way: a {@code null} body, {@code params}
 * that are not an object, and {@code params} its request types cannot be built from. Each is a
 * client's mistake, and is refused here as 400 with the JSON-RPC code and nothing else:
 *
 * <ul>
 *   <li>not JSON: {@code -32700};
 *   <li>not an object or a non-empty array of objects, or a {@code method} that is not a string:
 *       {@code -32600};
 *   <li>{@code params} that are not an object, or that the SDK's own request type for the method
 *       cannot be built from with the SDK's own mapper: {@code -32602}.
 * </ul>
 *
 * <p>The request types are the ones the SDK's server converts each method's {@code params} into, so
 * a body passing here is one the SDK can read. A method not listed has no {@code params} type to
 * check beyond being an object.
 */
final class RequestCheck {

  private static final Logger log = LoggerFactory.getLogger(RequestCheck.class);

  /** A refusal: the request's id when the body is one request with one, and the code. */
  record Refused(Object id, int code) {}

  /** Each method's {@code params}, as the SDK's server reads them. */
  private static final Map<String, Class<?>> PARAMS =
      Map.ofEntries(
          entry(McpSchema.METHOD_INITIALIZE, McpSchema.InitializeRequest.class),
          entry(McpSchema.METHOD_TOOLS_CALL, McpSchema.CallToolRequest.class),
          entry(McpSchema.METHOD_TOOLS_LIST, McpSchema.PaginatedRequest.class),
          entry(McpSchema.METHOD_RESOURCES_READ, McpSchema.ReadResourceRequest.class),
          entry(McpSchema.METHOD_RESOURCES_LIST, McpSchema.PaginatedRequest.class),
          entry(McpSchema.METHOD_RESOURCES_TEMPLATES_LIST, McpSchema.PaginatedRequest.class),
          entry(McpSchema.METHOD_RESOURCES_SUBSCRIBE, McpSchema.SubscribeRequest.class),
          entry(McpSchema.METHOD_RESOURCES_UNSUBSCRIBE, McpSchema.UnsubscribeRequest.class),
          entry(McpSchema.METHOD_PROMPT_LIST, McpSchema.PaginatedRequest.class),
          entry(McpSchema.METHOD_PROMPT_GET, McpSchema.GetPromptRequest.class),
          entry(McpSchema.METHOD_COMPLETION_COMPLETE, McpSchema.CompleteRequest.class),
          entry(McpSchema.METHOD_LOGGING_SET_LEVEL, McpSchema.SetLevelRequest.class));

  private RequestCheck() {}

  /** Why {@code body} is refused, or empty when the SDK may read it. */
  static Optional<Refused> check(McpJsonMapper json, byte[] body) {
    Object parsed;
    try {
      parsed = json.readValue(body, Object.class);
    } catch (IOException | RuntimeException notJson) {
      log.info("MCP over HTTP: refused a body that is not JSON: {}", notJson.getMessage());
      return Optional.of(new Refused(null, McpSchema.ErrorCodes.PARSE_ERROR));
    }
    if (parsed instanceof Map<?, ?> message) {
      return check(json, message).map(code -> new Refused(idOf(message), code));
    }
    if (parsed instanceof List<?> batch && !batch.isEmpty()) {
      for (var each : batch) {
        if (!(each instanceof Map<?, ?> message)) {
          return Optional.of(new Refused(null, McpSchema.ErrorCodes.INVALID_REQUEST));
        }
        var refused = check(json, message);
        if (refused.isPresent()) {
          return Optional.of(new Refused(null, refused.get()));
        }
      }
      return Optional.empty();
    }
    return Optional.of(new Refused(null, McpSchema.ErrorCodes.INVALID_REQUEST));
  }

  /** The code one message is refused with, or empty. */
  private static Optional<Integer> check(McpJsonMapper json, Map<?, ?> message) {
    var method = message.get("method");
    if (method == null) {
      // A response or an ill-formed message: the SDK's own reading decides.
      return Optional.empty();
    }
    if (!(method instanceof String name)) {
      return Optional.of(McpSchema.ErrorCodes.INVALID_REQUEST);
    }
    var params = message.get("params");
    if (params == null) {
      return Optional.empty();
    }
    if (!(params instanceof Map<?, ?>)) {
      return Optional.of(McpSchema.ErrorCodes.INVALID_PARAMS);
    }
    var type = PARAMS.get(name);
    if (type != null) {
      try {
        json.convertValue(params, type);
      } catch (RuntimeException invalid) {
        log.info("MCP over HTTP: refused {} params: {}", name, invalid.getMessage());
        return Optional.of(McpSchema.ErrorCodes.INVALID_PARAMS);
      }
    }
    return Optional.empty();
  }

  /** A JSON-RPC id, a string or a number; anything else answers as no id. */
  private static Object idOf(Map<?, ?> message) {
    var id = message.get("id");
    return id instanceof String || id instanceof Number ? id : null;
  }
}
