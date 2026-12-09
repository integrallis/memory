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

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.util.LinkedHashMap;

/**
 * The MCP transport's JSON mapper, with one change (#688): an {@link McpError} the SDK writes as an
 * HTTP error body is written as a JSON-RPC error response carrying its code and message only. The
 * SDK's {@code responseError} serializes the exception itself, which would send the caller its
 * stack trace, cause and class names. Everything else is the delegate's.
 */
final class ErrorBodies implements McpJsonMapper {

  private final McpJsonMapper delegate;

  ErrorBodies(McpJsonMapper delegate) {
    this.delegate = delegate;
  }

  /**
   * What is written in place of {@code value}: itself, unless it is an {@link McpError}. The error
   * is answered as JSON-RPC answers a request whose id it cannot tie the error to, {@code "id":
   * null}; the SDK's own response record refuses a null id, so a map is written.
   */
  private static Object body(Object value) {
    if (value instanceof McpError error) {
      var rpc = error.getJsonRpcError();
      var code =
          rpc != null && rpc.code() != null ? rpc.code() : McpSchema.ErrorCodes.INTERNAL_ERROR;
      var message = rpc != null && rpc.message() != null ? rpc.message() : error.getMessage();
      var detail = new LinkedHashMap<String, Object>();
      detail.put("code", code);
      detail.put("message", message);
      var response = new LinkedHashMap<String, Object>();
      response.put("jsonrpc", McpSchema.JSONRPC_VERSION);
      response.put("id", null);
      response.put("error", detail);
      return response;
    }
    return value;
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
    return delegate.convertValue(body(value), type);
  }

  @Override
  public <T> T convertValue(Object value, TypeRef<T> type) {
    return delegate.convertValue(body(value), type);
  }
}
