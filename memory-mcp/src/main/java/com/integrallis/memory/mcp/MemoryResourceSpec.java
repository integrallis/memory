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

import java.util.Objects;

/**
 * One MCP resource, framework-neutral like {@link MemoryToolSpec}: a host binds it to its SDK's
 * resource type and serves {@link MemoryResources#read} for its uri.
 *
 * @param uri {@code memory://<tenant>/<user>/<path>}, the path being the projection's (#13)
 * @param name the projection path, which is what a client shows
 * @param description what the file is; says when the scope is read-only for the caller
 * @param mimeType {@code text/markdown}
 * @param writable whether the caller's writes to this scope are accepted (#23): false when the
 *     caller is attached read-only. Resources are read through MCP; writes go through the tools,
 *     which refuse with a message on a read-only scope.
 */
public record MemoryResourceSpec(
    String uri, String name, String description, String mimeType, boolean writable) {

  public MemoryResourceSpec {
    Objects.requireNonNull(uri, "uri");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(description, "description");
    Objects.requireNonNull(mimeType, "mimeType");
  }
}
