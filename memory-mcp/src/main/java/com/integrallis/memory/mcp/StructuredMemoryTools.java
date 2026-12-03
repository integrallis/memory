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

import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.TemporalQuery;
import com.integrallis.memory.facade.StructuredMemorySession;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Structured lifecycle tools bound by the host to one authenticated principal and scope. */
public final class StructuredMemoryTools {
  private final StructuredMemorySession session;
  private final Principal principal;
  private final java.util.function.Function<Map<String, Object>, String> render;

  public StructuredMemoryTools(
      StructuredMemorySession session,
      Principal principal,
      java.util.function.Function<Map<String, Object>, String> render) {
    this.session = Objects.requireNonNull(session, "session");
    this.principal = Objects.requireNonNull(principal, "principal");
    this.render = Objects.requireNonNull(render, "render");
  }

  public List<MemoryToolSpec> specs() {
    return List.of(
        tool(
            "cantor_ingest",
            "Submit structured evidence; invalid metadata stays pending, and source must match the authenticated writer.",
            "events",
            "array",
            args -> Map.of("receipts", session.ingestEvents(principal, events(args, "events")))),
        tool(
            "cantor_resolve",
            "Submit an authorized, time-bounded review resolution; pending values are never promoted.",
            "resolutions",
            "array",
            args ->
                Map.of("receipts", session.resolvePending(principal, events(args, "resolutions")))),
        tool(
            "cantor_retrieve",
            "Retrieve current support at explicit valid and known times; review and audit metadata remain separate.",
            "query",
            "object",
            args -> session.retrieve(principal, query(object(args.get("query"))))),
        new MemoryToolSpec(
            "cantor_snapshot",
            "Read the authenticated scope's complete audit history, including pending evidence.",
            List.of(),
            args -> {
              if (!args.isEmpty())
                throw notExactly(args.keySet(), java.util.Set.of(), "tool cantor_snapshot");
              return render.apply(session.snapshot(principal));
            }));
  }

  private MemoryToolSpec tool(
      String name,
      String description,
      String argument,
      String type,
      java.util.function.Function<Map<String, Object>, Map<String, Object>> action) {
    return new MemoryToolSpec(
        name,
        description,
        List.of(MemoryToolSpec.Parameter.required(argument, type, argument)),
        args -> {
          if (!args.keySet().equals(java.util.Set.of(argument)))
            throw notExactly(args.keySet(), java.util.Set.of(argument), "tool " + name);
          return render.apply(action.apply(args));
        });
  }

  public static TemporalQuery query(Map<String, Object> values) {
    var fields = java.util.Set.of("question", "validAt", "knownAt", "k", "candidateLimit", "mode");
    if (!values.keySet().equals(fields)) {
      throw notExactly(values.keySet(), fields, "a query");
    }
    if (!(values.get("question") instanceof String question)
        || !(values.get("mode") instanceof String mode)) {
      throw new IllegalArgumentException("Question and mode must be strings");
    }
    return new TemporalQuery(
        question,
        integer(values.get("validAt")),
        integer(values.get("knownAt")),
        Math.toIntExact(integer(values.get("k"))),
        Math.toIntExact(integer(values.get("candidateLimit"))),
        mode);
  }

  private static long integer(Object value) {
    if (value instanceof Long number) return number;
    if (value instanceof Integer number) return number.longValue();
    throw new IllegalArgumentException("Time and limits must be JSON integers");
  }

  /** Parses the shared bounded structured event-list contract without coercing JSON fields. */
  public static List<Map<String, Object>> events(Map<String, Object> args, String key) {
    if (!(args.get(key) instanceof List<?> list) || list.isEmpty() || list.size() > 256) {
      throw new IllegalArgumentException("Require 1..256 records");
    }
    var result = new ArrayList<Map<String, Object>>();
    for (var value : list) result.add(object(value));
    return result;
  }

  /** Copies a JSON-shaped object while rejecting non-string field names. */
  public static Map<String, Object> object(Object value) {
    if (!(value instanceof Map<?, ?> map)
        || map.keySet().stream().anyMatch(key -> !(key instanceof String))) {
      throw new IllegalArgumentException("Expected a JSON object");
    }
    var result = new java.util.LinkedHashMap<String, Object>();
    map.forEach((key, field) -> result.put((String) key, field));
    return result;
  }

  /** The 400 for a body that is not exactly {@code fields}, naming what is extra and missing. */
  private static IllegalArgumentException notExactly(
      java.util.Set<String> named, java.util.Set<String> fields, String what) {
    var unknown = new java.util.TreeSet<>(named);
    unknown.removeAll(fields);
    var missing = new java.util.TreeSet<>(fields);
    missing.removeAll(named);
    return new IllegalArgumentException(
        (unknown.isEmpty() ? "" : "unknown fields " + unknown + "; ")
            + (missing.isEmpty() ? "" : "missing fields " + missing + "; ")
            + what
            + " takes "
            + new java.util.TreeSet<>(fields));
  }
}
