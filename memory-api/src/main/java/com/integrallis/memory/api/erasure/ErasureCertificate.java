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
package com.integrallis.memory.api.erasure;

import com.integrallis.memory.api.model.MemoryScope;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Evidence that a subject's memories were erased: what was covered, when, how, and on whose
 * request.
 *
 * <p>Erasure is the one operation whose <em>completion</em> has to be demonstrable to someone other
 * than the system that performed it, so it returns a record rather than nothing. The certificate is
 * the stable contract across storage tiers: an embedded store deletes records and an encrypted
 * store destroys a key, but both answer the same question in the same shape.
 *
 * @param segment the segment erased
 * @param requestId the erasure request this fulfils, for correlation with the original demand
 * @param erasedAt when erasure completed
 * @param recordsErased how many memories were covered
 * @param method how the data was rendered unrecoverable
 * @param issuedBy who performed the erasure
 * @param journalEntriesRedacted how many admission-journal entries naming the segment were removed,
 *     or empty if the journal could not be redacted and may still name the subject. See {@link
 *     #complete()} — this is the field that distinguishes a finished erasure from one with a manual
 *     step outstanding, and it is reported rather than thrown because the records are already gone
 *     by the time it is known.
 * @param purgeStatus whether the segment's bytes are still on primary storage ({@link
 *     PurgeStatus#PENDING}) or have been physically removed from it ({@link PurgeStatus#PURGED})
 *     (#317). An erasure hides the segment at once; the bytes leave every file-backed store in one
 *     background pass by {@code purgeDeadline}
 * @param purgeDeadline the instant by which the bytes leave primary storage: {@code erasedAt} plus
 *     the configured purge window. Backups and copies outside the data directory are not covered
 * @param purgedAt when the purge pass that removed them completed; present exactly when {@code
 *     purgeStatus} is {@link PurgeStatus#PURGED}
 * @param journalRedactable whether the journal can remove entries at all ({@code
 *     AdmissionJournal.canRedact}); false makes the erasure incomplete, truthfully, at every stage
 * @param segmentEpoch the segment's erasure epoch this erasure opened (#317): everything the store
 *     wrote to the segment before it is stamped with a lower epoch, which is how the restore guard
 *     recognises data a restored backup brought back without trusting any clock
 * @param selection the exact selected records for a record erasure; empty for whole-segment erasure
 */
public record ErasureCertificate(
    MemoryScope segment,
    String requestId,
    Instant erasedAt,
    long recordsErased,
    ErasureMethod method,
    String issuedBy,
    OptionalInt journalEntriesRedacted,
    PurgeStatus purgeStatus,
    Instant purgeDeadline,
    Optional<Instant> purgedAt,
    long segmentEpoch,
    boolean journalRedactable,
    Optional<Selection> selection) {

  /**
   * One source turn within the certificate's segment, including the session incarnation.
   *
   * @param sessionId the session identity
   * @param incarnation the engine-owned session incarnation
   * @param turnId the turn identity within that incarnation
   */
  public record SourceTurn(String sessionId, String incarnation, String turnId) {
    public SourceTurn {
      sessionId = requireNonBlank(sessionId, "sessionId");
      incarnation = requireNonBlank(incarnation, "incarnation");
      turnId = requireNonBlank(turnId, "turnId");
    }
  }

  /**
   * Durable record identities, never record content. New writes by the author are not selected.
   *
   * @param author the requested author
   * @param typeId the optional requested type
   * @param recordIds the original, frozen selection
   * @param copyIds derived copies present at selection or restored later; monotonic across ledger
   *     writes
   * @param copyRevision monotonic revision of observed restorations, including already known IDs
   * @param sourceTurns the original, frozen source turns
   */
  public record Selection(
      String author,
      Optional<String> typeId,
      Set<String> recordIds,
      Set<String> copyIds,
      long copyRevision,
      Set<SourceTurn> sourceTurns) {
    /**
     * A frozen selection before any restored copies have been discovered.
     *
     * @param author the requested author
     * @param typeId the optional requested type
     * @param recordIds the original record identities
     */
    public Selection(String author, Optional<String> typeId, Set<String> recordIds) {
      this(author, typeId, recordIds, Set.of(), 0, Set.of());
    }

    /**
     * Frozen requested IDs plus derived copies discovered before their bytes are removed.
     *
     * @return every record identity covered by this obligation
     */
    public Set<String> allRecordIds() {
      var ids = new java.util.HashSet<>(recordIds);
      ids.addAll(copyIds);
      return Set.copyOf(ids);
    }

    public Selection {
      author = requireNonBlank(author, "author");
      typeId = Objects.requireNonNull(typeId, "typeId");
      typeId.ifPresent(value -> requireNonBlank(value, "typeId"));
      recordIds = Set.copyOf(Objects.requireNonNull(recordIds, "recordIds"));
      recordIds.forEach(value -> requireNonBlank(value, "recordId"));
      sourceTurns = Set.copyOf(Objects.requireNonNull(sourceTurns, "sourceTurns"));
      copyIds = Set.copyOf(Objects.requireNonNull(copyIds, "copyIds"));
      copyIds.forEach(value -> requireNonBlank(value, "copyId"));
      if (copyRevision < 0) throw new IllegalArgumentException("copyRevision must not be negative");
      if (!java.util.Collections.disjoint(recordIds, copyIds)) {
        throw new IllegalArgumentException("copyIds must not repeat frozen recordIds");
      }
    }
  }

  /**
   * Retains copy identities and at least the supplied restoration revision.
   *
   * @param copies copy identities to retain
   * @param minimumRevision the minimum revision to retain
   * @return a certificate invalidating PURGED if its copy obligation changes
   */
  public ErasureCertificate withCopies(Set<String> copies, long minimumRevision) {
    if (minimumRevision < 0)
      throw new IllegalArgumentException("copyRevision must not be negative");
    var selected = selection.orElseThrow();
    var ids = new java.util.HashSet<>(selected.copyIds());
    ids.addAll(copies);
    ids.removeAll(selected.recordIds());
    var revision = Math.max(selected.copyRevision(), minimumRevision);
    if (!ids.equals(selected.copyIds())) {
      revision = Math.max(revision, Math.addExact(selected.copyRevision(), 1));
    }
    if (ids.equals(selected.copyIds()) && revision == selected.copyRevision()) return this;
    var status = purgeStatus == PurgeStatus.PURGED ? PurgeStatus.PENDING : purgeStatus;
    return new ErasureCertificate(
        segment,
        requestId,
        erasedAt,
        recordsErased,
        method,
        issuedBy,
        journalEntriesRedacted,
        status,
        purgeDeadline,
        Optional.empty(),
        segmentEpoch,
        journalRedactable,
        Optional.of(
            new Selection(
                selected.author(),
                selected.typeId(),
                selected.recordIds(),
                ids,
                revision,
                selected.sourceTurns())));
  }

  /** The original whole-segment certificate constructor. */
  public ErasureCertificate(
      MemoryScope segment,
      String requestId,
      Instant erasedAt,
      long recordsErased,
      ErasureMethod method,
      String issuedBy,
      OptionalInt journalEntriesRedacted,
      PurgeStatus purgeStatus,
      Instant purgeDeadline,
      Optional<Instant> purgedAt,
      long segmentEpoch,
      boolean journalRedactable) {
    this(
        segment,
        requestId,
        erasedAt,
        recordsErased,
        method,
        issuedBy,
        journalEntriesRedacted,
        purgeStatus,
        purgeDeadline,
        purgedAt,
        segmentEpoch,
        journalRedactable,
        Optional.empty());
  }

  /**
   * A certificate whose bytes are still on primary storage, due to leave it by {@code deadline}.
   */
  public static ErasureCertificate pending(
      MemoryScope segment,
      String requestId,
      Instant erasedAt,
      long recordsErased,
      ErasureMethod method,
      String issuedBy,
      OptionalInt journalEntriesRedacted,
      Instant deadline,
      long segmentEpoch,
      boolean journalRedactable) {
    return new ErasureCertificate(
        segment,
        requestId,
        erasedAt,
        recordsErased,
        method,
        issuedBy,
        journalEntriesRedacted,
        PurgeStatus.PENDING,
        deadline,
        Optional.empty(),
        segmentEpoch,
        journalRedactable);
  }

  /** This certificate after the purge pass that completed at {@code at}. */
  public ErasureCertificate purged(Instant at) {
    Objects.requireNonNull(at, "at");
    return new ErasureCertificate(
        segment,
        requestId,
        erasedAt,
        recordsErased,
        method,
        issuedBy,
        journalEntriesRedacted,
        PurgeStatus.PURGED,
        purgeDeadline,
        Optional.of(at),
        segmentEpoch,
        journalRedactable,
        selection);
  }

  /** Whether the purge completed after its deadline, as after a restart past it. */
  public boolean purgedLate() {
    return purgedAt.map(at -> at.isAfter(purgeDeadline)).orElse(false);
  }

  public ErasureCertificate {
    Objects.requireNonNull(segment, "segment");
    requestId = requireNonBlank(requestId, "requestId");
    Objects.requireNonNull(erasedAt, "erasedAt");
    if (recordsErased < 0L) {
      throw new IllegalArgumentException("recordsErased must be non-negative: " + recordsErased);
    }
    Objects.requireNonNull(method, "method");
    issuedBy = requireNonBlank(issuedBy, "issuedBy");
    Objects.requireNonNull(journalEntriesRedacted, "journalEntriesRedacted");
    Objects.requireNonNull(purgeStatus, "purgeStatus");
    Objects.requireNonNull(purgeDeadline, "purgeDeadline");
    Objects.requireNonNull(purgedAt, "purgedAt");
    Objects.requireNonNull(selection, "selection");
    if (selection.isPresent() ? segmentEpoch != 0 : segmentEpoch < 1L) {
      throw new IllegalArgumentException(
          "segmentEpoch must be zero for selected records and positive for a segment: "
              + segmentEpoch);
    }
    if (purgeDeadline.isBefore(erasedAt)) {
      throw new IllegalArgumentException(
          "purgeDeadline " + purgeDeadline + " is before erasedAt " + erasedAt);
    }
    if ((purgeStatus == PurgeStatus.PURGED) != purgedAt.isPresent()) {
      throw new IllegalArgumentException(
          "purgedAt must be present exactly when purgeStatus is PURGED: "
              + purgeStatus
              + " "
              + purgedAt);
    }
  }

  /**
   * Whether every place the subject was written down was actually reached.
   *
   * <p>An erasure can destroy every record and still be incomplete, because the admission journal
   * records {@code subject} and {@code predicate} for the decisions it describes. When this is
   * false the records are gone and the trail is not, and the difference is exactly what an operator
   * has to act on. It exists so that "we erased them" cannot be said without checking.
   */
  public boolean complete() {
    // Until the purge pass, the journal's erased lines are hidden from every read and nothing is
    // counted yet; the erasure is complete if the journal can remove them. Once purged, it is
    // complete if the pass did remove (and counted) them.
    return journalRedactable
        && (purgeStatus != PurgeStatus.PURGED || journalEntriesRedacted.isPresent());
  }

  private static String requireNonBlank(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }
}
