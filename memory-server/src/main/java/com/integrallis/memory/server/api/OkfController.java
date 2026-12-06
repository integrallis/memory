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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.okf.OkfExport;
import com.integrallis.memory.core.okf.OkfImport;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * OKF v0.2 interchange over REST (#19, #20): a scope out as a bundle, a bundle in as records.
 *
 * <p>A bundle travels as a directory-shaped JSON object, {@code files}: each relative {@code .md}
 * path mapped to its text, which is what {@code OkfExport.renderTree} produces and what {@code
 * OkfBundle.load} reads from a directory. No archive format is parsed, and no request reaches the
 * server's file system by name: an import's files are written into a fresh temporary directory,
 * each path checked to stay inside it, and that directory is removed afterwards.
 *
 * <ul>
 *   <li>{@code GET /api/v1/okf/export?userId=&namespace=&agentId=} renders {@code
 *       Memory.exportOkf(who, scope)} as the principal the request names, so access control and
 *       agent isolation (#83) apply as they do to the projection.
 *   <li>{@code POST /api/v1/okf/import} with {@code userId}, {@code namespace}, an optional {@code
 *       agentId} and {@code files} runs {@code Memory.importOkf}: every concept is admitted with
 *       the authority {@code IMPORT}, through deduplication, contradiction, the write policy and
 *       the secured store's checks, and the answer is the import report (each concept's outcome,
 *       the keys kept only as {@code okf.*} metadata, the timestamps not read).
 * </ul>
 *
 * <p>A bundle the validator finds errors in (a concept with no front matter, no {@code type}) is
 * answered 422, with the validator's findings as {@code data}, and nothing of it is imported.
 *
 * <p>An import is bounded (#454 review): more than {@code memory.server.okf.max-files} files or
 * {@code max-bytes} bytes is answered 413, and paths that collide (a file that is also a directory,
 * names differing only in case) 400, before anything is written. The records and the bundle's
 * verifications take the trust the server's TrustPolicy gives the source {@code okf-import}.
 *
 * <p>Status codes: 403 when the caller may not act for the scope or the scope's write policy does
 * not admit {@code IMPORT} (nothing is read or written); 400 for a missing user, an empty bundle or
 * a path that is not a relative {@code .md} file inside the bundle. A concept refused by a
 * read-only attachment, the access policy or the PII policy is that concept's {@code REFUSED}
 * outcome in a 200 report, as the other concepts are imported.
 */
@RestController
@RequestMapping("/api/v1/okf")
public class OkfController {

  /** The source the server's TrustPolicy is asked about for an import (#454 review). */
  static final String IMPORT_SOURCE = "okf-import";

  private final Memory memory;
  private final OkfImportLimits limits;
  private final com.integrallis.memory.api.provenance.TrustPolicy trustPolicy;
  private final com.integrallis.memory.server.access.TrustCredentials trustCredentials;

  public OkfController(
      Memory memory,
      OkfImportLimits limits,
      com.integrallis.memory.api.provenance.TrustPolicy trustPolicy,
      com.integrallis.memory.server.access.TrustCredentials trustCredentials) {
    this.memory = memory;
    this.limits = limits;
    this.trustPolicy = trustPolicy;
    this.trustCredentials = trustCredentials;
  }

  /**
   * What an import names.
   *
   * @param userId the user whose segment receives the bundle
   * @param namespace the tenant; {@code default} when absent
   * @param agentId the agent importing on the user's behalf, if any (#83)
   * @param files the bundle: relative {@code .md} path to text
   */
  public record ImportCommand(
      @NotBlank String userId,
      String namespace,
      String agentId,
      @NotNull Map<String, String> files) {}

  /** The caller's scope exported as an OKF bundle, as the caller may read it. */
  @GetMapping("/export")
  public ResponseEntity<ApiResponse<Map<String, Object>>> export(
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    var tenant = namespaceOf(namespace);
    var tree =
        memory.exportOkf(principalOf(userId, tenant, agentId), MemoryScope.of(tenant, userId));
    var body = new LinkedHashMap<String, Object>();
    body.put("format", "okf-0.2");
    body.put("fileCount", tree.size());
    body.put("files", tree);
    return ResponseEntity.ok(ApiResponse.success(body, tree.size() + " files"));
  }

  /** A bundle imported into the caller's scope; the answer is the import report. */
  @PostMapping("/import")
  public ResponseEntity<ApiResponse<Map<String, Object>>> importBundle(
      @org.springframework.web.bind.annotation.RequestHeader(
              value = com.integrallis.memory.server.access.TrustCredentials.HEADER,
              required = false)
          String trustCredential,
      @Valid @RequestBody ImportCommand command) {
    if (command.files().isEmpty()) {
      throw new IllegalArgumentException("files is empty: an OKF bundle has at least one file");
    }
    limits.requireWithin(command.files());
    var tenant = namespaceOf(command.namespace());
    // An import admits with the IMPORT authority: a credential that may not write with it may not
    // import (#458 S1); under asserted identity this checks nothing.
    com.integrallis.memory.server.access.RequestIdentity.current()
        .authority(com.integrallis.memory.api.provenance.WriteAuthority.IMPORT);
    // Trust is the receiver's to assign (#454 review), and raised trust is bound to the
    // credential presented (#504 review): when the import source is trusted above REPORTED, only
    // its own X-Trust-Credential may import, and anyone else is refused before anything is read.
    var trust =
        trustCredentials
            .trustFor(
                trustPolicy,
                tenant,
                java.util.Optional.of(IMPORT_SOURCE),
                IMPORT_SOURCE,
                trustCredential)
            .trust();
    var who = principalOf(command.userId(), tenant, command.agentId());
    var scope = MemoryScope.of(tenant, command.userId());
    var agent =
        com.integrallis.memory.server.access.RequestIdentity.current().agent(command.agentId());
    if (agent != null && !agent.isBlank()) {
      scope = scope.withAgent(agent);
    }
    Path bundle;
    try {
      bundle = Files.createTempDirectory("okf-import-");
    } catch (IOException e) {
      throw new UncheckedIOException("cannot create a directory for the bundle", e);
    }
    try {
      OkfExport.writeTree(new TreeMap<>(command.files()), bundle);
      // The import source's trust, for the records and every verification their bundle carries.
      var report = memory.importOkf(who, scope, bundle, trust);
      return ResponseEntity.ok(
          ApiResponse.success(
              report.fields(),
              report.of(OkfImport.Outcome.ADMITTED).size()
                  + " admitted of "
                  + report.items().size()
                  + " concepts"));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write the bundle", e);
    } finally {
      delete(bundle);
    }
  }

  private static Principal principalOf(String userId, String tenant, String agentId) {
    // Under a credential, the credential's principal, the fields narrowed against it (#458 S1).
    return com.integrallis.memory.server.access.RequestIdentity.current()
        .principal(tenant, userId, agentId);
  }

  private static String namespaceOf(String namespace) {
    return com.integrallis.memory.server.access.RequestIdentity.current().tenant(namespace);
  }

  private static void delete(Path root) {
    try (var walk = Files.walk(root)) {
      for (var path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    } catch (IOException e) {
      // The bundle was the caller's own text, already imported or refused; a leftover temporary
      // directory is not a reason to fail the request, and the OS clears its temp directory.
      root.toFile().deleteOnExit();
    }
  }

  /** A bundle the validator found errors in: 422, with its findings, nothing imported. */
  @ExceptionHandler(com.integrallis.memory.core.okf.OkfValidator.InvalidBundleException.class)
  public ResponseEntity<ApiResponse<Map<String, Object>>> invalid(
      com.integrallis.memory.core.okf.OkfValidator.InvalidBundleException e) {
    return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT)
        .body(
            new ApiResponse<>(
                false, e.result().fields(), null, e.getMessage(), java.time.Instant.now()));
  }

  /** A bundle over memory.server.okf.max-files or max-bytes: 413, nothing imported. */
  @ExceptionHandler(OkfImportLimits.TooLargeException.class)
  public ResponseEntity<ApiResponse<Void>> tooLarge(OkfImportLimits.TooLargeException e) {
    return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE)
        .body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler({
    SecuredMemoryStore.AccessDeniedException.class,
    SecuredMemoryStore.ReadOnlyAttachmentException.class
  })
  public ResponseEntity<ApiResponse<Void>> denied(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }
}
