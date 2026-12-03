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
import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.api.temporal.ScopedTemporalQuery;
import com.integrallis.memory.facade.GuardedMemorySession;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Guarded lifecycle tools: the host binds principal, scope and retrieval resource before
 * registration. Write tools retain the authenticated partition-wide policy; resource binding
 * applies to retrieval. Full audit access requires a separate host opt-in via auditSpecs().
 */
public final class GuardedMemoryTools {
  private final GuardedMemorySession session;
  private final Principal principal;
  private final String catalogVersion;
  private final ResourceDescriptor resource;
  private final java.util.function.Function<Map<String, Object>, String> render;

  /** Binds retrieval intent before tools are exposed; arguments cannot replace this tuple. */
  public GuardedMemoryTools(
      GuardedMemorySession session,
      Principal principal,
      String catalogVersion,
      ResourceDescriptor resource,
      java.util.function.Function<Map<String, Object>, String> render) {
    this.session = Objects.requireNonNull(session, "session");
    this.principal = Objects.requireNonNull(principal, "principal");
    this.catalogVersion = Objects.requireNonNull(catalogVersion, "catalogVersion");
    this.resource = Objects.requireNonNull(resource, "resource");
    this.render = Objects.requireNonNull(render, "render");
  }

  /** Returns framework-neutral definitions using the same authenticated persistent session. */
  public List<MemoryToolSpec> specs() {
    return List.of(
        tool(
            "cantor_guarded_ingest",
            "Submit structured evidence; invalid metadata stays pending, and source must match the authenticated writer.",
            "events",
            "array",
            args ->
                Map.of(
                    "receipts",
                    session.ingestEvents(principal, StructuredMemoryTools.events(args, "events")))),
        tool(
            "cantor_guarded_resolve",
            "Submit an authorized, time-bounded review resolution; pending values are never promoted.",
            "resolutions",
            "array",
            args ->
                Map.of(
                    "receipts",
                    session.resolvePending(
                        principal, StructuredMemoryTools.events(args, "resolutions")))),
        tool(
            "cantor_guarded_retrieve",
            "Retrieve current support at explicit valid and known times; ineligible audit text is excluded.",
            "query",
            "object",
            args ->
                session.retrieveScoped(
                    principal,
                    new ScopedTemporalQuery(
                        StructuredMemoryTools.query(
                            StructuredMemoryTools.object(args.get("query"))),
                        catalogVersion,
                        resource))));
  }

  /** Explicit audit-only registration; these definitions are absent from default specs(). */
  public List<MemoryToolSpec> auditSpecs() {
    return List.of(
        new MemoryToolSpec(
            "cantor_guarded_snapshot",
            "Read the authenticated scope's complete audit history, including pending evidence.",
            List.of(),
            args -> {
              if (!args.isEmpty())
                throw notExactly(args.keySet(), java.util.Set.of(), "tool cantor_guarded_snapshot");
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
