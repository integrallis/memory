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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.api.dto.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The three questions asked <em>about</em> a memory rather than of it.
 *
 * <p>{@code /memories} answers "what do you know". These answer "what have you ever believed about
 * this", "what changed after the migration", and "who checked this and when" — the questions an
 * auditor, an incident review and a compliance officer ask, and the ones a memory that forgets has
 * to be able to answer or it cannot be trusted with anything that matters.
 *
 * <p>All three existed in the engine and nowhere else: {@code MemoryStore.history}, {@code since}
 * and {@code verify} were reachable only by writing Java. Three engine capabilities with no product
 * surface is the shape of debt that quietly accumulates — each one looked like a small follow-up on
 * its own, and together they were most of the audit story being unreachable.
 *
 * <p>Read paths filter per record, not per request: {@code history} deliberately returns superseded
 * and invalidated versions, so it is the one place a caller cleared for a memory's current version
 * could otherwise see an earlier one they are not cleared for.
 */
@RestController
@RequestMapping("/api/v1/audit")
public class AuditController {

  private final Memory memory;
  private final com.integrallis.memory.api.provenance.TrustPolicy trustPolicy;
  private final com.integrallis.memory.server.access.TrustCredentials trustCredentials;

  public AuditController(
      Memory memory,
      com.integrallis.memory.api.provenance.TrustPolicy trustPolicy,
      com.integrallis.memory.server.access.TrustCredentials trustCredentials) {
    this.memory = memory;
    this.trustPolicy = trustPolicy;
    this.trustCredentials = trustCredentials;
  }

  /**
   * Every version of one claim, oldest first.
   *
   * <p>Ordered by transaction time — the order the system learned things, which is what an incident
   * review reconstructs. A fact recorded late about an early event belongs where it was recorded.
   */
  /**
   * Who an audit read acts as: the subject, under asserted identity; under a credential, the
   * credential's principal, with {@code tenantId} read as the namespace and {@code subjectId} as
   * the partition (#458 S1, proposal section 4.3).
   */
  private static Principal subject(String tenantId, String subjectId) {
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    return identity.principal(identity.tenant(tenantId), subjectId, null);
  }

  @GetMapping("/history")
  public ResponseEntity<ApiResponse<List<Map<String, Object>>>> history(
      @RequestParam String tenantId,
      @RequestParam String subjectId,
      @RequestParam String subject,
      @RequestParam String predicate) {
    var scope = MemoryScope.of(tenantId, subjectId);
    var who = subject(tenantId, subjectId);
    var versions = memory.history(who, scope, subject, predicate).stream().map(this::describe);
    return ResponseEntity.ok(ApiResponse.success(versions.toList()));
  }

  /**
   * A record's decision history from the journal (#50): one v1 line per decision, in sequence
   * order, following supersession forward — diffable, and enough to rebuild the record's validity
   * timeline without the store. 409 when this server has no readable journal.
   */
  @GetMapping("/journal")
  public ResponseEntity<ApiResponse<List<String>>> journal(
      @RequestParam String tenantId, @RequestParam String subjectId, @RequestParam String id) {
    var history =
        memory.journalHistory(
            subject(tenantId, subjectId), MemoryScope.of(tenantId, subjectId), id);
    if (history.isEmpty()) {
      return ResponseEntity.status(org.springframework.http.HttpStatus.CONFLICT)
          .body(
              ApiResponse.error(
                  "no readable journal on this server (memory.server.audit.journal)"));
    }
    return ResponseEntity.ok(
        ApiResponse.success(
            history.get().stream()
                .map(com.integrallis.memory.api.admission.AdmissionJournal.Entry::toJsonLine)
                .toList()));
  }

  /** A record's verification events, oldest first (#51): who, when, what it earned, the note. */
  @GetMapping("/verifications")
  public ResponseEntity<ApiResponse<List<Map<String, Object>>>> verifications(
      @RequestParam String tenantId, @RequestParam String subjectId, @RequestParam String id) {
    var events =
        memory
            .verifications(subject(tenantId, subjectId), MemoryScope.of(tenantId, subjectId), id)
            .stream()
            .map(
                v -> {
                  var row = new java.util.LinkedHashMap<String, Object>();
                  row.put("by", v.by());
                  row.put("at", v.at().toString());
                  row.put("conferred", v.conferred().name());
                  row.put("note", v.note().orElse(""));
                  return (Map<String, Object>) row;
                })
            .toList();
    return ResponseEntity.ok(ApiResponse.success(events));
  }

  /**
   * Everything whose transaction time moved at or after {@code at}.
   *
   * <p>Three things count and a record qualifies on any: it was recorded then, it stopped being
   * current then, or it was invalidated then. Counting only the first would report an ingest as the
   * only kind of event and make a mass retraction invisible — which is the query someone runs
   * precisely when a mass retraction is what they suspect.
   */
  @GetMapping("/since")
  public ResponseEntity<ApiResponse<List<Map<String, Object>>>> since(
      @RequestParam String tenantId, @RequestParam String subjectId, @RequestParam String at) {
    Instant transactionTime;
    try {
      transactionTime = Instant.parse(at);
    } catch (RuntimeException e) {
      return ResponseEntity.status(HttpStatus.BAD_REQUEST)
          .body(ApiResponse.error("'at' must be an ISO-8601 instant, e.g. 2026-09-07T00:00:00Z"));
    }
    var scope = MemoryScope.of(tenantId, subjectId);
    var who = subject(tenantId, subjectId);
    var changed = memory.since(who, scope, transactionTime).stream().map(this::describe);
    return ResponseEntity.ok(ApiResponse.success(changed.toList()));
  }

  /**
   * @param by optional and ignored: the verification is recorded as the verifier whose {@code
   *     X-Trust-Credential} the request presented, never a name the body supplies (#474's class,
   *     #504 review). Accepted so existing clients keep working
   * @param at when the check happened; may be earlier than now, never earlier than the memory
   * @param conferred the trust level the check earns, if higher than the memory already holds
   * @param note optional free text
   */
  public record VerifyCommand(
      @NotBlank String tenantId,
      @NotBlank String subjectId,
      @NotBlank String memoryId,
      String by,
      @NotBlank String at,
      @NotBlank String conferred,
      String note) {}

  /** Records a verification against a memory, lifting its trust if the check earned it. */
  @PostMapping("/verify")
  public ResponseEntity<ApiResponse<Map<String, Object>>> verify(
      @org.springframework.web.bind.annotation.RequestHeader(
              value = com.integrallis.memory.server.access.TrustCredentials.HEADER,
              required = false)
          String trustCredential,
      @Valid @RequestBody VerifyCommand command) {
    Instant at;
    Trust conferred;
    try {
      at = Instant.parse(command.at());
      conferred = Trust.valueOf(command.conferred().toUpperCase(java.util.Locale.ROOT));
    } catch (RuntimeException e) {
      return ResponseEntity.status(HttpStatus.BAD_REQUEST)
          .body(
              ApiResponse.error(
                  "'at' must be an ISO-8601 instant and 'conferred' one of "
                      + java.util.Arrays.toString(Trust.values())));
    }

    var scope = MemoryScope.of(command.tenantId(), command.subjectId());
    // The bearer credential must reach the segment (#458 S1) before the verifier's is consulted.
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    identity.tenant(command.tenantId());
    identity.requirePartition(command.subjectId());
    // Only a verifier the deployment credentialed may record a verification, and it confers no
    // more trust than the deployment gives its own id (#504 review, owner decision "restrict
    // first"). The server token proves only API access, which every writer has, so without the
    // credential a writer could make its own memory authoritative. The verification runs as the
    // verifier, a service acting for the subject, and SecuredMemoryStore.verify stamps its id.
    var verifier =
        trustCredentials.verifier(trustPolicy, command.tenantId(), conferred, trustCredential);
    var who = Principal.service(verifier.id(), command.tenantId(), command.subjectId());
    var verification =
        new Verification(
            // Replaced by the principal's id in SecuredMemoryStore.verify; never the body's "by".
            who.id(), at, conferred, Optional.ofNullable(command.note()).filter(n -> !n.isBlank()));

    Optional<MemoryRecord> updated;
    try {
      updated = memory.verify(who, scope, command.memoryId(), verification);
    } catch (IllegalArgumentException tooEarly) {
      // A verification that predates the memory it describes. Returned as a client error rather
      // than a server one: the request is wrong, and it is the ordinary clock-and-backfill mistake
      // that turns an audit trail into a confidently wrong one.
      return ResponseEntity.status(HttpStatus.BAD_REQUEST)
          .body(ApiResponse.error(tooEarly.getMessage()));
    }
    return updated
        .map(
            record ->
                ResponseEntity.ok(ApiResponse.success(describe(record), "Verification recorded")))
        .orElseGet(
            () ->
                ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiResponse.error("Memory not found")));
  }

  /**
   * A memory as an auditor reads it: what it says, when it was true, when it was known, and who has
   * checked it.
   *
   * <p>Deliberately not {@code MemoryResponse}. That shape serves agents deciding what to say next
   * and omits the validity window entirely, which is the only part of a record these three
   * endpoints exist to expose.
   */
  private Map<String, Object> describe(MemoryRecord record) {
    var validity = record.validity();
    var out = new LinkedHashMap<String, Object>();
    out.put("id", record.id());
    out.put("content", record.content());
    out.put("typeId", record.typeId());
    out.put("trust", Trust.of(record.metadata()).declared());
    out.put("validFrom", validity.validFrom().toString());
    out.put("validTo", validity.isOpenValidity() ? null : validity.validTo().toString());
    out.put("recordedAt", validity.recordedAt().toString());
    out.put("current", validity.isCurrentRecord());
    out.put(
        "invalidations",
        validity.invalidations().stream()
            .map(
                claim ->
                    Map.of(
                        "at", claim.at().toString(),
                        "reason", claim.reason().name(),
                        "writerId", claim.writerId()))
            .toList());
    out.put(
        "verifications",
        Verification.allOf(record.metadata()).stream()
            .map(
                v ->
                    Map.of(
                        "by", v.by(),
                        "at", v.at().toString(),
                        "conferred", v.conferred().declared()))
            .toList());
    return out;
  }

  /** A refused caller (a read-only attachment, a record outside its reach) is a 403. */
  @org.springframework.web.bind.annotation.ExceptionHandler({
    com.integrallis.memory.security.SecuredMemoryStore.AccessDeniedException.class,
    com.integrallis.memory.security.SecuredMemoryStore.ReadOnlyAttachmentException.class
  })
  public ResponseEntity<ApiResponse<Void>> denied(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }
}
