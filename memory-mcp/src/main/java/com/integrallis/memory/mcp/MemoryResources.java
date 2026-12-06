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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A user's memory as MCP resources (#17): one resource per file of the scope's projection
 * (#13/#14), listed and read as that user, so access control and agent isolation apply exactly as
 * they do to the tools. Reading renders the projection afresh; nothing is cached, so a resource is
 * never older than the store.
 *
 * <p>MCP resources are read-only in the protocol. Each listing says whether the caller may write
 * the scope (#23); writes go through {@link MemoryTools}, which answers a read-only scope with a
 * message rather than an exception.
 */
public final class MemoryResources {

  /** The scheme every resource uri carries. */
  public static final String SCHEME = "memory://";

  private static final String MARKDOWN = "text/markdown";

  private static final String TEXT = "text/plain";

  private final Memory memory;
  private final String tenant;
  private final ToolCallers callers;

  public MemoryResources(Memory memory, String tenant) {
    this(memory, tenant, ToolCallers.ASSERTED);
  }

  /** Resources read as {@code callers} says (#458 S1); see {@link ToolCallers}. */
  public MemoryResources(Memory memory, String tenant, ToolCallers callers) {
    this.memory = Objects.requireNonNull(memory, "memory");
    this.tenant = Objects.requireNonNull(tenant, "tenant");
    this.callers = Objects.requireNonNull(callers, "callers");
  }

  /** The user's projection as resources, in path order, as the user may read it. */
  public List<MemoryResourceSpec> list(String userId) {
    return list(userId, null);
  }

  /**
   * The user's projection as resources, as {@code agentId} acting for the user may read it (#83):
   * under agent isolation another agent's memories are absent from every file. A null or blank
   * agent is the user.
   */
  public List<MemoryResourceSpec> list(String userId, String agentId) {
    var who = principalOf(userId, agentId);
    var scope = MemoryScope.of(tenant, userId);
    var writable =
        memory.secured().attachments().modeFor(who, scope).orElse(AccessMode.READ_WRITE)
            == AccessMode.READ_WRITE;
    var out = new ArrayList<MemoryResourceSpec>();
    memory
        .projection(who, scope)
        .forEach(
            (path, text) ->
                out.add(
                    new MemoryResourceSpec(
                        uriOf(tenant, userId, path),
                        path,
                        describe(path, text) + (writable ? "" : " (read-only for this caller)"),
                        mimeTypeOf(path),
                        writable)));
    return List.copyOf(out);
  }

  /**
   * The media type of a projection file, by its path: {@code text/markdown} for the {@code .md}
   * files the projection renders today, {@code text/plain} for anything else it might. One rule for
   * the MCP listing and for the REST read (#193), so the two never name a file differently.
   *
   * @param path a projection path, as listed
   * @return the media type, without parameters
   */
  public static String mimeTypeOf(String path) {
    return Objects.requireNonNull(path, "path").endsWith(".md") ? MARKDOWN : TEXT;
  }

  /**
   * The resource's current text as {@code userId} (and {@code agentId} acting for that user, #83)
   * may read it, or empty when the uri names no file of that user's projection. The caller is
   * always the principal the surface is bound to, never whoever the uri names (#610): a uri naming
   * another user or tenant reads as nothing, whatever files that user has.
   *
   * @param uri the resource uri, {@code memory://<tenant>/<user>/<path>}
   * @param userId the user the surface acts for
   * @param agentId the agent acting for that user, or null
   * @return the file's text, or empty when the uri names another tenant or user, or no file
   */
  public Optional<String> read(String uri, String userId, String agentId) {
    Objects.requireNonNull(uri, "uri");
    Objects.requireNonNull(userId, "userId");
    if (!uri.startsWith(SCHEME)) {
      return Optional.empty();
    }
    var parts = uri.substring(SCHEME.length()).split("/", 3);
    if (parts.length < 3) {
      return Optional.empty();
    }
    var uriTenant = decode(parts[0]);
    var uriUser = decode(parts[1]);
    if (!uriTenant.equals(tenant) || !uriUser.equals(userId)) {
      return Optional.empty();
    }
    return Optional.ofNullable(
        memory
            .projection(principalOf(userId, agentId), MemoryScope.of(tenant, userId))
            .get(parts[2]));
  }

  private Principal principalOf(String userId, String agentId) {
    return callers.principal(tenant, userId, agentId);
  }

  /** The uri of a projection file. */
  public static String uriOf(String tenant, String userId, String path) {
    return SCHEME + encode(tenant) + "/" + encode(userId) + "/" + path;
  }

  private static String describe(String path, String text) {
    return switch (path) {
      case "index.md" -> "OKF bundle index of this memory";
      case "MEMORY.md" -> "Index of the current memories: read this first";
      case "log.md" -> "The admission journal, newest first";
      case "history/index.md" -> "Index of the closed readings";
      case "history/CLOSED.md" -> "Superseded and retracted readings, kept for audit";
      default -> {
        var marker = "\ndescription: ";
        var at = text.indexOf(marker);
        if (at < 0) {
          yield path;
        }
        var end = text.indexOf('\n', at + marker.length());
        var quoted = text.substring(at + marker.length(), end < 0 ? text.length() : end);
        var description = quoted.length() >= 2 ? quoted.substring(1, quoted.length() - 1) : quoted;
        yield (path.startsWith("history/") ? "Closed reading: " : "") + description;
      }
    };
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String decode(String value) {
    return URLDecoder.decode(value, StandardCharsets.UTF_8);
  }
}
