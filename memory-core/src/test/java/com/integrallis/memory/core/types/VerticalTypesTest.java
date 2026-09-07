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
package com.integrallis.memory.core.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.types.VerticalTypes;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Declared verticals, pinned at the properties that keep a config file from lying.
 *
 * <p>The parser's job is not merely to read a file. It is to refuse anything it does not fully
 * understand, because a vertical that quietly dropped a policy key would behave like the server
 * while its operator believed otherwise — and a benchmark run against it would report that the
 * setting does not matter, which is this project's most expensive recurring failure.
 */
class VerticalTypesTest {

  private static List<String> lines(String... text) {
    return List.of(text);
  }

  @Test
  @DisplayName("the three worked verticals parse into the policies they declare")
  void parsesTheDocumentedExample() {
    var specs =
        VerticalTypes.parse(
            lines(
                "# typeId\tdisplayName\tttl\tforgetting\tpolicy",
                "contract-clause\tContract clause\tnone\tnever\tretrieveNum=40",
                "support-ticket\tSupport ticket\tP90D\tnever\textractClaims=false",
                "policy-document\tPolicy document\tnone\tnever\textractClaims=true retrieveNum=40"),
            "example");

    assertThat(specs).hasSize(3);
    assertThat(specs.get(0).policy().retrieveNum()).contains(40);
    assertThat(specs.get(0).policy().extractClaims()).isEmpty();
    // The case the whole feature exists for: a ticket body is not a set of claims.
    assertThat(specs.get(1).policy().extractClaims()).contains(false);
    assertThat(specs.get(1).ttl().defaultTtl()).isPresent();
    assertThat(specs.get(2).policy().describe()).isEqualTo("extractClaims=true retrieveNum=40");
  }

  @Test
  @DisplayName("a type with no policy column inherits, and says so")
  void noPolicyColumnMeansInherit() {
    var specs = VerticalTypes.parse(lines("notes\tNotes\tnone\tnever"), "example");

    assertThat(specs.get(0).policy().inheritsEverything()).isTrue();
    assertThat(specs.get(0).policy().describe()).isEqualTo("inherits");
  }

  @Test
  @DisplayName("an unknown policy key fails loudly rather than being dropped")
  void unknownPolicyKeyIsFatal() {
    assertThatThrownBy(
            () -> VerticalTypes.parse(lines("thing\tThing\tnone\tnever\tgraphHops=3"), "example"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("unknown policy key")
        .hasMessageContaining("graphhops");
  }

  @Test
  @DisplayName("errors name the line they came from")
  void errorsNameTheLine() {
    assertThatThrownBy(
            () ->
                VerticalTypes.parse(
                    lines("ok\tOk\tnone\tnever", "broken\tBroken\tnot-a-duration\tnever"),
                    "verticals.tsv"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("verticals.tsv:2");
  }

  @Test
  @DisplayName("a duplicate id in one file is an error, not a silent last-one-wins")
  void duplicateIdsAreRejected() {
    assertThatThrownBy(
            () ->
                VerticalTypes.parse(
                    lines("dup\tOne\tnone\tnever", "dup\tTwo\tnone\tnever"), "example"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("duplicate typeId");
  }

  @Test
  @DisplayName("declared verticals register alongside the built-ins and keep their policy")
  void registerAlongsideBuiltIns() {
    var specs =
        VerticalTypes.parse(lines("ticket\tTicket\tnone\tnever\textractClaims=false"), "example");
    var registry = TypeRegistry.withBuiltIns();
    for (var spec : specs) {
      registry = registry.register(spec);
    }

    assertThat(registry.spec("ticket").orElseThrow().policy().extractClaims()).contains(false);
    assertThat(registry.spec("semantic").orElseThrow().policy().inheritsEverything()).isTrue();
  }
}
