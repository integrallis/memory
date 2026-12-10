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

import com.integrallis.memory.mcp.LogText;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The MCP transport's JSON mapper, changed for errors only (#688, review of #692). Every error it
 * writes carries the JSON-RPC code and that code's fixed message ({@link #fixedMessage}), never the
 * text the SDK put in it, which is built from internal exception messages (Jackson's, with the
 * SDK's class names; an NPE's; Tomcat's async-state complaint). The original is logged here
 * instead. Two shapes are rewritten:
 *
 * <ul>
 *   <li>an {@link McpError}, which the SDK's {@code responseError} serializes whole as an HTTP
 *       error body: written as a JSON-RPC error response with {@code "id": null};
 *   <li>a {@link McpSchema.JSONRPCResponse} carrying an error, answered inside a session: its id is
 *       kept, its message replaced and its {@code data} dropped.
 * </ul>
 *
 * <p>Only a {@link #refusal} the endpoint builds itself keeps its own message. Everything else,
 * reading and {@code convertValue} included (neither reaches the wire), is the delegate's.
 */
final class ErrorBodies implements McpJsonMapper {

  private static final Logger log = LoggerFactory.getLogger(ErrorBodies.class);

  /** The message each JSON-RPC code is answered with. */
  private static final Map<Integer, String> FIXED =
      Map.of(
          McpSchema.ErrorCodes.PARSE_ERROR, "Parse error",
          McpSchema.ErrorCodes.INVALID_REQUEST, "Invalid request",
          McpSchema.ErrorCodes.METHOD_NOT_FOUND, "Method not found",
          McpSchema.ErrorCodes.INVALID_PARAMS, "Invalid params",
          McpSchema.ErrorCodes.INTERNAL_ERROR, "Internal error",
          McpSchema.ErrorCodes.RESOURCE_NOT_FOUND, "Resource not found");

  /** A code with no message of its own above, the MCP SDK's or any other. */
  private static final String OTHER = "Server error";

  private final McpJsonMapper delegate;

  ErrorBodies(McpJsonMapper delegate) {
    this.delegate = delegate;
  }

  /** The message a JSON-RPC error with {@code code} is answered with. */
  static String fixedMessage(int code) {
    return FIXED.getOrDefault(code, OTHER);
  }

  /** A refusal the endpoint builds itself, whose message is written as given. */
  static McpError refusal(int code, String message) {
    return new Refusal(new McpSchema.JSONRPCResponse.JSONRPCError(code, message));
  }

  /** Marks an error whose message the endpoint wrote, so it is safe to send. */
  private static final class Refusal extends McpError {
    private static final long serialVersionUID = 1L;

    Refusal(McpSchema.JSONRPCResponse.JSONRPCError error) {
      super(error);
    }
  }

  /** What is written in place of {@code value}. */
  private static Object body(Object value) {
    if (value instanceof McpError error) {
      var rpc = error.getJsonRpcError();
      var code =
          rpc != null && rpc.code() != null ? rpc.code() : McpSchema.ErrorCodes.INTERNAL_ERROR;
      String message;
      if (error instanceof Refusal && rpc != null && rpc.message() != null) {
        message = rpc.message();
      } else {
        message = fixedMessage(code);
        logged(code, error.getMessage(), rpc == null ? null : rpc.data());
      }
      return nullIdError(code, message);
    }
    if (value instanceof McpSchema.JSONRPCResponse response && response.error() != null) {
      var rpc = response.error();
      var code = rpc.code() != null ? rpc.code() : McpSchema.ErrorCodes.INTERNAL_ERROR;
      logged(code, rpc.message(), rpc.data());
      var fixed = new McpSchema.JSONRPCResponse.JSONRPCError(code, fixedMessage(code));
      // The SDK's record refuses a null id; a response it built without one is written as a map.
      return response.id() == null
          ? nullIdError(code, fixed.message())
          : new McpSchema.JSONRPCResponse(response.jsonrpc(), response.id(), null, fixed);
    }
    return value;
  }

  /**
   * JSON-RPC's answer for an error not tied to a request id; a map, as the SDK's record refuses a
   * null id.
   */
  static Map<String, Object> nullIdError(int code, String message) {
    return error(null, code, message);
  }

  /** A JSON-RPC error response: {@code id}, which may be null, the code and the message. */
  static Map<String, Object> error(Object id, int code, String message) {
    var detail = new LinkedHashMap<String, Object>();
    detail.put("code", code);
    detail.put("message", message);
    var response = new LinkedHashMap<String, Object>();
    response.put("jsonrpc", McpSchema.JSONRPC_VERSION);
    response.put("id", id);
    response.put("error", detail);
    return response;
  }

  /**
   * The original detail, for the server's log only, escaped (#705): the SDK builds it from the
   * caller's text (a tool name, an id), which must not start a log line of its own.
   */
  private static void logged(int code, String message, Object data) {
    var detail = LogText.escaped(message);
    var extra = LogText.escaped(data);
    if (code == McpSchema.ErrorCodes.INTERNAL_ERROR) {
      log.warn("MCP over HTTP: answered {} for: {} (data: {})", fixedMessage(code), detail, extra);
    } else {
      log.info("MCP over HTTP: answered {} for: {} (data: {})", fixedMessage(code), detail, extra);
    }
  }

  @Override
  public String writeValueAsString(Object value) throws IOException {
    return delegate.writeValueAsString(body(value));
  }

  @Override
  public byte[] writeValueAsBytes(Object value) throws IOException {
    return delegate.writeValueAsBytes(body(value));
  }

  @Override
  public <T> T readValue(String content, Class<T> type) throws IOException {
    return delegate.readValue(content, type);
  }

  @Override
  public <T> T readValue(byte[] content, Class<T> type) throws IOException {
    return delegate.readValue(content, type);
  }

  @Override
  public <T> T readValue(String content, TypeRef<T> type) throws IOException {
    return delegate.readValue(content, type);
  }

  @Override
  public <T> T readValue(byte[] content, TypeRef<T> type) throws IOException {
    return delegate.readValue(content, type);
  }

  @Override
  public <T> T convertValue(Object value, Class<T> type) {
    return delegate.convertValue(value, type);
  }

  @Override
  public <T> T convertValue(Object value, TypeRef<T> type) {
    return delegate.convertValue(value, type);
  }
}
