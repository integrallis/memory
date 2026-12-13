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
package com.integrallis.memory.langchain4j;

import com.integrallis.memory.mcp.MemoryToolSpec;
import com.integrallis.memory.mcp.ToolAnswers;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonRawSchema;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * LangChain4j tools from the shared memory catalog, including the catalog's refusal messages.
 *
 * <p>The host supplies specs with its own caller binding, for example {@link
 * com.integrallis.memory.mcp.MemoryTools} with an authenticated {@link
 * com.integrallis.memory.mcp.ToolCallers}. Neither model arguments nor LangChain4j's chat memory id
 * establish identity. A multi-user host must resolve and bind its caller before constructing or
 * selecting this provider; a fixed provider shares that same binding across invocations.
 */
public final class MemoryToolProvider implements ToolProvider {
  private static final int MAX_ARGUMENT_CHARS = 1_048_576;
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private static final TypeReference<Map<String, Object>> ARGUMENTS = new TypeReference<>() {};
  private final ToolProviderResult tools;

  /**
   * Adapts the supplied catalog; duplicate tool names are refused.
   *
   * @param specs host-bound catalog, optionally filtered by the host's read/write policy
   */
  public MemoryToolProvider(List<MemoryToolSpec> specs) {
    var registered = new LinkedHashMap<ToolSpecification, ToolExecutor>();
    var names = new java.util.HashSet<String>();
    for (var spec : List.copyOf(specs)) {
      if (!names.add(spec.name())) throw new IllegalArgumentException("duplicate tool name");
      registered.put(specification(spec), (request, memoryId) -> execute(spec, request));
    }
    tools = new ToolProviderResult(Collections.unmodifiableMap(registered));
  }

  @Override
  public ToolProviderResult provideTools(ToolProviderRequest request) {
    return tools;
  }

  private static ToolSpecification specification(MemoryToolSpec spec) {
    var schema = JsonObjectSchema.builder().additionalProperties(false);
    for (var p : spec.parameters()) {
      switch (p.type()) {
        case "string" -> schema.addStringProperty(p.name(), p.description());
        case "integer" -> schema.addIntegerProperty(p.name(), p.description());
        case "number" -> schema.addNumberProperty(p.name(), p.description());
        case "boolean" -> schema.addBooleanProperty(p.name(), p.description());
        case "object" ->
            schema.addProperty(
                p.name(),
                JsonObjectSchema.builder()
                    .description(p.description())
                    .additionalProperties(true)
                    .build());
        case "array" ->
            schema.addProperty(
                p.name(),
                JsonArraySchema.builder()
                    .description(p.description())
                    .items(JsonRawSchema.builder().schema("{}").build())
                    .build());
        default -> throw new IllegalArgumentException("unsupported catalog parameter type");
      }
    }
    schema.required(
        spec.parameters().stream()
            .filter(MemoryToolSpec.Parameter::required)
            .map(MemoryToolSpec.Parameter::name)
            .toList());
    return ToolSpecification.builder()
        .name(spec.name())
        .description(spec.description())
        .parameters(schema.build())
        .build();
  }

  private static String execute(MemoryToolSpec spec, ToolExecutionRequest request) {
    Map<String, Object> args;
    try {
      if (!Objects.equals(request.name(), spec.name())) throw new IllegalArgumentException();
      var raw = request.arguments();
      if (raw == null || raw.length() > MAX_ARGUMENT_CHARS) throw new IllegalArgumentException();
      var tree = JSON.readTree(raw);
      if (tree == null || !tree.isObject()) throw new IllegalArgumentException();
      var declared = new java.util.HashSet<String>();
      for (var p : spec.parameters()) {
        declared.add(p.name());
        var value = tree.get(p.name());
        if (value == null || value.isNull()) {
          if (p.required()) throw new IllegalArgumentException();
        } else if (!hasType(value, p.type())) {
          throw new IllegalArgumentException();
        }
      }
      if (!declared.containsAll(tree.propertyNames())) throw new IllegalArgumentException();
      args = JSON.convertValue(tree, ARGUMENTS);
      args.values().removeIf(Objects::isNull);
    } catch (RuntimeException malformed) {
      return ToolAnswers.CANNOT
          + "arguments must be one JSON object matching the tool's declared parameters";
    }
    try {
      return spec.call(args);
    } catch (RuntimeException failed) {
      // The catalog handles its own actionable refusals. Host-handler failures can expose paths,
      // credentials or caller identities, so they do not become model-visible exception text.
      return ToolAnswers.FAILED;
    }
  }

  private static boolean hasType(JsonNode value, String type) {
    return switch (type) {
      case "string" -> value.isString();
      case "integer" -> value.isIntegralNumber() && value.canConvertToInt();
      case "number" -> value.isNumber();
      case "boolean" -> value.isBoolean();
      case "array" -> value.isArray();
      case "object" -> value.isObject();
      default -> false;
    };
  }
}
