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

import com.integrallis.memory.mcp.LogText;
import com.integrallis.memory.server.access.IdentityFields;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.json.JsonMapper;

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
 *       cannot be built from with the SDK's own mapper: {@code -32602}. So are absent {@code
 *       params} for every listed method but the paginated lists (#705): the SDK hands its handler
 *       {@code null}, which fails (an {@code initialize} without {@code params} answered 500). Only
 *       a list's {@code params} are optional, their one field being the cursor;
 *   <li>repeated {@code userId}, {@code scope} or {@code actingFor} fields in a tool call's {@code
 *       params.arguments}: {@code -32602} with the same fixed field-name explanation as REST
 *       (#728). The original tokens are checked before dispatch; maps retain only the last value.
 *       Nested application data does not define the caller's identity;
 *   <li>a notification other than {@code notifications/initialized}: {@code -32601}. The SDK
 *       handles no other, and logs one it does not handle whole, as written. Sent on its own, a
 *       roots change, a cancellation or a progress report is no mistake: {@link #ignored} accepts
 *       it and the endpoint answers 202 without the SDK reading it (#705, owner decision); inside a
 *       batch with other messages it is refused;
 *   <li>an id, or any text of an {@code initialize}'s params (the client's name and version, its
 *       capabilities), that contains a control character or a line separator: {@code -32600} and
 *       {@code -32602}. The SDK logs both as written (#705 review);
 *   <li>a response ({@code result} or {@code error} and no {@code method}): {@code -32600}. A
 *       response answers a request the server sent, and this server sends none: its transport sends
 *       no keep-alive ping ({@code McpHttpEndpoint} builds it with no keep-alive interval), and no
 *       tool asks the client for sampling, elicitation or roots. The SDK answered one for an id it
 *       had not sent with 500 (#705).
 * </ul>
 *
 * <p>The request types are the ones the SDK's server converts each method's {@code params} into, so
 * a body passing here is one the SDK can read. A method not listed has no {@code params} type to
 * check beyond being an object.
 *
 * <p>Caller text reaches this class's log only escaped ({@link LogText}), so a body cannot forge a
 * log line here, and the two refusals above keep it from the SDK's.
 */
final class RequestCheck {

  private static final Logger log = LoggerFactory.getLogger(RequestCheck.class);

  /** A refusal: the request's id, code and fixed explanation; no caller-supplied values. */
  record Refused(Object id, int code, String message) {
    Refused(Object id, int code) {
      this(id, code, ErrorBodies.fixedMessage(code));
    }
  }

  private static final JsonMapper TOKENS = JsonMapper.builder().build();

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

  /** The one notification the SDK's server handles itself. */
  private static final java.util.Set<String> HANDLED =
      java.util.Set.of(McpSchema.METHOD_NOTIFICATION_INITIALIZED);

  /**
   * Notifications a client may send that this server accepts and does nothing with (#705): a
   * changed roots list (this server uses no roots; the SDK would ask the client for the new list, a
   * request this server cannot send, and answer 500), a cancellation and a progress report (the SDK
   * has no handler for either and would log the whole notification, the caller's text in it, as a
   * warning).
   */
  private static final java.util.Set<String> IGNORED =
      java.util.Set.of(
          McpSchema.METHOD_NOTIFICATION_ROOTS_LIST_CHANGED,
          "notifications/cancelled",
          McpSchema.METHOD_NOTIFICATION_PROGRESS);

  private RequestCheck() {}

  /**
   * Whether {@code body} is only notifications this server accepts and ignores ({@link #IGNORED}):
   * the endpoint answers 202 without the SDK reading it.
   */
  static boolean ignored(McpJsonMapper json, byte[] body) {
    Object parsed;
    try {
      parsed = json.readValue(body, Object.class);
    } catch (IOException | RuntimeException notJson) {
      return false;
    }
    if (parsed instanceof Map<?, ?> message) {
      return ignorable(message);
    }
    return parsed instanceof List<?> batch
        && !batch.isEmpty()
        && batch.stream().allMatch(each -> each instanceof Map<?, ?> m && ignorable(m));
  }

  /** One of the {@link #IGNORED} notifications: that method and no id. */
  private static boolean ignorable(Map<?, ?> message) {
    return message.get("method") instanceof String method
        && IGNORED.contains(method)
        && !message.containsKey("id");
  }

  /**
   * Whether {@code value}, or any text inside it (a map's keys and values, a list's items),
   * contains a character that breaks a log line: a control character or a Unicode line or paragraph
   * separator.
   */
  private static boolean breaksLines(Object value) {
    if (value instanceof String text) {
      return text.chars()
          .anyMatch(c -> Character.isISOControl(c) || c == '\u2028' || c == '\u2029');
    }
    if (value instanceof Map<?, ?> map) {
      return map.entrySet().stream()
          .anyMatch(e -> breaksLines(e.getKey()) || breaksLines(e.getValue()));
    }
    if (value instanceof List<?> list) {
      return list.stream().anyMatch(RequestCheck::breaksLines);
    }
    return false;
  }

  /** Why {@code body} is refused, or empty when the SDK may read it. */
  static Optional<Refused> check(McpJsonMapper json, byte[] body) {
    Object parsed;
    try {
      parsed = json.readValue(body, Object.class);
    } catch (IOException | RuntimeException notJson) {
      log.info(
          "MCP over HTTP: refused a body that is not JSON: {}",
          LogText.escaped(notJson.getMessage()));
      return Optional.of(new Refused(null, McpSchema.ErrorCodes.PARSE_ERROR));
    }
    if (parsed instanceof Map<?, ?> message) {
      var repeated = repeatedIdentity(body);
      if (repeated != null) {
        return Optional.of(
            new Refused(
                idOf(message),
                McpSchema.ErrorCodes.INVALID_PARAMS,
                IdentityFields.repeated(repeated).getMessage()));
      }
      return check(json, message).map(code -> new Refused(idOf(message), code));
    }
    if (parsed instanceof List<?> batch && !batch.isEmpty()) {
      var repeated = repeatedIdentity(body);
      if (repeated != null) {
        return Optional.of(
            new Refused(
                null,
                McpSchema.ErrorCodes.INVALID_PARAMS,
                IdentityFields.repeated(repeated).getMessage()));
      }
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

  /** Check the original tokens: a map has already lost repeated keys (#728). */
  private static String repeatedIdentity(byte[] body) {
    try (var parser = TOKENS.createParser(body)) {
      var first = parser.nextToken();
      if (first == JsonToken.START_OBJECT) {
        return repeatedIdentity(parser, 0);
      }
      if (first == JsonToken.START_ARRAY) {
        while (parser.nextToken() != JsonToken.END_ARRAY) {
          if (parser.currentToken() == JsonToken.START_OBJECT) {
            var repeated = repeatedIdentity(parser, 0);
            if (repeated != null) {
              return repeated;
            }
          } else {
            parser.skipChildren();
          }
        }
      }
    } catch (tools.jackson.core.JacksonException malformed) {
      // The SDK mapper's shape check reports malformed JSON.
    }
    return null;
  }

  /** Only request.params.arguments is identity-bearing; nested application data is not. */
  private static String repeatedIdentity(JsonParser parser, int depth) {
    String method = null;
    String repeated = null;
    var seen = new java.util.HashSet<String>();
    while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
      var field = parser.currentName();
      var token = parser.nextToken();
      if (depth == 0 && field.equals("method") && token == JsonToken.VALUE_STRING) {
        method = parser.getString();
      }
      if (depth == 2
          && IdentityFields.SINGLE.contains(field)
          && !seen.add(field)
          && repeated == null) {
        repeated = field;
      }
      if (token == JsonToken.START_OBJECT
          && ((depth == 0 && field.equals("params"))
              || (depth == 1 && field.equals("arguments")))) {
        var nested = repeatedIdentity(parser, depth + 1);
        if (repeated == null) {
          repeated = nested;
        }
      } else {
        parser.skipChildren();
      }
    }
    return depth == 0 && !McpSchema.METHOD_TOOLS_CALL.equals(method) ? null : repeated;
  }

  /** The code one message is refused with, or empty. */
  private static Optional<Integer> check(McpJsonMapper json, Map<?, ?> message) {
    // The SDK logs a request's id when its handler fails, and the whole initialize request (the
    // client's name, version and capabilities) when a session opens, each as written (#705
    // review): text that would break the line is refused before it gets there.
    if (breaksLines(message.get("id"))) {
      log.info("MCP over HTTP: refused an id that breaks a log line");
      return Optional.of(McpSchema.ErrorCodes.INVALID_REQUEST);
    }
    var method = message.get("method");
    if (method == null) {
      if (isResponse(message)) {
        log.info(
            "MCP over HTTP: refused a response for id {}; this server sends no requests",
            LogText.escaped(message.get("id")));
        return Optional.of(McpSchema.ErrorCodes.INVALID_REQUEST);
      }
      // An ill-formed message: the SDK's own reading decides.
      return Optional.empty();
    }
    if (!(method instanceof String name)) {
      return Optional.of(McpSchema.ErrorCodes.INVALID_REQUEST);
    }
    if (!message.containsKey("id") && !HANDLED.contains(name)) {
      // A notification the SDK does not handle (it would log the whole notification as written),
      // or an ignored one inside a batch with other messages, which cannot all be answered 202.
      log.info(
          "MCP over HTTP: refused the notification {}",
          IGNORED.contains(name) ? name + " in a batch" : LogText.escaped(name));
      return Optional.of(McpSchema.ErrorCodes.METHOD_NOT_FOUND);
    }
    var params = message.get("params");
    if (McpSchema.METHOD_INITIALIZE.equals(name) && breaksLines(params)) {
      log.info("MCP over HTTP: refused an initialize whose text breaks a log line");
      return Optional.of(McpSchema.ErrorCodes.INVALID_PARAMS);
    }
    var type = PARAMS.get(name);
    if (params == null) {
      if (type != null && type != McpSchema.PaginatedRequest.class) {
        log.info("MCP over HTTP: refused {} without params", name);
        return Optional.of(McpSchema.ErrorCodes.INVALID_PARAMS);
      }
      return Optional.empty();
    }
    if (!(params instanceof Map<?, ?>)) {
      return Optional.of(McpSchema.ErrorCodes.INVALID_PARAMS);
    }
    if (type != null) {
      try {
        json.convertValue(params, type);
      } catch (RuntimeException invalid) {
        log.info(
            "MCP over HTTP: refused {} params: {}", name, LogText.escaped(invalid.getMessage()));
        return Optional.of(McpSchema.ErrorCodes.INVALID_PARAMS);
      }
    }
    return Optional.empty();
  }

  /** A JSON-RPC response: a {@code result} or an {@code error}, and no {@code method}. */
  private static boolean isResponse(Map<?, ?> message) {
    return !message.containsKey("method")
        && (message.containsKey("result") || message.containsKey("error"));
  }

  /**
   * A request's JSON-RPC id, a string or a number; anything else, and a response's id, which names
   * a request of the server's and not the caller's, answers as no id.
   */
  private static Object idOf(Map<?, ?> message) {
    if (isResponse(message) || breaksLines(message.get("id"))) {
      return null;
    }
    var id = message.get("id");
    return id instanceof String || id instanceof Number ? id : null;
  }
}
