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
package com.integrallis.memory.server.api;

import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.mcp.MemoryResources;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The scope's projection (#14) over REST (#193), read-only.
 *
 * <p>{@code GET /api/v1/projection?userId=&namespace=&agentId=} lists the files: each with its
 * {@code path}, a {@code description}, its {@code contentType}, and whether the caller may write
 * the scope ({@code writable}, false under a read-only attachment, #23). {@code GET
 * /api/v1/projection/{path}} answers one file's text under that content type, or 404 when the
 * projection has no such file.
 *
 * <p>Both go through memory-mcp's {@link MemoryResources}, the listing and reading the MCP
 * resources already serve, so they render {@code Memory.projection(who, scope)} as the principal
 * the request names: the user, or the agent acting for the user. Another user's or tenant's
 * memories are never in the scope, and under agent isolation (#83) another agent's memories are
 * absent from every file. Nothing is cached: each request renders afresh.
 *
 * <p>The projection is a map of relative paths, not a directory, so no request can reach the file
 * system. A path that climbs ({@code ..}), is absolute, carries a backslash or a drive letter, or
 * names nothing is still refused with 400 before anything renders: the answer to such a request is
 * a refusal, not "not found".
 */
@RestController
@RequestMapping("/api/v1/projection")
public class ProjectionController {

  private static final String DEFAULT_NAMESPACE = "default";

  /** A Windows drive prefix such as {@code C:}, refused like an absolute path. */
  private static final Pattern DRIVE = Pattern.compile("^[A-Za-z]:.*");

  private final Memory memory;

  public ProjectionController(Memory memory) {
    this.memory = memory;
  }

  /** The projection's files as the caller may read them, in path order. */
  @GetMapping
  public ResponseEntity<ApiResponse<List<Map<String, Object>>>> list(
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId) {
    var user = requireUser(userId);
    var files =
        new MemoryResources(memory, namespaceOf(namespace))
            .list(user, agentId).stream()
                .map(
                    spec -> {
                      var row = new LinkedHashMap<String, Object>();
                      row.put("path", spec.name());
                      row.put("description", spec.description());
                      row.put("contentType", spec.mimeType());
                      row.put("writable", spec.writable());
                      return (Map<String, Object>) row;
                    })
                .toList();
    return ResponseEntity.ok(ApiResponse.success(files, files.size() + " files"));
  }

  /** One file of the projection, under its own content type; 404 when there is no such file. */
  @GetMapping("/{*path}")
  public ResponseEntity<?> read(
      @PathVariable("path") String path,
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId) {
    var file = relativePath(path);
    var user = requireUser(userId);
    var tenant = namespaceOf(namespace);
    return new MemoryResources(memory, tenant)
        .read(MemoryResources.uriOf(tenant, user, file), user, agentId)
        .<ResponseEntity<?>>map(
            text ->
                ResponseEntity.ok()
                    .contentType(
                        MediaType.parseMediaType(
                            MemoryResources.mimeTypeOf(file) + ";charset=UTF-8"))
                    .body(text))
        .orElseGet(
            () ->
                ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiResponse.error("No projection file " + file)));
  }

  /**
   * The projection path a request names, without the separator the route captures; a 400 for one
   * that is empty, absolute, climbs out, or uses a backslash or a drive letter.
   */
  static String relativePath(String captured) {
    var path = captured != null && captured.startsWith("/") ? captured.substring(1) : captured;
    if (path == null || path.isBlank()) {
      throw new IllegalArgumentException("name a projection file, e.g. MEMORY.md");
    }
    if (path.startsWith("/")
        || path.indexOf('\\') >= 0
        || path.indexOf('\0') >= 0
        || DRIVE.matcher(path).matches()) {
      throw new IllegalArgumentException("a projection path is relative: " + path);
    }
    for (var segment : path.split("/", -1)) {
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        throw new IllegalArgumentException(
            "a projection path names a file inside the projection: " + path);
      }
    }
    return path;
  }

  private static String requireUser(String userId) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    return userId;
  }

  private static String namespaceOf(String namespace) {
    return namespace == null || namespace.isBlank() ? DEFAULT_NAMESPACE : namespace;
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest()
        .contentType(MediaType.APPLICATION_JSON)
        .body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(SecuredMemoryStore.AccessDeniedException.class)
  public ResponseEntity<ApiResponse<Void>> denied(SecuredMemoryStore.AccessDeniedException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN)
        .contentType(MediaType.APPLICATION_JSON)
        .body(ApiResponse.error(e.getMessage()));
  }
}
