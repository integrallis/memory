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
package com.integrallis.memory.api.provenance;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Whose authority a write carries (#22).
 *
 * <p>The segments differ most on <em>who may write</em>: human-authored files, hooks and verifiers
 * in coding; the agent and a consolidation job in harnesses; a pipeline under a schema in knowledge
 * layers. Admission already decides; this records whose authority each decision carried, so a
 * deployment can say who may admit and who may supersede ({@code WritePolicy}), and an auditor can
 * read it from every journal line.
 *
 * <p>Distinct from {@link Trust}, which asks how much a claim should be believed. A human edit can
 * carry a low-trust claim; a pipeline can carry an authoritative one.
 *
 * <p>Carried on the record's metadata under {@link #KEY}, like trust. Each surface stamps its own:
 * REST takes it from the request, MCP stamps {@link #AGENT_TOOL}, consolidation stamps {@link
 * #CONSOLIDATION}. A write that reaches the secured surface without one is refused.
 */
public enum WriteAuthority {
  /** A person, directly. */
  HUMAN,
  /** An integration hook that captured the write without the agent choosing to (an advisor). */
  HOOK,
  /** A process that checked the memory against a source of truth. */
  VERIFIER,
  /** The agent, writing through its own reasoning. */
  AGENT,
  /** The agent, through an explicit memory tool call. */
  AGENT_TOOL,
  /** An edit to a projected file. */
  FILE_EDIT,
  /** A pipeline under a schema (ingestion, ETL). */
  PIPELINE,
  /** A bulk import from an external bundle. */
  IMPORT,
  /** This system's own consolidation, compaction or summarisation. */
  CONSOLIDATION;

  /** Metadata key carrying a record's write authority. */
  public static final String KEY = "authority";

  /**
   * The authority a record's metadata declares.
   *
   * @return the declared authority, or empty when none is declared — never a default, because the
   *     surfaces refuse a missing authority rather than inventing one
   * @throws IllegalArgumentException when a value is declared but names no authority: a misspelled
   *     authority must not pass as absent, nor as a different one
   */
  public static Optional<WriteAuthority> of(Map<String, String> metadata) {
    if (metadata == null) {
      return Optional.empty();
    }
    var declared = metadata.get(KEY);
    if (declared == null || declared.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(parse(declared));
  }

  /** One authority by name, in any case. */
  public static WriteAuthority parse(String name) {
    try {
      return valueOf(name.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException(
          "unknown write authority '"
              + name.trim()
              + "'; expected one of "
              + java.util.Arrays.toString(values()),
          e);
    }
  }
}
