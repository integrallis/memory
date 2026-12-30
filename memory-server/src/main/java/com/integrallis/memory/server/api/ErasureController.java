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

import com.integrallis.memory.api.erasure.ErasureAuthority;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.api.dto.ApiResponse;
import com.integrallis.memory.server.cantor.CantorModel;
import com.integrallis.memory.server.guarded.GuardedSessions;
import com.integrallis.memory.server.structured.StructuredSessions;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The erasure endpoint: destroys one segment, on the record, or refuses.
 *
 * <p>Kept apart from {@code MemoryApiController} because it is a different kind of operation with a
 * different caller. That controller serves agents and applications reading and writing memory; this
 * one serves whoever runs the deletion side of a privacy process, and its only route destroys data
 * irreversibly. Mixing them would mean one authorisation story covering both.
 *
 * <p><b>Note what {@code DELETE /memories/{type}/{id}} is not.</b> It retires a memory — a
 * RETRACTED claim, history still answerable. That is the correct behaviour for an application
 * deleting something, and it is <em>not</em> erasure. Anyone fulfilling a right-to-erasure request
 * through that route would leave the data present and merely marked untrue. The two are separate
 * endpoints because they are separate obligations.
 *
 * <h2>The gates, and why each one is here</h2>
 *
 * <ol>
 *   <li><b>Disabled by default</b> ({@code memory.server.erasure.enabled}). A route that destroys
 *       tenant data should not exist on a server nobody configured for it, and off it does not: the
 *       controller is not registered, so a scan cannot tell the feature apart from a build that
 *       lacks it, whatever method, path variant or body it sends.
 *   <li><b>Authorised by an {@link ErasureAuthority}, which denies by default.</b> Enabling the
 *       route grants nothing. The classic destructive-endpoint failure is a flag flipped to expose
 *       a route with authorisation assumed to live somewhere else; here, exposing it and stopping
 *       leaves every call refused.
 *   <li><b>The caller must echo the segment it means to destroy</b>, written {@code tenant/subject}
 *       ({@code confirmSegment}). This is the blast-radius control: erasure acts on a whole segment
 *       and ignores narrowing, so a mis-scoped request destroys a tenant rather than a record.
 *       Requiring the target to be stated twice turns a typo into a refusal. The echo is the
 *       readable form and deliberately not {@code MemoryScope.segmentKey()}, which joins its parts
 *       with 0x1F — a confirmation an operator cannot type is not a control.
 *   <li><b>A request id is mandatory and is not generated here.</b> It correlates the erasure with
 *       the demand that obliged it. A system that invents its own ticket numbers cannot show why
 *       any particular erasure happened.
 *   <li><b>Dry run</b> reports what would go without touching it, so an operator can confirm the
 *       scope before an irreversible call rather than after.
 * </ol>
 *
 * <p><b>What is deliberately not built here.</b> Dual control — two approvers for one erasure — is
 * a real enterprise requirement and is <em>not</em> implemented: the confirmation echo above is one
 * person typing something twice, which is protection against error and not against a single bad
 * actor. That belongs in an {@link ErasureAuthority} implementation, which can hold a request open
 * until a second approval arrives, and the SPI is shaped to allow it. Saying so plainly because a
 * confirmation step is easy to mistake for four-eyes when it is nothing of the kind.
 */
@RestController
@RequestMapping("/api/v1/admin/erasure")
// Absent unless enabled (#454 review): a disabled server has no such route, so every method and
// path variant answers exactly as any path this build lacks. A 404 from inside the handler came
// only after binding and validation, and an interceptor in front of it still left 405s and Allow.
// Parsed once, strictly, by ErasureSwitch (#469 review), as /api/v1/config and the startup line
// read it.
@org.springframework.context.annotation.Conditional(ErasureSwitch.Enabled.class)
public class ErasureController {

  /**
   * {@code hidden} until the purge pass, {@code removed} once it has removed the lines, {@code
   * cannot-redact} when the journal cannot remove them at all (#317).
   */
  static String journalState(com.integrallis.memory.api.erasure.ErasureCertificate certificate) {
    if (!certificate.journalRedactable()) {
      return "cannot-redact";
    }
    return certificate.purgeStatus() == com.integrallis.memory.api.erasure.PurgeStatus.PURGED
        ? "removed"
        : "hidden";
  }

  private static final Logger log = LoggerFactory.getLogger(ErasureController.class);

  private final Memory memory;
  private final ErasureAuthority authority;
  private final boolean enabled;
  private final ObjectProvider<GuardedSessions> guarded;
  private final ObjectProvider<StructuredSessions> structured;
  private final ObjectProvider<CantorModel> cantor;

  public ErasureController(
      Memory memory,
      ErasureAuthority authority,
      ErasureSwitch erasureSwitch,
      ObjectProvider<GuardedSessions> guarded,
      ObjectProvider<StructuredSessions> structured,
      ObjectProvider<CantorModel> cantor) {
    this.memory = memory;
    this.authority = authority;
    this.enabled = erasureSwitch.enabled();
    this.guarded = guarded;
    this.structured = structured;
    this.cantor = cantor;
  }

  /**
   * What the caller must supply.
   *
   * @param tenantId the tenant owning the segment
   * @param subjectId the subject whose memories go
   * @param requestId the erasure request being fulfilled, from the privacy process
   * @param issuedBy who the caller says is performing it: handed to the {@link ErasureAuthority} as
   *     an unauthenticated claim, never certified (#474). The certificate's issuer is the approver
   *     the authority established from the credential.
   * @param confirmSegment must equal {@code tenantId/subjectId}, restated by hand
   * @param dryRun report the scope without erasing
   */
  public record ErasureCommand(
      @NotBlank String tenantId,
      @NotBlank String subjectId,
      @NotBlank String requestId,
      @NotBlank String issuedBy,
      @NotBlank String confirmSegment,
      boolean dryRun) {}

  @PostMapping
  public ResponseEntity<ApiResponse<Map<String, Object>>> erase(
      @Valid @RequestBody ErasureCommand command,
      @RequestHeader(value = "X-Erasure-Credential", required = false) String credential) {

    if (!enabled) {
      // 404, not 403: a disabled destructive route should be indistinguishable from one that does
      // not exist in this build.
      return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }

    // The bearer credential must reach the segment (#458 S1): the tenant wall before the erasure
    // authority is asked. Under the bootstrap token this checks nothing, as before.
    com.integrallis.memory.server.access.RequestIdentity.requireSegment(
        command.tenantId(), command.subjectId());
    var scope = MemoryScope.of(command.tenantId(), command.subjectId());
    // The human name for the segment, not MemoryScope.segmentKey(): that one joins the tenant and
    // subject with 0x1F, which is not a character an operator can type, paste into a ticket, or put
    // in a JSON string without escaping it. A confirmation nobody can produce is not a safety
    // control, so the thing being confirmed has to be legible.
    var label = command.tenantId() + "/" + command.subjectId();

    if (!label.equals(command.confirmSegment())) {
      return ResponseEntity.status(HttpStatus.BAD_REQUEST)
          .body(
              ApiResponse.error(
                  "confirmSegment must equal the segment being erased; expected "
                      + label
                      + " and got "
                      + command.confirmSegment()));
    }

    var request =
        new ErasureAuthority.Request(
            label,
            command.requestId(),
            command.issuedBy(),
            Optional.ofNullable(credential).filter(value -> !value.isBlank()));

    // No credential, no authority asked (owner decision B on #474); a throwing authority denies.
    var decision = ErasureAuthority.decide(authority, request);

    if (decision instanceof ErasureAuthority.Decision.Denied denied) {
      // Logged at warn: refused erasures are exactly as interesting to an auditor as granted ones,
      // and a run of them is what an attack looks like.
      log.warn("erasure refused for request {}: {}", command.requestId(), denied.reason());
      return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(denied.reason()));
    }
    var allowed = (ErasureAuthority.Decision.Allowed) decision;
    var approvedBy = allowed.approvedBy();

    if (command.dryRun()) {
      var body = new LinkedHashMap<String, Object>();
      body.put("segment", label);
      body.put("requestId", command.requestId());
      body.put("wouldEraseRecords", memory.engine().records(scope.segment()).size());
      body.put("erased", false);
      return ResponseEntity.ok(ApiResponse.success(body, "Dry run — nothing was erased"));
    }

    // The guarded and structured sessions keep the subject's operations in their own journal,
    // outside Memory (#309). They are erased first, in the same exclusive section of the segment
    // that Memory.erase runs in (it re-enters it), so a failure there erases nothing of the rest.
    // The CANTOR model receipts (request and reply of every recorded call, outside the data
    // directory) are deleted after the guarded session is erased, so a request still in flight over
    // that session either recorded its call before this point or is refused (#331).
    var structuredErased = new int[1];
    var receiptsErased = new int[1];
    // One erasure, one lock order (#317): Memory.erase takes the purge lock, then the segment's
    // exclusion, writes the write-ahead ledger entry, and then runs these stores' erasures before
    // its own. Each records the erasure's epoch for the restore guard.
    com.integrallis.memory.api.erasure.ErasureCertificate certificate;
    try {
      certificate =
          memory.erase(
              // As the approver the authority established, acting for the subject (#474): never
              // the subject itself, and never the body's issuedBy.
              allowed.principalFor(scope),
              scope,
              command.requestId(),
              begun -> {
                var epoch = begun.segmentEpoch();
                var guardedSessions = guarded.getIfAvailable();
                if (guardedSessions != null) {
                  structuredErased[0] += guardedSessions.eraseRestored(scope, epoch);
                }
                var structuredSessions = structured.getIfAvailable();
                if (structuredSessions != null) {
                  structuredErased[0] += structuredSessions.eraseRestored(scope, epoch);
                }
                var cantorModel = cantor.getIfAvailable();
                if (cantorModel != null) {
                  receiptsErased[0] = cantorModel.eraseRestored(scope, epoch);
                }
              });
    } catch (com.integrallis.memory.core.MemoryStore.DuplicateErasureRequestException duplicate) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(ApiResponse.error(duplicate.getMessage()));
    }

    var body = new LinkedHashMap<String, Object>();
    body.put("segment", label);
    body.put("requestId", certificate.requestId());
    body.put("erasedAt", certificate.erasedAt().toString());
    body.put("recordsErased", certificate.recordsErased());
    body.put("method", certificate.method().name());
    body.put("issuedBy", certificate.issuedBy());
    body.put("approvedBy", approvedBy);
    body.put("complete", certificate.complete());
    // Reported rather than hidden behind `complete`: an operator who has to finish the job by hand
    // needs to know whether the trail was reached. At erasure the segment's journal lines are
    // hidden, not yet removed or counted (#317): the count exists only once the purge pass has
    // removed them, so it is null until then rather than a number nobody computed.
    body.put("journal", journalState(certificate));
    body.put(
        "journalEntriesRedacted",
        certificate.journalEntriesRedacted().isPresent()
            ? certificate.journalEntriesRedacted().getAsInt()
            : null);
    // The guarded or structured journal's entries for the subject, deleted and compacted out of
    // structured.log (#309); 0 when neither deployment is on or the subject had none.
    body.put("structuredEntriesErased", structuredErased[0]);
    // The recorded CANTOR model calls made for the segment, deleted from the receipts directory
    // (#331); 0 when CANTOR records no receipts or the segment had none.
    body.put("cantorReceiptsErased", receiptsErased[0]);
    putPurge(body, certificate);

    if (!certificate.complete()) {
      log.error(
          "erasure for request {} destroyed {} records but could NOT redact the admission journal;"
              + " entries naming segment {} may remain and need manual removal",
          certificate.requestId(),
          certificate.recordsErased(),
          label);
    } else {
      log.info(
          "erasure for request {} destroyed {} records in segment {}, approved by {}",
          certificate.requestId(),
          certificate.recordsErased(),
          label,
          approvedBy);
    }

    // 200 either way. The records are hidden in both cases, and a non-2xx would invite a retry of
    // an
    // operation that has already happened. `complete` is the field that says whether anything is
    // still owed.
    return ResponseEntity.ok(
        ApiResponse.success(
            body,
            certificate.complete()
                ? "Segment erased; its bytes leave the disk by " + certificate.purgeDeadline()
                : "Segment erased, but the admission journal could not be redacted"));
  }

  private static final tools.jackson.databind.json.JsonMapper RECORD_COMMAND_JSON =
      tools.jackson.databind.json.JsonMapper.builder()
          .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  /** Author/type erasure is a separate, strict command: a typo must never widen the selection. */
  @PostMapping(value = "/records", consumes = "application/json")
  public ResponseEntity<ApiResponse<Map<String, Object>>> eraseRecords(
      @RequestBody
          @RequestKeys({
            "tenantId",
            "subjectId",
            "requestId",
            "issuedBy",
            "confirmSegment",
            "author",
            "type",
            "dryRun"
          })
          String json,
      @RequestHeader(value = "X-Erasure-Credential", required = false) String credential) {
    try {
      var command =
          RECORD_COMMAND_JSON.readValue(
              json, new tools.jackson.core.type.TypeReference<Map<String, Object>>() {});
      if (command == null) {
        throw new IllegalArgumentException("record-erasure body must be an object");
      }
      return selectedRecords(command, credential);
    } catch (tools.jackson.core.JacksonException malformed) {
      return ResponseEntity.badRequest()
          .body(ApiResponse.error("record-erasure body must be one JSON object with unique keys"));
    } catch (IllegalArgumentException invalid) {
      return ResponseEntity.badRequest().body(ApiResponse.error(invalid.getMessage()));
    }
  }

  private ResponseEntity<ApiResponse<Map<String, Object>>> selectedRecords(
      Map<String, Object> command, String credential) {
    if (!enabled) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }
    var tenant = requiredText(command, "tenantId");
    var subject = requiredText(command, "subjectId");
    com.integrallis.memory.server.access.RequestIdentity.requireSegment(tenant, subject);
    var scope = MemoryScope.of(tenant, subject);
    var label = tenant + "/" + subject;
    var requestId = requiredText(command, "requestId");
    var issuer = requiredText(command, "issuedBy");
    var author = requiredText(command, "author");
    var type =
        command.containsKey("type")
            ? Optional.of(requiredText(command, "type"))
            : Optional.<String>empty();
    if (!label.equals(requiredText(command, "confirmSegment"))) {
      throw new org.springframework.web.server.ResponseStatusException(
          HttpStatus.BAD_REQUEST, "confirmSegment must equal the selected partition");
    }
    if (command.containsKey("dryRun") && !(command.get("dryRun") instanceof Boolean)) {
      throw new org.springframework.web.server.ResponseStatusException(
          HttpStatus.BAD_REQUEST, "dryRun must be a boolean");
    }
    var decision =
        ErasureAuthority.decide(
            authority,
            new ErasureAuthority.Request(
                label,
                requestId,
                issuer,
                Optional.ofNullable(credential).filter(value -> !value.isBlank())));
    if (decision instanceof ErasureAuthority.Decision.Denied denied) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(denied.reason()));
    }
    var allowed = (ErasureAuthority.Decision.Allowed) decision;
    var body = new LinkedHashMap<String, Object>();
    body.put("segment", label);
    body.put("requestId", requestId);
    try {
      if (Boolean.TRUE.equals(command.get("dryRun"))) {
        var selection =
            memory.previewRecordErasure(allowed.principalFor(scope), scope, author, type);
        body.put("wouldEraseRecords", selection.recordIds().size());
        body.put("wouldEraseDerivedCopies", selection.copyIds().size());
        body.put("wouldEraseSourceTurns", selection.sourceTurns().size());
        body.put("erased", false);
        return ResponseEntity.ok(ApiResponse.success(body, "Dry run — nothing was erased"));
      }
      var certificate =
          memory.eraseRecords(allowed.principalFor(scope), scope, author, type, requestId);
      body.put("erasedAt", certificate.erasedAt().toString());
      body.put("recordsErased", certificate.recordsErased());
      body.put("method", certificate.method().name());
      body.put("issuedBy", certificate.issuedBy());
      body.put("approvedBy", allowed.approvedBy());
      body.put("complete", certificate.complete());
      body.put("journal", journalState(certificate));
      putPurge(body, certificate);
      return ResponseEntity.ok(
          ApiResponse.success(
              body, "Selected records erased; purge status records physical removal"));
    } catch (IllegalArgumentException invalid) {
      return ResponseEntity.badRequest().body(ApiResponse.error(invalid.getMessage()));
    } catch (com.integrallis.memory.core.MemoryStore.DuplicateErasureRequestException
        | UnsupportedOperationException conflict) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(ApiResponse.error(conflict.getMessage()));
    }
  }

  private static String requiredText(Map<String, Object> command, String key) {
    if (!(command.get(key) instanceof String value) || value.isBlank()) {
      throw new org.springframework.web.server.ResponseStatusException(
          HttpStatus.BAD_REQUEST, key + " must be a nonblank string");
    }
    return value;
  }

  /**
   * Where an erasure stands (#317): {@code PENDING} until the background purge pass has removed its
   * bytes from every file-backed store, then {@code PURGED} with {@code purgedAt}.
   *
   * <p>The caller names the segment, and the erasure authority is asked about that segment before
   * anything is looked up; the lookup is scoped to the tenant and must match the segment. A refused
   * caller, an unknown request and a request of another segment all answer 404, so the route cannot
   * be used to learn which request ids exist.
   */
  @GetMapping("/{requestId}")
  public ResponseEntity<ApiResponse<Map<String, Object>>> status(
      @PathVariable String requestId,
      @org.springframework.web.bind.annotation.RequestParam String tenantId,
      @org.springframework.web.bind.annotation.RequestParam String subjectId,
      @RequestHeader(value = "X-Erasure-Credential", required = false) String credential) {
    if (!enabled) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }
    com.integrallis.memory.server.access.RequestIdentity.requireSegment(tenantId, subjectId);
    var scope = MemoryScope.of(tenantId, subjectId);
    var label = tenantId + "/" + subjectId;
    var decision =
        ErasureAuthority.decide(
            authority,
            new ErasureAuthority.Request(
                label,
                requestId,
                "erasure status",
                Optional.ofNullable(credential).filter(value -> !value.isBlank())));
    var found =
        decision instanceof ErasureAuthority.Decision.Allowed
            ? memory
                .erasureStatus(tenantId, requestId)
                .filter(certificate -> certificate.segment().equals(scope.segment()))
            : Optional.<com.integrallis.memory.api.erasure.ErasureCertificate>empty();
    if (found.isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("No erasure of " + label + " fulfilled request " + requestId));
    }
    var certificate = found.get();
    var body = new LinkedHashMap<String, Object>();
    body.put("segment", label);
    body.put("requestId", certificate.requestId());
    body.put("erasedAt", certificate.erasedAt().toString());
    body.put("recordsErased", certificate.recordsErased());
    body.put("method", certificate.method().name());
    body.put("issuedBy", certificate.issuedBy());
    body.put("complete", certificate.complete());
    putPurge(body, certificate);
    return ResponseEntity.ok(ApiResponse.success(body));
  }

  /**
   * The purge fields (#317): hidden at once, on disk until {@code purgeDeadline} at the latest.
   * {@code purgedAt} is null until purged. {@code overdue} is true when the deadline has passed and
   * the erasure is not purged yet, a {@code BEGUN} one whose immediate step threw included.
   */
  private void putPurge(
      Map<String, Object> body, com.integrallis.memory.api.erasure.ErasureCertificate certificate) {
    certificate
        .selection()
        .ifPresent(
            selection -> {
              var details = new LinkedHashMap<String, Object>();
              details.put("author", selection.author());
              details.put("type", selection.typeId().orElse(null));
              details.put("records", selection.recordIds().size());
              details.put("sourceTurns", selection.sourceTurns().size());
              body.put("selection", details);
            });
    body.put("purgeStatus", certificate.purgeStatus().name());
    body.put("purgeDeadline", certificate.purgeDeadline().toString());
    body.put("purgedAt", certificate.purgedAt().map(Object::toString).orElse(null));
    body.put(
        "overdue",
        certificate.purgeStatus() != com.integrallis.memory.api.erasure.PurgeStatus.PURGED
            && java.time.Instant.now().isAfter(certificate.purgeDeadline()));
    // Where the ledger entry stands on the object-store floor (#61): "committed" once the bucket
    // holds it, "pending" while it is recorded locally only (the bucket is down or an upload is
    // ahead of it; the floor ships it when it can), "none" without a floor.
    body.put(
        "durableFloor",
        memory
            .durableStorage()
            .map(storage -> storage.describe().getOrDefault("erasureLedger", "committed"))
            .orElse("none"));
  }
}
