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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.models.api.ToolCall;
import com.integrallis.models.runtime.chat.ChatMessage;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Shared, deterministic control and accounting for the runtime-composition experiment. */
final class RuntimeCompositionProtocol {
  private static final String RESOURCE = "/runtime-composition/tool-fidelity-v1.json";
  private static final ObjectMapper JSON = new ObjectMapper();

  enum Arm {
    CONTROL(false),
    RUNG_1(true),
    RUNG_2(true),
    RUNG_3(true);

    private final boolean constrainedTools;

    Arm(boolean constrainedTools) {
      this.constrainedTools = constrainedTools;
    }
  }

  enum Boundary {
    COLD,
    SAME_MODEL_WARM,
    FIRST_SWITCH,
    SWITCH_BACK
  }

  record Interaction(
      String id,
      String taskType,
      String query,
      String expectedRole,
      List<String> expectedTextFragments,
      String expectedTool,
      String expectedArgumentsJson,
      String toolResult) {
    Interaction {
      id = requireText(id, "id");
      taskType = requireText(taskType, "taskType");
      query = requireText(query, "query");
      expectedRole = requireText(expectedRole, "expectedRole");
      expectedTextFragments =
          expectedTextFragments == null ? List.of() : List.copyOf(expectedTextFragments);
      if (!expectedRole.equals("prose") && !expectedRole.equals("tool")) {
        throw new IllegalArgumentException("expectedRole must be prose or tool");
      }
      if (expectedRole.equals("tool")) {
        requireText(expectedTool, "expectedTool");
        requireText(expectedArgumentsJson, "expectedArgumentsJson");
        requireText(toolResult, "toolResult");
      }
    }

    boolean expectsTool() {
      return expectedTool != null;
    }
  }

  record Fixture(
      int schemaVersion,
      String id,
      String provenance,
      List<Interaction> interactions,
      String sha256) {
    Fixture {
      if (schemaVersion != 1) {
        throw new IllegalArgumentException("unsupported protocol schema: " + schemaVersion);
      }
      id = requireText(id, "id");
      provenance = requireText(provenance, "provenance");
      interactions = List.copyOf(Objects.requireNonNull(interactions, "interactions"));
      if (interactions.size() != 5) {
        throw new IllegalArgumentException(
            "runtime composition requires exactly five interactions");
      }
      sha256 = requireText(sha256, "sha256");
    }
  }

  record Selection(String modelId, String reason) {
    Selection {
      modelId = requireText(modelId, "modelId");
      reason = requireText(reason, "reason");
    }
  }

  @FunctionalInterface
  interface Selector {
    Selection select(Interaction interaction);
  }

  @FunctionalInterface
  interface TurnPreparation {
    Preparation prepare(String selectedModelId, List<ChatMessage> history, boolean finalTurn);

    default void complete(String selectedModelId, List<ChatMessage> history, boolean finalTurn) {}

    static TurnPreparation none() {
      return (selectedModelId, history, finalTurn) -> Preparation.none();
    }
  }

  record Preparation(long waitMillis, String failure) {
    Preparation {
      if (waitMillis < 0) {
        throw new IllegalArgumentException("waitMillis must not be negative");
      }
      failure = failure == null ? "" : failure;
    }

    static Preparation none() {
      return new Preparation(0, "");
    }
  }

  interface ModelPart {
    String id();

    ModelCall invoke(Interaction interaction, List<ChatMessage> history, boolean constrained);
  }

  record ModelCall(
      String output,
      String content,
      List<ToolCall> toolCalls,
      long constraintPreparationMillis,
      CallMetrics metrics) {
    ModelCall {
      output = output == null ? "" : output;
      content = content == null ? "" : content;
      toolCalls = List.copyOf(Objects.requireNonNull(toolCalls, "toolCalls"));
      if (constraintPreparationMillis < 0) {
        throw new IllegalArgumentException("constraintPreparationMillis must not be negative");
      }
      metrics = Objects.requireNonNull(metrics, "metrics");
    }
  }

  record CallMetrics(
      long tokenizationMillis,
      long promptPreparationMillis,
      long prefillMillis,
      long timeToFirstTokenMillis,
      long decodeMillis,
      long totalMillis,
      int promptTokens,
      int completionTokens,
      boolean cacheSupported,
      int cacheInputTokens,
      int cacheReadInputTokens,
      int cacheWriteInputTokens,
      double decodeTokensPerSecond,
      long currentRssBytes,
      long peakRssBytes,
      long heapUsedBytes,
      long nonHeapUsedBytes,
      long directBufferBytes,
      long nativeReservedBytes,
      long nativeCommittedBytes) {
    static CallMetrics zero() {
      return new CallMetrics(0, 0, 0, -1, 0, 0, 0, 0, false, 0, 0, 0, 0, -1, -1, 0, 0, 0, -1, -1);
    }
  }

  record TurnResult(
      String interactionId,
      String taskType,
      String modelId,
      String routeReason,
      Boundary boundary,
      boolean constrained,
      long routingMillis,
      long backgroundPrefillWaitMillis,
      String backgroundPrefillFailure,
      long constraintPreparationMillis,
      long invocationWallClockMillis,
      long endToEndMillis,
      boolean successful,
      Boolean structuredOutput,
      Boolean schemaValid,
      Boolean toolSelectionExact,
      Boolean argumentsExact,
      boolean taskComplete,
      String output,
      String outputSha256,
      String error,
      CallMetrics metrics) {}

  record Run(Arm arm, List<TurnResult> turns, boolean complete, boolean passed) {
    Run {
      turns = List.copyOf(turns);
      if (passed && (!complete || turns.stream().anyMatch(turn -> !turn.taskComplete()))) {
        throw new IllegalArgumentException(
            "a passing run must be complete with every task complete");
      }
    }
  }

  private RuntimeCompositionProtocol() {}

  static Fixture loadDefault() {
    try (InputStream input = RuntimeCompositionProtocol.class.getResourceAsStream(RESOURCE)) {
      if (input == null) {
        throw new IllegalStateException("missing protocol resource " + RESOURCE);
      }
      byte[] bytes = input.readAllBytes();
      RawFixture raw = JSON.readValue(bytes, RawFixture.class);
      return new Fixture(
          raw.schemaVersion(), raw.id(), raw.provenance(), raw.interactions(), sha256(bytes));
    } catch (IOException failure) {
      throw new IllegalStateException("cannot load protocol resource " + RESOURCE, failure);
    }
  }

  static Run run(
      Fixture fixture, Arm arm, Map<String, ? extends ModelPart> parts, Selector selector) {
    return run(fixture, arm, parts, selector, TurnPreparation.none());
  }

  static Run run(
      Fixture fixture,
      Arm arm,
      Map<String, ? extends ModelPart> parts,
      Selector selector,
      TurnPreparation turnPreparation) {
    Objects.requireNonNull(fixture, "fixture");
    Objects.requireNonNull(arm, "arm");
    Objects.requireNonNull(parts, "parts");
    Objects.requireNonNull(selector, "selector");
    Objects.requireNonNull(turnPreparation, "turnPreparation");
    List<ChatMessage> history = new ArrayList<>();
    List<TurnResult> results = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    String previous = null;

    for (int interactionIndex = 0;
        interactionIndex < fixture.interactions().size();
        interactionIndex++) {
      Interaction interaction = fixture.interactions().get(interactionIndex);
      long turnStarted = System.nanoTime();
      long routingStarted = System.nanoTime();
      Selection selection = selector.select(interaction);
      long routingMillis = elapsedMillis(routingStarted);
      ModelPart part = parts.get(selection.modelId());
      if (part == null) {
        throw new IllegalArgumentException("no model part named " + selection.modelId());
      }
      if (!part.id().equals(selection.modelId())) {
        throw new IllegalArgumentException("model part id does not match its binding");
      }
      Boundary boundary = boundary(previous, selection.modelId(), seen);
      boolean constrained = arm.constrainedTools && interaction.expectsTool();
      List<ChatMessage> promptHistory = new ArrayList<>(history);
      ChatMessage userMessage = ChatMessage.user(interaction.query());
      promptHistory.add(userMessage);
      Preparation preparation =
          Objects.requireNonNull(
              turnPreparation.prepare(
                  selection.modelId(),
                  List.copyOf(promptHistory),
                  interactionIndex == fixture.interactions().size() - 1),
              "turn preparation");
      long invocationStarted = System.nanoTime();
      try {
        ModelCall call = part.invoke(interaction, List.copyOf(promptHistory), constrained);
        long invocationMillis = elapsedMillis(invocationStarted);
        Assessment assessment = assess(interaction, call);
        history.add(userMessage);
        appendResponse(history, interaction, call, assessment);
        turnPreparation.complete(
            selection.modelId(),
            List.copyOf(history),
            interactionIndex == fixture.interactions().size() - 1);
        long endToEndMillis = elapsedMillis(turnStarted);
        results.add(
            new TurnResult(
                interaction.id(),
                interaction.taskType(),
                selection.modelId(),
                selection.reason(),
                boundary,
                constrained,
                routingMillis,
                preparation.waitMillis(),
                preparation.failure(),
                call.constraintPreparationMillis(),
                invocationMillis,
                endToEndMillis,
                true,
                assessment.structuredOutput(),
                assessment.schemaValid(),
                assessment.toolSelectionExact(),
                assessment.argumentsExact(),
                assessment.taskComplete(),
                call.output(),
                sha256(call.output().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "",
                call.metrics()));
      } catch (RuntimeException failure) {
        long invocationMillis = elapsedMillis(invocationStarted);
        history.add(userMessage);
        long endToEndMillis = elapsedMillis(turnStarted);
        results.add(
            new TurnResult(
                interaction.id(),
                interaction.taskType(),
                selection.modelId(),
                selection.reason(),
                boundary,
                constrained,
                routingMillis,
                preparation.waitMillis(),
                preparation.failure(),
                0,
                invocationMillis,
                endToEndMillis,
                false,
                interaction.expectsTool() ? Boolean.FALSE : null,
                interaction.expectsTool() ? Boolean.FALSE : null,
                interaction.expectsTool() ? Boolean.FALSE : null,
                interaction.expectsTool() ? Boolean.FALSE : null,
                false,
                "",
                sha256(new byte[0]),
                failure.getClass().getSimpleName() + ": " + failure.getMessage(),
                CallMetrics.zero()));
      }
      seen.add(selection.modelId());
      previous = selection.modelId();
    }
    boolean complete = results.size() == fixture.interactions().size();
    boolean passed =
        complete
            && results.stream().allMatch(result -> result.successful() && result.taskComplete());
    return new Run(arm, results, complete, passed);
  }

  private static Assessment assess(Interaction interaction, ModelCall call) {
    if (!interaction.expectsTool()) {
      String normalized = call.content().toLowerCase(Locale.ROOT);
      boolean hasExpectedText =
          interaction.expectedTextFragments().stream()
              .map(value -> value.toLowerCase(Locale.ROOT))
              .allMatch(normalized::contains);
      boolean noUnexpectedCalls = call.toolCalls().isEmpty();
      return new Assessment(null, null, null, null, hasExpectedText && noUnexpectedCalls);
    }

    boolean structured = call.toolCalls().size() == 1;
    if (!structured) {
      return new Assessment(false, false, false, false, false);
    }
    ToolCall actual = call.toolCalls().getFirst();
    JsonNode expectedArguments = parseObject(interaction.expectedArgumentsJson());
    JsonNode actualArguments = parseObjectOrNull(actual.argumentsJson());
    boolean schemaValid =
        actualArguments != null
            && actualArguments.isObject()
            && actualArguments
                .propertyStream()
                .map(Map.Entry::getKey)
                .collect(java.util.stream.Collectors.toSet())
                .equals(
                    expectedArguments
                        .propertyStream()
                        .map(Map.Entry::getKey)
                        .collect(java.util.stream.Collectors.toSet()));
    boolean selectionExact = actual.name().equals(interaction.expectedTool());
    boolean argumentsExact = schemaValid && actualArguments.equals(expectedArguments);
    return new Assessment(
        true, schemaValid, selectionExact, argumentsExact, selectionExact && argumentsExact);
  }

  private static void appendResponse(
      List<ChatMessage> history, Interaction interaction, ModelCall call, Assessment assessment) {
    if (interaction.expectsTool() && Boolean.TRUE.equals(assessment.structuredOutput())) {
      history.add(ChatMessage.assistantToolCalls(call.content(), call.toolCalls()));
      if (Boolean.TRUE.equals(assessment.toolSelectionExact())
          && Boolean.TRUE.equals(assessment.argumentsExact())) {
        history.add(ChatMessage.tool(interaction.expectedTool(), interaction.toolResult()));
      }
    } else if (!interaction.expectsTool() && !call.content().isBlank()) {
      history.add(ChatMessage.assistant(call.content()));
    } else if (!interaction.expectsTool() && !call.output().isBlank()) {
      history.add(ChatMessage.assistant(call.output()));
    }
  }

  private static long elapsedMillis(long startedNanos) {
    return (System.nanoTime() - startedNanos) / 1_000_000L;
  }

  private static Boundary boundary(String previous, String selected, Set<String> seen) {
    if (previous == null) {
      return Boundary.COLD;
    }
    if (previous.equals(selected)) {
      return Boundary.SAME_MODEL_WARM;
    }
    return seen.contains(selected) ? Boundary.SWITCH_BACK : Boundary.FIRST_SWITCH;
  }

  private static JsonNode parseObject(String value) {
    JsonNode parsed = parseObjectOrNull(value);
    if (parsed == null || !parsed.isObject()) {
      throw new IllegalArgumentException("expectedArgumentsJson must be a JSON object");
    }
    return parsed;
  }

  private static JsonNode parseObjectOrNull(String value) {
    try {
      return JSON.readTree(value);
    } catch (IOException failure) {
      return null;
    }
  }

  private static String sha256(byte[] bytes) {
    try {
      return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 unavailable", failure);
    }
  }

  private static String requireText(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(field + " must not be blank");
    }
    return value;
  }

  private record RawFixture(
      int schemaVersion, String id, String provenance, List<Interaction> interactions) {}

  private record Assessment(
      Boolean structuredOutput,
      Boolean schemaValid,
      Boolean toolSelectionExact,
      Boolean argumentsExact,
      boolean taskComplete) {}
}
