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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class DreamStageApplicabilityTest {
  @Test
  void actualStagesSeeEachOccurrenceAndAttributeTheirProposals() throws Exception {
    var input =
        new ObjectMapper()
            .readTree(
                """
        {"dataset":"control","unitId":"0","sessions":[
          {"id":"s1","at":"2023-01-01T00:00:00Z","turns":[
            {"id":"a","text":"A recurring statement.","role":"USER","speaker":"u"},
            {"id":"b","text":"A recurring statement.","role":"USER","speaker":"u"}]},
          {"id":"s2","at":"2023-01-02T00:00:00Z","turns":[
            {"id":"c","text":"A recurring statement.","role":"USER","speaker":"u"}]}]}
        """);
    var result = new ObjectMapper().valueToTree(DreamStageApplicability.measure(input));
    assertThat(result.path("records").size()).isEqualTo(3);
    assertThat(result.path("arms").size()).isEqualTo(6);
    assertThat(result.path("arms").get(0).path("changes").size()).isZero();
    assertThat(result.path("arms").get(1).path("changes").size()).isEqualTo(1);
    assertThat(result.path("arms").get(1).path("changes").get(0).path("stage").asText())
        .isEqualTo("duplicate-merge");
    assertThat(result.path("arms").get(4).path("changes").size()).isEqualTo(3);
  }

  @Test
  void duplicateOccurrenceIdentityIsRefused() throws Exception {
    var input =
        new ObjectMapper()
            .readTree(
                """
        {"dataset":"control","unitId":"0","sessions":[
          {"id":"s1","at":"2023-01-01T00:00:00Z","turns":[
            {"id":"same","text":"first","role":"USER","speaker":"u"},
            {"id":"same","text":"second","role":"USER","speaker":"u"}]}]}
        """);
    assertThatThrownBy(() -> DreamStageApplicability.measure(input))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void blankTurnsRemainInTheInputButDoNotBecomeRecurringStatements() throws Exception {
    var input =
        new ObjectMapper()
            .readTree(
                """
        {"dataset":"control","unitId":"0","sessions":[
          {"id":"s1","at":"2023-01-01T00:00:00Z","turns":[
            {"id":"a","text":"","role":"ASSISTANT","speaker":"assistant"}]},
          {"id":"s2","at":"2023-01-02T00:00:00Z","turns":[
            {"id":"b","text":"Unrelated content.","role":"USER","speaker":"user"}]}]}
        """);
    var result = new ObjectMapper().valueToTree(DreamStageApplicability.measure(input));
    assertThat(result.path("records").size()).isEqualTo(2);
    assertThat(result.path("arms").get(4).path("changes").size()).isZero();
  }
}
