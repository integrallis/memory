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

import com.integrallis.models.api.ToolCall;
import com.integrallis.models.runtime.chat.ChatMessage;
import com.integrallis.models.runtime.chat.ChatRole;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RuntimeCompositionProtocolTest {

  @Test
  void loadsThePinnedFiveInteractionControl() {
    var protocol = RuntimeCompositionProtocol.loadDefault();

    assertThat(protocol.id()).isEqualTo("memory-tool-fidelity-v1");
    assertThat(protocol.interactions())
        .extracting(RuntimeCompositionProtocol.Interaction::id)
        .containsExactly(
            "cold-prose",
            "warm-prose",
            "first-tool-switch",
            "prose-switch-back",
            "tool-switch-back");
    assertThat(protocol.sha256()).matches("[0-9a-f]{64}");
  }

  @Test
  void singleModelArmsRetainOneLineageAndConstrainOnlyWhenRequested() {
    var protocol = RuntimeCompositionProtocol.loadDefault();
    var qwen = new ScriptedPart("qwen");

    var control =
        RuntimeCompositionProtocol.run(
            protocol,
            RuntimeCompositionProtocol.Arm.CONTROL,
            Map.of("qwen", qwen),
            interaction -> new RuntimeCompositionProtocol.Selection("qwen", "single-model"));

    assertThat(control.turns())
        .extracting(RuntimeCompositionProtocol.TurnResult::modelId)
        .containsOnly("qwen");
    assertThat(control.turns())
        .extracting(RuntimeCompositionProtocol.TurnResult::boundary)
        .containsExactly(
            RuntimeCompositionProtocol.Boundary.COLD,
            RuntimeCompositionProtocol.Boundary.SAME_MODEL_WARM,
            RuntimeCompositionProtocol.Boundary.SAME_MODEL_WARM,
            RuntimeCompositionProtocol.Boundary.SAME_MODEL_WARM,
            RuntimeCompositionProtocol.Boundary.SAME_MODEL_WARM);
    assertThat(qwen.constrainedCalls).containsOnly(false);
    assertThat(control.passed()).isTrue();

    qwen.reset();
    var constrained =
        RuntimeCompositionProtocol.run(
            protocol,
            RuntimeCompositionProtocol.Arm.RUNG_1,
            Map.of("qwen", qwen),
            interaction -> new RuntimeCompositionProtocol.Selection("qwen", "single-model"));

    assertThat(qwen.constrainedCalls).containsExactly(false, false, true, false, true);
    assertThat(constrained.passed()).isTrue();
  }

  @Test
  void dispatchArmRecordsFirstSwitchAndBothSwitchBacks() {
    var protocol = RuntimeCompositionProtocol.loadDefault();
    var qwen = new ScriptedPart("qwen");
    var needle = new ScriptedPart("needle");
    Map<String, ScriptedPart> parts = new LinkedHashMap<>();
    parts.put("qwen", qwen);
    parts.put("needle", needle);

    var run =
        RuntimeCompositionProtocol.run(
            protocol,
            RuntimeCompositionProtocol.Arm.RUNG_2,
            parts,
            interaction ->
                interaction.expectedRole().equals("tool")
                    ? new RuntimeCompositionProtocol.Selection("needle", "task=tool-use")
                    : new RuntimeCompositionProtocol.Selection("qwen", "task=chat"));

    assertThat(run.turns())
        .extracting(RuntimeCompositionProtocol.TurnResult::modelId)
        .containsExactly("qwen", "qwen", "needle", "qwen", "needle");
    assertThat(run.turns())
        .extracting(RuntimeCompositionProtocol.TurnResult::boundary)
        .containsExactly(
            RuntimeCompositionProtocol.Boundary.COLD,
            RuntimeCompositionProtocol.Boundary.SAME_MODEL_WARM,
            RuntimeCompositionProtocol.Boundary.FIRST_SWITCH,
            RuntimeCompositionProtocol.Boundary.SWITCH_BACK,
            RuntimeCompositionProtocol.Boundary.SWITCH_BACK);
    assertThat(qwen.calls).isEqualTo(3);
    assertThat(needle.calls).isEqualTo(2);
    assertThat(needle.constrainedCalls).containsOnly(true);
    assertThat(qwen.histories.get(2))
        .anySatisfy(
            message -> {
              assertThat(message.role()).isEqualTo(ChatRole.TOOL);
              assertThat(message.name()).isEqualTo("remember");
              assertThat(message.text()).contains("mem-2048");
            });
    assertThat(run.passed()).isTrue();
  }

  @Test
  void backgroundPreparationRunsBeforeEveryInvocationAndKnowsTheFinalTurn() {
    var protocol = RuntimeCompositionProtocol.loadDefault();
    var qwen = new ScriptedPart("qwen");
    List<String> prepared = new ArrayList<>();
    List<ChatRole> completionTailRoles = new ArrayList<>();

    var run =
        RuntimeCompositionProtocol.run(
            protocol,
            RuntimeCompositionProtocol.Arm.RUNG_3,
            Map.of("qwen", qwen),
            interaction -> new RuntimeCompositionProtocol.Selection("qwen", "single-model"),
            new RuntimeCompositionProtocol.TurnPreparation() {
              @Override
              public RuntimeCompositionProtocol.Preparation prepare(
                  String selected, List<ChatMessage> history, boolean finalTurn) {
                prepared.add(selected + ":" + history.getLast().text() + ":" + finalTurn);
                return new RuntimeCompositionProtocol.Preparation(7, "");
              }

              @Override
              public void complete(String selected, List<ChatMessage> history, boolean finalTurn) {
                completionTailRoles.add(history.getLast().role());
              }
            });

    assertThat(prepared).hasSize(5);
    assertThat(prepared.getFirst()).endsWith(":false");
    assertThat(prepared.getLast()).endsWith(":true");
    assertThat(completionTailRoles).hasSize(5).containsOnly(ChatRole.ASSISTANT, ChatRole.TOOL);
    assertThat(run.turns())
        .extracting(RuntimeCompositionProtocol.TurnResult::backgroundPrefillWaitMillis)
        .containsOnly(7L);
    assertThat(run.passed()).isTrue();
  }

  @Test
  void aFailedTurnDoesNotAbortTheProtocolAndCannotPass() {
    var protocol = RuntimeCompositionProtocol.loadDefault();
    var failing = new ScriptedPart("qwen");
    failing.failOn = "first-tool-switch";

    var run =
        RuntimeCompositionProtocol.run(
            protocol,
            RuntimeCompositionProtocol.Arm.RUNG_1,
            Map.of("qwen", failing),
            interaction -> new RuntimeCompositionProtocol.Selection("qwen", "single-model"));

    assertThat(run.turns()).hasSize(5);
    assertThat(run.turns().get(2).successful()).isFalse();
    assertThat(run.turns().get(2).error()).contains("scripted failure");
    assertThat(failing.histories.get(3))
        .anySatisfy(
            message -> {
              assertThat(message.role()).isEqualTo(ChatRole.USER);
              assertThat(message.text()).contains("Call remember");
            });
    assertThat(run.passed()).isFalse();
  }

  @Test
  void wrongToolArgumentsCannotPass() {
    var protocol = RuntimeCompositionProtocol.loadDefault();
    var wrong = new ScriptedPart("qwen");
    wrong.wrongArgumentsOn = "first-tool-switch";

    var run =
        RuntimeCompositionProtocol.run(
            protocol,
            RuntimeCompositionProtocol.Arm.RUNG_1,
            Map.of("qwen", wrong),
            interaction -> new RuntimeCompositionProtocol.Selection("qwen", "single-model"));

    assertThat(run.turns().get(2).schemaValid()).isTrue();
    assertThat(run.turns().get(2).argumentsExact()).isFalse();
    assertThat(run.turns().get(2).taskComplete()).isFalse();
    assertThat(wrong.histories.get(3))
        .noneMatch(message -> message.role() == ChatRole.TOOL && message.name().equals("remember"));
    assertThat(run.passed()).isFalse();
  }

  @Test
  void malformedToolProtocolDoesNotLeakIntoTheSharedHistory() {
    var protocol = RuntimeCompositionProtocol.loadDefault();
    var malformed = new ScriptedPart("qwen");
    malformed.malformedOn = "first-tool-switch";

    RuntimeCompositionProtocol.run(
        protocol,
        RuntimeCompositionProtocol.Arm.RUNG_1,
        Map.of("qwen", malformed),
        interaction -> new RuntimeCompositionProtocol.Selection("qwen", "single-model"));

    assertThat(malformed.histories.get(3))
        .noneSatisfy(message -> assertThat(message.text()).contains("needle-private-syntax"));
  }

  @Test
  void proseTurnsMarkToolMeasurementsAsNotApplicable() {
    var protocol = RuntimeCompositionProtocol.loadDefault();
    var qwen = new ScriptedPart("qwen");

    var run =
        RuntimeCompositionProtocol.run(
            protocol,
            RuntimeCompositionProtocol.Arm.CONTROL,
            Map.of("qwen", qwen),
            interaction -> new RuntimeCompositionProtocol.Selection("qwen", "single-model"));

    var prose = run.turns().getFirst();
    assertThat(prose.structuredOutput()).isNull();
    assertThat(prose.schemaValid()).isNull();
    assertThat(prose.toolSelectionExact()).isNull();
    assertThat(prose.argumentsExact()).isNull();
  }

  private static final class ScriptedPart implements RuntimeCompositionProtocol.ModelPart {
    private final String id;
    private final List<Boolean> constrainedCalls = new ArrayList<>();
    private final List<List<ChatMessage>> histories = new ArrayList<>();
    private int calls;
    private String failOn = "";
    private String wrongArgumentsOn = "";
    private String malformedOn = "";

    private ScriptedPart(String id) {
      this.id = id;
    }

    @Override
    public RuntimeCompositionProtocol.ModelCall invoke(
        RuntimeCompositionProtocol.Interaction interaction,
        List<ChatMessage> history,
        boolean constrained) {
      calls++;
      constrainedCalls.add(constrained);
      histories.add(List.copyOf(history));
      if (interaction.id().equals(failOn)) {
        throw new IllegalStateException("scripted failure");
      }
      if (interaction.id().equals(malformedOn)) {
        return new RuntimeCompositionProtocol.ModelCall(
            "<think>needle-private-syntax</think><tool_call>[]</tool_call>",
            "needle-private-syntax",
            List.of(),
            0,
            RuntimeCompositionProtocol.CallMetrics.zero());
      }
      if (interaction.expectedTool() != null) {
        String arguments =
            interaction.id().equals(wrongArgumentsOn)
                ? "{\"fact\":\"window seats\"}"
                : interaction.expectedArgumentsJson();
        return new RuntimeCompositionProtocol.ModelCall(
            "tool",
            "",
            List.of(ToolCall.of(0, interaction.expectedTool(), arguments)),
            0,
            RuntimeCompositionProtocol.CallMetrics.zero());
      }
      return new RuntimeCompositionProtocol.ModelCall(
          String.join(" ", interaction.expectedTextFragments()),
          String.join(" ", interaction.expectedTextFragments()),
          List.of(),
          0,
          RuntimeCompositionProtocol.CallMetrics.zero());
    }

    @Override
    public String id() {
      return id;
    }

    private void reset() {
      calls = 0;
      constrainedCalls.clear();
      histories.clear();
      failOn = "";
      wrongArgumentsOn = "";
      malformedOn = "";
    }
  }
}
