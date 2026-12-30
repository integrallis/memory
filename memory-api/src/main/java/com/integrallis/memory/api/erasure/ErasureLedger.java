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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The durable record of every erasure (#317): which segment, when, on whose request, and whether
 * its bytes have left primary storage yet.
 *
 * <p>It serves three purposes. It is the <b>pending set</b> of the background purge: an erasure
 * hides the segment at once and records itself here as {@link PurgeStatus#PENDING}; the purge pass
 * reads the pending entries, rewrites the stores, and records each one {@link PurgeStatus#PURGED}.
 * Because it is durable, a pending purge survives a crash or restart and resumes on open. It is the
 * <b>status</b> an operator reads back by request id. And it is the <b>restore guard</b>: on open,
 * a segment it names that holds data written before its erasure (a restored backup) is erased
 * again. For that last purpose the ledger must not itself be restored from the same backup.
 *
 * <p>An entry is identified by its segment, request id and {@code erasedAt}; recording an entry
 * again replaces it. Every method that records must be durable before it returns: a pending purge
 * that a crash can lose is a certificate that lies.
 *
 * <p>It holds segment keys and request metadata, never memory content.
 */
public interface ErasureLedger extends AutoCloseable {

  /**
   * Records {@code certificate}, replacing any entry with the same identity. Durable on return.
   * Discovered copy identities and restoration revisions are monotonic: a stale writer must retain
   * them via {@link #retainingCopies}. A stale PURGED certificate missing either becomes PENDING.
   *
   * @throws java.io.UncheckedIOException if the entry could not be made durable
   */
  void record(ErasureCertificate certificate);

  /**
   * Merges durable copy obligations when replacing an entry, before the atomic store write.
   *
   * @param next the proposed replacement
   * @param previous the stored entry with the same identity, or null for a new entry
   * @return the replacement retaining every previously discovered copy obligation
   */
  static ErasureCertificate retainingCopies(ErasureCertificate next, ErasureCertificate previous) {
    if (previous == null || previous.selection().isEmpty()) return next;
    if (!identityOf(next).equals(identityOf(previous))
        || next.selection().isEmpty()
        || !next.selection()
            .orElseThrow()
            .recordIds()
            .equals(previous.selection().orElseThrow().recordIds())
        || !next.selection()
            .orElseThrow()
            .sourceTurns()
            .equals(previous.selection().orElseThrow().sourceTurns())
        || !next.selection()
            .orElseThrow()
            .author()
            .equals(previous.selection().orElseThrow().author())
        || !next.selection()
            .orElseThrow()
            .typeId()
            .equals(previous.selection().orElseThrow().typeId())) {
      throw new IllegalArgumentException("a frozen record-erasure selection cannot be replaced");
    }
    return next.withCopies(
        previous.selection().orElseThrow().copyIds(),
        previous.selection().orElseThrow().copyRevision());
  }

  /**
   * Records a newly observed restoration, even when every copy ID was already known. The revision
   * invalidates any in-flight purge snapshot that predates this observation.
   *
   * @param tenantId the erasure's tenant
   * @param requestId the existing erasure request
   * @param copyIds observed copy identities
   * @return the durable certificate after the observation
   */
  default ErasureCertificate observeCopies(
      String tenantId, String requestId, java.util.Set<String> copyIds) {
    synchronized (this) {
      var previous = find(tenantId, requestId).orElseThrow();
      var revision = Math.addExact(previous.selection().orElseThrow().copyRevision(), 1);
      record(previous.withCopies(copyIds, revision));
      return find(tenantId, requestId).orElseThrow();
    }
  }

  /** Every entry, in {@code erasedAt} order, each in its latest state. */
  List<ErasureCertificate> entries();

  /** The entries whose bytes are still on primary storage, oldest deadline first. */
  default List<ErasureCertificate> pending() {
    return entries().stream()
        .filter(entry -> entry.purgeStatus() == PurgeStatus.PENDING)
        .sorted(Comparator.comparing(ErasureCertificate::purgeDeadline))
        .toList();
  }

  /**
   * The most recent erasure tenant {@code tenantId} made under {@code requestId}, if any. Scoped by
   * tenant: request ids are unique within a tenant, not across tenants, so a lookup by request id
   * alone could answer with another tenant's erasure.
   */
  default Optional<ErasureCertificate> find(String tenantId, String requestId) {
    Objects.requireNonNull(tenantId, "tenantId");
    Objects.requireNonNull(requestId, "requestId");
    ErasureCertificate found = null;
    for (var entry : entries()) {
      if (entry.segment().tenantId().equals(tenantId) && entry.requestId().equals(requestId)) {
        found = entry;
      }
    }
    return Optional.ofNullable(found);
  }

  /** The earliest deadline among the pending entries, or empty when none is pending. */
  default Optional<Instant> oldestDeadline() {
    return pending().stream().map(ErasureCertificate::purgeDeadline).findFirst();
  }

  /** Releases the ledger's resources. */
  @Override
  void close();

  /**
   * The identity an entry is replaced by: segment, request id and {@code erasedAt}, joined with a
   * character no identifier contains.
   */
  static String identityOf(ErasureCertificate certificate) {
    return certificate.segment().segmentKey()
        + '\u001E'
        + certificate.requestId()
        + '\u001E'
        + certificate.erasedAt();
  }

  /**
   * A ledger in memory, for a store that persists nothing: it forgets everything on close, which is
   * exactly what the stores it describes do.
   */
  static ErasureLedger inMemory() {
    return new ErasureLedger() {
      private final LinkedHashMap<String, ErasureCertificate> entries = new LinkedHashMap<>();

      @Override
      public synchronized void record(ErasureCertificate certificate) {
        Objects.requireNonNull(certificate, "certificate");
        entries.put(
            identityOf(certificate),
            retainingCopies(certificate, entries.get(identityOf(certificate))));
      }

      @Override
      public synchronized List<ErasureCertificate> entries() {
        var out = new ArrayList<>(entries.values());
        out.sort(Comparator.comparing(ErasureCertificate::erasedAt));
        return List.copyOf(out);
      }

      @Override
      public void close() {
        // Nothing to release.
      }
    };
  }
}
