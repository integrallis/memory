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
package com.integrallis.memory.mcp;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * One agent-callable memory tool: what it is called, what it does, what it takes, and how to run
 * it.
 *
 * <p>Framework-neutral by construction — no MCP SDK, no Spring, no serialization library on the
 * classpath. An adapter turns these specs into whatever its host expects (MCP tool registrations,
 * Spring AI {@code @Tool} beans, LangChain4j tool specifications); the descriptions and parameter
 * contracts live here so every host exposes the same tools with the same wording.
 *
 * <p>Descriptions are part of the contract, not decoration: they are the only thing a model reads
 * when deciding whether to call a tool, so they say when to use it, not merely what it does.
 *
 * @param name the tool name agents call
 * @param description what the tool does and when to reach for it
 * @param parameters the parameters, in the order a positional host should present them
 * @param handler runs the tool over named arguments and answers with text for the agent
 */
public record MemoryToolSpec(
    String name,
    String description,
    List<Parameter> parameters,
    Function<Map<String, Object>, String> handler) {

  public MemoryToolSpec {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(description, "description");
    parameters = List.copyOf(parameters);
    Objects.requireNonNull(handler, "handler");
  }

  /** Runs this tool. Missing optional arguments are the handler's business, not the caller's. */
  public String call(Map<String, Object> arguments) {
    return handler.apply(Map.copyOf(arguments));
  }

  /**
   * A tool parameter.
   *
   * @param name argument key
   * @param type JSON-schema type name ({@code string}, {@code integer}, {@code array}, {@code
   *     boolean})
   * @param description what it means
   * @param required whether the tool refuses without it
   */
  public record Parameter(String name, String type, String description, boolean required) {

    public static Parameter required(String name, String type, String description) {
      return new Parameter(name, type, description, true);
    }

    public static Parameter optional(String name, String type, String description) {
      return new Parameter(name, type, description, false);
    }
  }
}
