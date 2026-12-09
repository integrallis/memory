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

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * What the MCP HTTP transport writes for an error (#688, review of #692): the code and that code's
 * fixed message, whatever text the SDK put in the error. Only a refusal the endpoint builds itself
 * keeps its own message.
 */
class ErrorBodiesTest {

  private final ErrorBodies mapper = new ErrorBodies(McpJsonDefaults.getMapper());

  @Test
  void anSdkErrorIsWrittenAsItsCodesFixedMessage() throws Exception {
    // The text the SDK answered a malformed tools/call with: Tomcat's async-state message.
    var asyncState =
        McpError.builder(McpSchema.ErrorCodes.INTERNAL_ERROR)
            .message(
                "Error processing message: Calling [asyncComplete()] is not valid for a request"
                    + " with Async state [MUST_COMPLETE]")
            .build();
    assertThat(mapper.writeValueAsString(asyncState))
        .isEqualTo(
            "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32603,\"message\":"
                + "\"Internal error\"}}");
    var jackson =
        McpError.builder(McpSchema.ErrorCodes.INVALID_REQUEST)
            .message(
                "Invalid message format: tools.jackson.databind.exc.MismatchedInputException:"
                    + " io.modelcontextprotocol.spec.McpSchema$InitializeRequest")
            .build();
    assertThat(
            new String(mapper.writeValueAsBytes(jackson), java.nio.charset.StandardCharsets.UTF_8))
        .isEqualTo(
            "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32600,\"message\":"
                + "\"Invalid request\"}}");
  }

  @Test
  void everyStandardCodeHasItsFixedMessageAndAnyOtherCodeAGenericOne() {
    assertThat(ErrorBodies.fixedMessage(-32700)).isEqualTo("Parse error");
    assertThat(ErrorBodies.fixedMessage(-32600)).isEqualTo("Invalid request");
    assertThat(ErrorBodies.fixedMessage(-32601)).isEqualTo("Method not found");
    assertThat(ErrorBodies.fixedMessage(-32602)).isEqualTo("Invalid params");
    assertThat(ErrorBodies.fixedMessage(-32603)).isEqualTo("Internal error");
    assertThat(ErrorBodies.fixedMessage(-32002)).isEqualTo("Resource not found");
    assertThat(ErrorBodies.fixedMessage(-32042)).isEqualTo("Server error");
  }

  @Test
  void aRefusalTheEndpointBuildsKeepsItsMessage() throws Exception {
    var own =
        ErrorBodies.refusal(McpSchema.ErrorCodes.INVALID_REQUEST, "send it without a session");
    assertThat(mapper.writeValueAsString(own))
        .isEqualTo(
            "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32600,\"message\":"
                + "\"send it without a session\"}}");
  }

  @Test
  void anErrorResponseInASessionKeepsItsIdAndLosesItsTextAndData() throws Exception {
    var response =
        new McpSchema.JSONRPCResponse(
            McpSchema.JSONRPC_VERSION,
            7,
            null,
            new McpSchema.JSONRPCResponse.JSONRPCError(
                -32602, "Unknown tool: invalid_tool_name", "Tool not found: 42"));
    assertThat(mapper.writeValueAsString(response))
        .isEqualTo(
            "{\"jsonrpc\":\"2.0\",\"id\":7,\"error\":{\"code\":-32602,\"message\":"
                + "\"Invalid params\"}}");
  }

  @Test
  void everythingElseIsTheDelegatesOwn() throws Exception {
    var result = McpSchema.JSONRPCResponse.result(7, Map.of("ok", true));
    assertThat(mapper.writeValueAsString(result))
        .isEqualTo(McpJsonDefaults.getMapper().writeValueAsString(result));
  }
}
