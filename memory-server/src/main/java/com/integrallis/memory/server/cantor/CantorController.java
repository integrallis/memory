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
package com.integrallis.memory.server.cantor;

import com.integrallis.memory.server.api.dto.ApiResponse;
import com.integrallis.memory.server.guarded.GuardedSessions;
import com.integrallis.memory.server.structured.StructuredAccess;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Authenticated source-to-answer path over the same durable guarded session. */
@RestController
@RequestMapping("/api/v1/cantor/{tenant}/{subject}")
@ConditionalOnProperty(name = "memory.server.cantor.enabled", havingValue = "true")
public class CantorController {
  private final StructuredAccess access;
  private final GuardedSessions sessions;
  private final GroundedAdmission admission;
  private final CantorAnswerer answerer;
  private final CantorCatalog catalog;
  private final SupersessionImpact impact;

  public CantorController(
      @Qualifier("guardedAccess") StructuredAccess access,
      GuardedSessions sessions,
      GroundedAdmission admission,
      CantorAnswerer answerer,
      CantorCatalog catalog,
      SupersessionImpact impact) {
    this.access = access;
    this.sessions = sessions;
    this.admission = admission;
    this.answerer = answerer;
    this.catalog = catalog;
    this.impact = impact;
  }

  @PostMapping("/documents")
  public ApiResponse<Object> documents(
      @RequestHeader(value = "Authorization", required = false) String auth,
      @PathVariable String tenant,
      @PathVariable String subject,
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "GroundedAdmission.validateRequest: REQUEST_FIELDS")
          @RequestBody
          Map<String, Object> body) {
    var who = access.authenticate(auth);
    return ApiResponse.success(admission.ingest(sessions.session(who, tenant, subject), who, body));
  }

  @PostMapping("/answer")
  public ApiResponse<Object> answer(
      @RequestHeader(value = "Authorization", required = false) String auth,
      @PathVariable String tenant,
      @PathVariable String subject,
      @com.integrallis.memory.server.api.RequestKeys({
            "question",
            "validAt",
            "knownAt",
            "resourceId",
            "environment",
            "k",
            "candidateLimit",
            "maxHops"
          })
          @RequestBody
          Map<String, Object> body) {
    var who = access.authenticate(auth);
    return ApiResponse.success(answerer.answer(sessions.session(who, tenant, subject), who, body));
  }

  /**
   * What a proposed replacement would retire, computed without admitting it.
   *
   * <p>Answers the question supersession otherwise leaves silent: accepting this value for this key
   * removes the incumbent, and with it every fact that was reachable only through the incumbent.
   * The body names the key and the proposed value; the reply names what leaves the answerable set.
   */
  @PostMapping("/impact")
  public ApiResponse<Object> impact(
      @RequestHeader(value = "Authorization", required = false) String auth,
      @PathVariable String tenant,
      @PathVariable String subject,
      @com.integrallis.memory.server.api.RequestKeys({
            "entity",
            "relation",
            "value",
            "resourceId",
            "environment",
            "validAt",
            "knownAt",
            "k",
            "candidateLimit",
            "depth",
            "factCap"
          })
          @RequestBody
          Map<String, Object> body) {
    var who = access.authenticate(auth);
    return ApiResponse.success(impact.preview(sessions.session(who, tenant, subject), who, body));
  }

  @GetMapping("/capabilities")
  public ApiResponse<Object> capabilities(
      @RequestHeader(value = "Authorization", required = false) String auth,
      @PathVariable String tenant,
      @PathVariable String subject) {
    var who = access.authenticate(auth);
    var snapshot = sessions.session(who, tenant, subject).snapshot(who);
    var report = new LinkedHashMap<String, Object>();
    report.put("pipeline", "cantor-integrated-v1");
    report.put("retrievalMode", "alias_bm25");
    report.put("perHopRetrieval", true);
    report.put("sourceGrounding", true);
    report.put("guardedAdmission", true);
    report.put("finalVerifier", false);
    report.put("catalogVersion", catalog.settings().contract().catalogVersion());
    report.put("catalogSha256", CatalogBinding.schemaSha256(catalog));
    report.put("journalConfigurationSha256", snapshot.get("journal_configuration_sha256"));
    report.put(
        "templateAuthority",
        admission.templateAuthority().name().toLowerCase(java.util.Locale.ROOT));
    report.put("declaredWordings", admission.declaredWordings());
    report.put("confirmFromNeighbourhood", answerer.confirmsFromNeighbourhood());
    report.put("maxDetours", answerer.maxDetours());
    report.put("beamWidth", answerer.beamWidth());
    report.put("supersessionImpactPreview", true);
    report.put("classSha256", classHashes());
    return ApiResponse.success(Map.copyOf(report));
  }

  private static Map<String, String> classHashes() {
    var hashes = new LinkedHashMap<String, String>();
    for (String name :
        List.of(
            "com.integrallis.memory.server.cantor.CantorCatalog",
            "com.integrallis.memory.server.cantor.CatalogBinding",
            "com.integrallis.memory.server.cantor.CantorConfiguration",
            "com.integrallis.memory.server.cantor.CantorController",
            "com.integrallis.memory.server.cantor.RecordedCantorModel",
            "com.integrallis.memory.server.cantor.GroundedAdmission",
            "com.integrallis.memory.server.cantor.RelationTemplates",
            "com.integrallis.memory.server.cantor.CantorAnswerer",
            "com.integrallis.memory.server.cantor.SupersessionImpact",
            "com.integrallis.memory.facade.GuardedMemorySession",
            "com.integrallis.memory.core.temporal.GuardedTemporalMemory",
            "com.integrallis.memory.core.temporal.TemporalRetrieval",
            "com.integrallis.memory.core.temporal.HistoricalAliasRanking",
            "com.integrallis.memory.api.temporal.TemporalQuery")) {
      try (var in =
          CantorController.class.getResourceAsStream("/" + name.replace('.', '/') + ".class")) {
        if (in == null)
          throw new IllegalStateException("Compiled class identity unavailable: " + name);
        hashes.put(
            name,
            HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(in.readAllBytes())));
      } catch (IOException error) {
        throw new UncheckedIOException(error);
      } catch (NoSuchAlgorithmException error) {
        throw new IllegalStateException(error);
      }
    }
    return Map.copyOf(hashes);
  }

  @ExceptionHandler(SecurityException.class)
  ResponseEntity<ApiResponse<Object>> forbidden() {
    return ResponseEntity.status(HttpStatus.FORBIDDEN)
        .body(ApiResponse.error("CANTOR scope denied"));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<ApiResponse<Object>> invalid() {
    return ResponseEntity.badRequest().body(ApiResponse.error("Invalid CANTOR request"));
  }

  @ExceptionHandler(IllegalStateException.class)
  ResponseEntity<ApiResponse<Object>> stopped() {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .body(ApiResponse.error("CANTOR operation stopped; inspect retained evidence"));
  }

  @ExceptionHandler(UncheckedIOException.class)
  ResponseEntity<ApiResponse<Object>> storage() {
    sessions.storageFailure();
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(ApiResponse.error("Storage outcome uncertain; inspect before retry"));
  }
}
