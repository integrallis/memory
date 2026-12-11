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
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RepeatedIdentityTest {
  private static Optional<RequestCheck.Refused> check(String body) {
    return RequestCheck.check(McpJsonDefaults.getMapper(), body.getBytes(StandardCharsets.UTF_8));
  }

  private static String call(String arguments) {
    // The method may follow params; field order cannot change validation.
    return "{\"jsonrpc\":\"2.0\",\"id\":17,\"params\":{\"name\":\"memory_store\","
        + "\"arguments\":"
        + arguments
        + "},\"method\":\"tools/call\"}";
  }

  @Test
  void escapedPropertyNamesAreDecodedBeforeCheckingDuplicates() {
    var duplicate = check(call("{\"userId\":\"a\",\"user\\u0049d\":\"b\"}"));
    assertThat(duplicate)
        .hasValueSatisfying(
            refused -> {
              assertThat(refused.code()).isEqualTo(-32602);
              assertThat(refused.message())
                  .isEqualTo("userId is named more than once; name it once");
            });
  }

  @Test
  void nestedApplicationObjectsDoNotDefineTheCallersIdentity() {
    assertThat(check(call("{\"userId\":\"a\",\"metadata\":{\"userId\":\"x\",\"userId\":\"y\"}}")))
        .isEmpty();
    assertThat(check(call("{\"userId\":\"a\",\"text\":\"one\",\"text\":\"two\"}"))).isEmpty();
  }

  @Test
  void identityIsCheckedSeparatelyForEachBatchMember() {
    var valid = call("{\"userId\":\"a\"}");
    assertThat(check("[" + valid + "," + valid + "]")).isEmpty();
    assertThat(check("[" + valid + "," + call("{\"scope\":\"a\",\"scope\":\"b\"}") + "]"))
        .hasValueSatisfying(
            refused -> {
              assertThat(refused.id()).isNull();
              assertThat(refused.message())
                  .isEqualTo("scope is named more than once; name it once");
            });
  }
}
