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
package com.integrallis.memory.security;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.Permission;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.core.MemoryStore;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The engine with a caller: every operation takes a {@link Principal} and passes the record-level
 * policy gate before anything is returned or written.
 *
 * <p>This is the single enforcement point in front of {@link MemoryStore}, and every serving
 * surface — plain Java, REST, MCP, the framework adapters — is expected to go through it. The
 * engine underneath stays principal-free, which keeps the unsecured embedded path honest and the
 * policy logic in exactly one place. Tenant isolation does not depend on this class: the segment
 * key space makes cross-tenant access structurally impossible, and the evaluator's tenant check is
 * belt-and-braces on top.
 *
 * <p>Reads <b>filter</b> rather than fail: a recall returns what the principal may see, because
 * "here is what you are allowed to know" is the correct answer to a search. Point reads and writes
 * <b>deny loudly</b>, because silently swallowing a targeted operation hides a policy problem.
 *
 * <p>Admission additionally runs PII protection: findings are annotated (raising sensitivity to
 * CONFIDENTIAL), redacted, or rejected per {@link PiiHandling}.
 */
public final class SecuredMemoryStore {

  /** Metadata key under which annotated PII findings travel with a record. */
  public static final String PII_METADATA_KEY = "pii";

  private final MemoryStore store;
  private final MemoryAccessEvaluator evaluator;
  private final PiiProtector pii;
  private final PiiHandling piiHandling;

  public SecuredMemoryStore(
      MemoryStore store,
      MemoryAccessEvaluator evaluator,
      PiiProtector pii,
      PiiHandling piiHandling) {
    this.store = Objects.requireNonNull(store, "store");
    this.evaluator = Objects.requireNonNull(evaluator, "evaluator");
    this.pii = Objects.requireNonNull(pii, "pii");
    this.piiHandling = Objects.requireNonNull(piiHandling, "piiHandling");
  }

  /** The default policy evaluator and pattern-based PII protection, annotating findings. */
  public static SecuredMemoryStore withDefaults(MemoryStore store) {
    return new SecuredMemoryStore(
        store, new PolicyAccessEvaluator(), new RegexPiiProtector(), PiiHandling.ANNOTATE);
  }

  /** Thrown when a principal is refused a targeted operation. */
  public static final class AccessDeniedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public AccessDeniedException(Principal principal, String what) {
      super("principal " + principal.id() + " may not " + what);
    }
  }

  /**
   * Thrown when a write reaches the secured surface without a write authority (#22).
   *
   * <p>A refusal, not a default: every surface stamps whose authority its writes carry (REST from
   * the request, MCP as the agent's tool, consolidation as itself), so a write arriving without one
   * came from a path nobody accounted for, and guessing an authority for it would make the policy
   * that reads it meaningless.
   */
  public static final class MissingWriteAuthorityException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    public MissingWriteAuthorityException(String recordId) {
      super(
          "memory "
              + recordId
              + " carries no write authority (metadata '"
              + com.integrallis.memory.api.provenance.WriteAuthority.KEY
              + "'); one of "
              + java.util.Arrays.toString(
                  com.integrallis.memory.api.provenance.WriteAuthority.values())
              + " is required");
    }
  }

  /** Thrown when a principal writes into a scope it is attached to read-only (#23). */
  public static final class ReadOnlyAttachmentException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ReadOnlyAttachmentException(Principal principal, MemoryScope scope) {
      super(
          "principal "
              + principal.id()
              + " is attached read-only to "
              + scope.segmentKey().replace((char) 0x1F, '/')
              + "; writes are refused");
    }
  }

  /** Thrown when a later call asks to widen a read-only attachment to read-write (#23). */
  public static final class AttachmentWideningException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public AttachmentWideningException(Principal principal, MemoryScope scope) {
      super(
          "principal "
              + principal.id()
              + " is attached read-only to "
              + scope.segmentKey().replace((char) 0x1F, '/')
              + "; an attachment can be narrowed, never widened");
    }
  }

  private final Attachments attachments = new Attachments();

  /** Attaches a principal to a scope in a mode (#23); a read-only attachment cannot be widened. */
  public void attach(
      Principal principal, MemoryScope scope, com.integrallis.memory.api.security.AccessMode mode) {
    requireTenant(principal, scope);
    attachments.attach(principal, scope, mode);
  }

  /** The attachments in force. */
  public Attachments attachments() {
    return attachments;
  }

  /** Refuses a write by a principal attached read-only to the scope (#23). */
  private void requireWritable(Principal principal, MemoryScope scope) {
    if (attachments.modeFor(principal, scope).orElse(null)
        == com.integrallis.memory.api.security.AccessMode.READ_ONLY) {
      throw new ReadOnlyAttachmentException(principal, scope);
    }
  }

  public Optional<MemoryRecord> get(Principal principal, MemoryScope scope, String id) {
    requireTenant(principal, scope);
    var record = store.get(scope, id);
    if (record.isPresent() && !evaluator.permits(principal, record.get(), Permission.READ)) {
      throw new AccessDeniedException(principal, "read memory " + id);
    }
    return record;
  }

  /** Semantic recall, filtered to what the principal may read. */
  public List<MemoryRecord> recall(
      Principal principal,
      MemoryScope scope,
      float[] query,
      int k,
      MemoryFilter filter,
      Instant now) {
    requireTenant(principal, scope);
    return store.recall(scope, query, k, filter, now).stream()
        .filter(record -> evaluator.permits(principal, record, Permission.READ))
        .collect(Collectors.toList());
  }

  /** Hybrid recall, filtered to what the principal may read. */
  public List<MemoryRecord> recall(
      Principal principal,
      MemoryScope scope,
      String queryText,
      float[] query,
      int k,
      MemoryFilter filter,
      Instant now) {
    requireTenant(principal, scope);
    return store.recall(scope, queryText, query, k, filter, now).stream()
        .filter(record -> evaluator.permits(principal, record, Permission.READ))
        .collect(Collectors.toList());
  }

  /**
   * Every version a claim ever had, filtered to what the principal may read.
   *
   * <p>The per-record read check is not a formality here. {@code history} deliberately returns
   * superseded and invalidated versions, so it is the one read path that can surface a memory whose
   * <em>current</em> version a caller is allowed to see while an earlier one carried a sensitivity
   * they are not cleared for. Filtering per version rather than per claim is what keeps history
   * from being the way around a clearance.
   */
  public List<MemoryRecord> history(
      Principal principal, MemoryScope scope, String subject, String predicate) {
    requireTenant(principal, scope);
    return store.history(scope, subject, predicate).stream()
        .filter(record -> evaluator.permits(principal, record, Permission.READ))
        .collect(Collectors.toList());
  }

  /** What changed at or after an instant, filtered to what the principal may read. */
  public List<MemoryRecord> since(Principal principal, MemoryScope scope, Instant transactionTime) {
    requireTenant(principal, scope);
    return store.since(scope, transactionTime).stream()
        .filter(record -> evaluator.permits(principal, record, Permission.READ))
        .collect(Collectors.toList());
  }

  /**
   * Records that someone checked a memory.
   *
   * <p>Guarded as a WRITE, not a READ. A verification changes a record's trust, and trust decides
   * which claims may supersede which — so a principal who could verify anything they can read could
   * raise the standing of a memory they may not modify, and then let admission act on it.
   */
  public Optional<MemoryRecord> verify(
      Principal principal, MemoryScope scope, String id, Verification verification) {
    requireTenant(principal, scope);
    var existing = store.get(scope, id);
    if (existing.isEmpty()) {
      return Optional.empty();
    }
    if (!evaluator.permits(principal, existing.get(), Permission.WRITE)) {
      throw new AccessDeniedException(principal, "verify memory " + id);
    }
    return store.verify(scope, id, verification);
  }

  /**
   * Admission with the caller checked and PII handled.
   *
   * <p>The candidate is inspected before it is embedded or compared: a rejected memory never
   * touches the store, and a redacted one is embedded in its redacted form so the vector cannot
   * leak what the text no longer says.
   */
  public AdmissionDecision admit(
      Principal principal,
      MemoryRecord candidate,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now) {
    requireTenant(principal, candidate.scope());
    requireWritable(principal, candidate.scope());
    // Read strictly: a misspelled authority is refused with the parser's message, an absent one
    // here.
    if (com.integrallis.memory.api.provenance.WriteAuthority.of(candidate.metadata()).isEmpty()) {
      throw new MissingWriteAuthorityException(candidate.id());
    }
    if (!evaluator.permits(principal, candidate, Permission.WRITE)) {
      throw new AccessDeniedException(principal, "write into " + candidate.scope().segmentKey());
    }

    var prepared = applyPiiPolicy(principal, candidate);
    return store.admit(prepared, embed.apply(prepared.content()), settings, governor, now);
  }

  /**
   * Closes a memory's real-world validity with the caller checked: the record must exist and the
   * principal must hold {@link Permission#WRITE} on it. History is never deleted — the memory stops
   * surfacing at recall time but remains answerable as of earlier instants, which is what makes
   * this the secured face of retirement rather than of deletion.
   *
   * @return {@code true} if a memory was found and invalidated
   */
  public boolean invalidate(
      Principal principal,
      MemoryScope scope,
      String id,
      com.integrallis.memory.api.temporal.InvalidationClaim claim) {
    requireTenant(principal, scope);
    requireWritable(principal, scope);
    var record = store.get(scope, id);
    if (record.isEmpty()) {
      return false;
    }
    if (!evaluator.permits(principal, record.get(), Permission.WRITE)) {
      throw new AccessDeniedException(principal, "invalidate memory " + id);
    }
    return store.invalidate(scope, id, claim);
  }

  /**
   * Replaces a memory with a new version, conditionally on the content hash the caller expects to
   * replace (#24), with the caller checked: write permission on the memory being replaced, a write
   * authority on the replacement (#22), and the PII policy applied to the replacement exactly as to
   * any admission.
   *
   * @throws com.integrallis.memory.api.admission.StaleWriteException when the hash is stale
   */
  public com.integrallis.memory.api.admission.AdmissionDecision supersede(
      Principal principal,
      MemoryScope scope,
      String id,
      String expectedHash,
      MemoryRecord replacement,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now) {
    requireTenant(principal, scope);
    requireTenant(principal, replacement.scope());
    requireWritable(principal, scope);
    requireWritable(principal, replacement.scope());
    var existing =
        store
            .get(scope, id)
            .orElseThrow(() -> new java.util.NoSuchElementException("no memory " + id));
    if (!evaluator.permits(principal, existing, Permission.WRITE)) {
      throw new AccessDeniedException(principal, "replace memory " + id);
    }
    if (com.integrallis.memory.api.provenance.WriteAuthority.of(replacement.metadata()).isEmpty()) {
      throw new MissingWriteAuthorityException(replacement.id());
    }
    if (!evaluator.permits(principal, replacement, Permission.WRITE)) {
      throw new AccessDeniedException(principal, "write into " + replacement.scope().segmentKey());
    }
    var prepared = applyPiiPolicy(principal, replacement);
    return store.supersede(
        scope,
        id,
        expectedHash,
        prepared,
        embed.apply(prepared.content()),
        settings,
        governor,
        now,
        principal.id());
  }

  /**
   * Retires a memory conditionally on its current content hash (#24), with the caller checked.
   *
   * @throws com.integrallis.memory.api.admission.StaleWriteException when the hash is stale
   */
  public boolean invalidate(
      Principal principal,
      MemoryScope scope,
      String id,
      String expectedHash,
      com.integrallis.memory.api.temporal.InvalidationReason reason,
      Instant now) {
    requireTenant(principal, scope);
    requireWritable(principal, scope);
    var record = store.get(scope, id);
    if (record.isEmpty()) {
      return false;
    }
    if (!evaluator.permits(principal, record.get(), Permission.WRITE)) {
      throw new AccessDeniedException(principal, "invalidate memory " + id);
    }
    return store.invalidate(scope, id, expectedHash, reason, principal.id(), now);
  }

  /**
   * Segment erasure with the caller checked: only a principal acting for the segment's subject (or
   * the subject themselves) may demand it. Erasure is the one operation that removes bytes, and it
   * answers with a certificate.
   */
  public com.integrallis.memory.api.erasure.ErasureCertificate erase(
      Principal principal, MemoryScope scope, String requestId, Instant at) {
    requireTenant(principal, scope);
    if (!principal.canActFor(scope.scopeId())) {
      throw new AccessDeniedException(principal, "erase segment " + scope.segmentKey());
    }
    return store.erase(scope, requestId, at, principal.id());
  }

  private MemoryRecord applyPiiPolicy(Principal principal, MemoryRecord candidate) {
    var findings = pii.inspect(candidate.content());
    if (findings.isEmpty()) {
      return candidate;
    }
    return switch (piiHandling) {
      case REJECT ->
          throw new AccessDeniedException(
              principal, "store personally identifying information (" + kinds(findings) + ")");
      case REDACT -> {
        var redacted = candidate.withContent(pii.redact(candidate.content()));
        yield redacted.withAccess(redacted.access().withSensitivity(Sensitivity.CONFIDENTIAL));
      }
      case ANNOTATE -> {
        var annotated = candidate.withMetadata(PII_METADATA_KEY, kinds(findings));
        yield annotated.withAccess(annotated.access().withSensitivity(Sensitivity.CONFIDENTIAL));
      }
    };
  }

  private static String kinds(List<PiiProtector.Finding> findings) {
    return findings.stream()
        .map(finding -> finding.type().name())
        .distinct()
        .sorted()
        .collect(Collectors.joining(","));
  }

  /** The structural wall, restated: a principal never operates outside its tenant. */
  private static void requireTenant(Principal principal, MemoryScope scope) {
    if (!principal.tenantId().equals(scope.tenantId())) {
      throw new AccessDeniedException(principal, "operate on tenant " + scope.tenantId());
    }
  }
}
