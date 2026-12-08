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
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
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
 *
 * <p>{@code POST /api/v1/projection/sync} (#15) is the write path, off unless {@code
 * memory.server.projection.write-back} (409 and nothing written otherwise). Its body names {@code
 * userId}, an optional {@code namespace} and {@code agentId}, and {@code files}: the caller's
 * projection directory as it stands, each relative path ({@code name.md} or {@code
 * history/name.md}) mapped to its text, empty for a directory not yet rendered. More than {@code
 * memory.server.projection.max-files} files is answered 413 before anything is written, and files
 * that are not a projection (no projection {@code index.md}) 409. The files are written into a
 * fresh temporary directory, synced by {@code Memory.syncProjection} as the principal the request
 * names, narrowed against its credential (#458 S1; a credential must list {@code FILE_EDIT}) (every
 * edit an admission with the authority {@code FILE_EDIT} and the file's path as its writer; see
 * that method for the checks), and the answer is each changed file's outcome ({@code changes}) and
 * the directory as it now stands ({@code files}), which the caller writes back over its own: a file
 * absent from {@code files} is one the caller removes. Any other path is refused with 400 before
 * anything is written.
 */
@RestController
@RequestMapping("/api/v1/projection")
public class ProjectionController {

  /** A Windows drive prefix such as {@code C:}, refused like an absolute path. */
  private static final Pattern DRIVE = Pattern.compile("^[A-Za-z]:.*");

  /** A file a projection holds: a root {@code .md} file, or one under {@code history/}. */
  private static final Pattern PROJECTION_FILE =
      Pattern.compile("^(history/)?[A-Za-z0-9_][A-Za-z0-9._-]*\\.md$");

  /**
   * The most retractions one sync may make unless the request confirms them with {@link
   * #CONFIRM_FIELD} (#623; owner decision 2026-12-07). Counted before anything is written, as the
   * record files the sent {@code index.md} lists that are absent from {@code files}, which is what
   * this route reads as deletions ({@code DeletionEvidence.INDEX}).
   */
  static final int MAX_UNCONFIRMED_RETRACTIONS = 10;

  /**
   * The request field that confirms a sync retracting more than {@link
   * #MAX_UNCONFIRMED_RETRACTIONS} records (#623; owner decision 2026-12-07). Must equal {@link
   * SyncCommand}'s component name; {@code memory sync --allow-mass-retract} sends it.
   */
  static final String CONFIRM_FIELD = "allowMassRetract";

  private final Memory memory;
  private final ProjectionWriteBackSwitch writeBack;

  public ProjectionController(Memory memory, ProjectionWriteBackSwitch writeBack) {
    this.memory = memory;
    this.writeBack = writeBack;
  }

  /**
   * What a sync names.
   *
   * @param userId the user whose scope the projection renders
   * @param namespace the tenant; when absent, {@code default} under asserted identity and the
   *     credential's only tenant under a credential (#458 S1)
   * @param agentId the agent syncing on the user's behalf, if any (#83): its new files become its
   *     own memories
   * @param files the caller's projection directory: relative path to text, empty when not rendered
   * @param allowMassRetract true to let this sync retract more than {@link
   *     #MAX_UNCONFIRMED_RETRACTIONS} records (#623)
   */
  public record SyncCommand(
      String userId,
      String namespace,
      String agentId,
      Map<String, String> files,
      Boolean allowMassRetract) {}

  /** The caller's projection directory synced with its scope (#15); see the class javadoc. */
  @PostMapping("/sync")
  public ResponseEntity<ApiResponse<Map<String, Object>>> sync(@RequestBody SyncCommand command) {
    if (!writeBack.enabled()) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(
              ApiResponse.error(
                  "projection write-back is disabled ("
                      + ProjectionWriteBackSwitch.PROPERTY
                      + "=false)"));
    }
    var user = requireUser(command.userId());
    // Narrowed against the credential (#458 S1): its tenant, its partition and agent below, and
    // the FILE_EDIT authority every edit this sync admits carries.
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    var tenant = identity.tenant(command.namespace());
    identity.authority(com.integrallis.memory.api.provenance.WriteAuthority.FILE_EDIT);
    var who = identity.principal(tenant, user, command.agentId());
    var files = command.files() == null ? Map.<String, String>of() : command.files();
    if (files.size() > writeBack.maxFiles()) {
      return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE)
          .body(
              ApiResponse.error(
                  files.size()
                      + " files is more than one sync takes ("
                      + ProjectionWriteBackSwitch.MAX_FILES_PROPERTY
                      + "="
                      + writeBack.maxFiles()
                      + "); nothing was written"));
    }
    for (var path : files.keySet()) {
      if (path == null || !PROJECTION_FILE.matcher(path).matches()) {
        throw new IllegalArgumentException(
            "a projection file is name.md or history/name.md, not " + path);
      }
    }
    // A mass retraction must be confirmed (#623): the sent index is this route's only evidence
    // of a deletion, so a body holding index.md alone would otherwise retract every record it
    // lists. Counted before anything is written; history/ files are restored, never retracted.
    var retractions =
        com.integrallis.memory.core.projection.RenderState.listed(files).stream()
            .filter(path -> !path.startsWith("history/") && !files.containsKey(path))
            .count();
    if (retractions > MAX_UNCONFIRMED_RETRACTIONS
        && !Boolean.TRUE.equals(command.allowMassRetract())) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(
              ApiResponse.error(
                  retractions
                      + " record files are listed in index.md and missing from files, more than the "
                      + MAX_UNCONFIRMED_RETRACTIONS
                      + " one sync retracts unconfirmed; send \""
                      + CONFIRM_FIELD
                      + "\": true to retract them. Nothing was written"));
    }
    // The agent the credential acts through: an agent credential's own, named or not.
    var agentId = identity.agent(command.agentId());
    var scope = com.integrallis.memory.api.model.MemoryScope.of(tenant, user);
    if (agentId != null && !agentId.isBlank()) {
      scope = scope.withAgent(agentId);
    }
    Path root;
    try {
      root = Files.createTempDirectory("projection-sync-");
    } catch (IOException e) {
      throw new UncheckedIOException("cannot create a directory for the projection", e);
    }
    try {
      var dir = root.resolve("projection");
      for (var file : files.entrySet()) {
        var target = dir.resolve(file.getKey());
        var parent = target.getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }
        Files.writeString(target, file.getValue() == null ? "" : file.getValue());
      }
      com.integrallis.memory.core.projection.ProjectionWriteBack.Report report;
      try {
        // A temporary copy of the caller's directory holds no render state of this machine's:
        // the index.md the caller sent is the evidence of what was rendered (#623). A remote
        // memory sync sends an index restricted to its own local render state.
        report =
            memory.syncProjection(
                who,
                scope,
                dir,
                com.integrallis.memory.core.projection.ProjectionWriteBack.DeletionEvidence.INDEX);
      } catch (IllegalStateException notAProjection) {
        // Files that are not a projection this format wrote (no index.md): nothing was written.
        // 409, as the embedded command line exits 4 for the same directory.
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(ApiResponse.error(notAProjection.getMessage()));
      }
      var changes =
          report.changes().stream()
              .map(
                  change -> {
                    var row = new LinkedHashMap<String, Object>();
                    row.put("path", change.path());
                    row.put("recordId", change.recordId());
                    row.put("kind", change.kind().name());
                    row.put("detail", change.detail());
                    return (Map<String, Object>) row;
                  })
              .toList();
      var after = new java.util.TreeMap<String, String>();
      try (var walk = Files.walk(dir)) {
        for (var file : walk.filter(Files::isRegularFile).toList()) {
          var rel = dir.relativize(file).toString().replace('\\', '/');
          if (rel.endsWith(".md")) {
            after.put(rel, Files.readString(file, StandardCharsets.UTF_8));
          }
        }
      }
      var body = new LinkedHashMap<String, Object>();
      body.put("changes", changes);
      body.put("files", after);
      return ResponseEntity.ok(
          ApiResponse.success(
              body, changes.size() + " changed files; " + after.size() + " files rendered"));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot sync the projection", e);
    } finally {
      delete(root);
    }
  }

  private static void delete(Path root) {
    try (var walk = Files.walk(root)) {
      for (var path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    } catch (IOException e) {
      // The caller's own files, already synced; the OS clears its temporary directory.
      root.toFile().deleteOnExit();
    }
  }

  /** The projection's files as the caller may read them, in path order. */
  @GetMapping
  public ResponseEntity<ApiResponse<List<Map<String, Object>>>> list(
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId) {
    var user = requireUser(userId);
    var files =
        new MemoryResources(
                memory,
                namespaceOf(namespace),
                com.integrallis.memory.server.access.RequestIdentity.TOOLS)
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
    return new MemoryResources(
            memory, tenant, com.integrallis.memory.server.access.RequestIdentity.TOOLS)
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
    return com.integrallis.memory.server.access.RequestIdentity.current().tenant(namespace);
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
