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
package com.integrallis.memory.store.embedded;

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.erasure.ErasureLedger;
import com.integrallis.memory.api.erasure.ErasureMethod;
import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.model.MemoryScope;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * An {@link ErasureLedger} in an append-only log beside the stores it describes (#317).
 *
 * <p>Backed by a {@link FileDocumentStore} that forces every write to the device, so an erasure
 * recorded here survives a power loss as well as a restart: a pending purge that a crash could lose
 * would be a certificate that lies. Entries are small (segment key, request metadata, instants),
 * are never deleted, and are never compacted away, because the ledger is also the restore guard: it
 * has to remember an erasure after its purge, for as long as a backup taken before it could be
 * restored.
 *
 * <p>Holds no memory content. It does hold the segment key, as the journal's {@code EXCISED} line
 * does.
 */
public final class FileErasureLedger implements ErasureLedger {

  private final FileDocumentStore store;

  /** Opens (creating if absent) the ledger at {@code log}. */
  public FileErasureLedger(Path log) {
    this.store = FileDocumentStore.strict(Objects.requireNonNull(log, "log"));
    store.syncEveryWrite(true);
  }

  @Override
  public synchronized void record(ErasureCertificate certificate) {
    Objects.requireNonNull(certificate, "certificate");
    var key = keyOf(certificate);
    var previous = store.get(key).map(FileErasureLedger::decode).orElse(null);
    store.put(key, encode(ErasureLedger.retainingCopies(certificate, previous)));
  }

  @Override
  public List<ErasureCertificate> entries() {
    var out = new ArrayList<ErasureCertificate>();
    for (var key : store.keysWithPrefix("")) {
      store.get(key).ifPresent(value -> out.add(decode(value)));
    }
    out.sort(Comparator.comparing(ErasureCertificate::erasedAt));
    return List.copyOf(out);
  }

  /**
   * A consistent read of the ledger's log, for a caller that ships it elsewhere (#61); see {@link
   * FileDocumentStore#readCommitted}.
   */
  public FileDocumentStore.LogRead readCommitted(long from, long compactionsSeen, int maxBytes) {
    return store.readCommitted(from, compactionsSeen, maxBytes);
  }

  /**
   * Runs {@code listener} after every entry this ledger appends; see {@link
   * FileDocumentStore#onAppend}.
   */
  public void onAppend(Runnable listener) {
    store.onAppend(listener);
  }

  @Override
  public void close() {
    store.close();
  }

  /** Time-ordered, then unique by identity, so the log's key order is the erasure order. */
  private static String keyOf(ErasureCertificate certificate) {
    var at = certificate.erasedAt();
    return String.format("%020d%09d", at.getEpochSecond(), at.getNano())
        + '\u001E'
        + ErasureLedger.identityOf(certificate);
  }

  // Length-prefixed fields, each "<length>:<value>", so no value can forge a boundary.

  private static String encode(ErasureCertificate c) {
    var out = new StringBuilder();
    field(out, c.segment().tenantId());
    field(out, c.segment().scopeId());
    field(out, c.requestId());
    field(out, c.erasedAt().toString());
    field(out, Long.toString(c.recordsErased()));
    field(out, c.method().name());
    field(out, c.issuedBy());
    field(
        out,
        c.journalEntriesRedacted().isPresent()
            ? Integer.toString(c.journalEntriesRedacted().getAsInt())
            : "");
    field(out, c.purgeStatus().name());
    field(out, c.purgeDeadline().toString());
    field(out, c.purgedAt().map(Instant::toString).orElse(""));
    field(out, Long.toString(c.segmentEpoch()));
    field(out, Boolean.toString(c.journalRedactable()));
    c.selection()
        .ifPresent(
            selection -> {
              field(out, "records-v4");
              field(out, selection.author());
              field(out, selection.typeId().orElse(""));
              field(out, Integer.toString(selection.recordIds().size()));
              new java.util.TreeSet<>(selection.recordIds()).forEach(id -> field(out, id));
              field(out, Integer.toString(selection.copyIds().size()));
              new java.util.TreeSet<>(selection.copyIds()).forEach(id -> field(out, id));
              field(out, Long.toString(selection.copyRevision()));
              field(out, Integer.toString(selection.sourceTurns().size()));
              selection.sourceTurns().stream()
                  .sorted(
                      java.util.Comparator.comparing(ErasureCertificate.SourceTurn::sessionId)
                          .thenComparing(ErasureCertificate.SourceTurn::incarnation)
                          .thenComparing(ErasureCertificate.SourceTurn::turnId))
                  .forEach(
                      turn -> {
                        field(out, turn.sessionId());
                        field(out, turn.incarnation());
                        field(out, turn.turnId());
                      });
            });
    return out.toString();
  }

  private static void field(StringBuilder out, String value) {
    out.append(value.length()).append(':').append(value);
  }

  private static ErasureCertificate decode(String value) {
    var fields = new ArrayList<String>(13);
    var at = 0;
    while (at < value.length()) {
      var colon = value.indexOf(':', at);
      if (colon < 0) {
        throw new IllegalStateException("erasure ledger entry is malformed at " + at);
      }
      var length = Integer.parseInt(value, at, colon, 10);
      fields.add(value.substring(colon + 1, colon + 1 + length));
      at = colon + 1 + length;
    }
    Optional<ErasureCertificate.Selection> selection = Optional.empty();
    if (fields.size() > 13) {
      if (fields.size() < 17
          || !java.util.Set.of("records-v1", "records-v2", "records-v3", "records-v4")
              .contains(fields.get(13))) {
        throw new IllegalStateException("unsupported record-erasure ledger format");
      }
      boolean copiesPresent = !fields.get(13).equals("records-v1");
      boolean turnsPresent = fields.get(13).equals("records-v4");
      boolean revisionPresent = turnsPresent || fields.get(13).equals("records-v3");
      int count = Integer.parseInt(fields.get(16));
      if (count < 0
          || count > fields.size() - 17
          || (!copiesPresent && count != fields.size() - 17)) {
        throw new IllegalStateException(
            "record-erasure selection count does not match ledger entry");
      }
      var ids = new java.util.HashSet<>(fields.subList(17, 17 + count));
      if (ids.size() != count) {
        throw new IllegalStateException("duplicate record-erasure selection identity");
      }
      var copies = new java.util.HashSet<String>();
      long revision = 0;
      var turns = new java.util.HashSet<ErasureCertificate.SourceTurn>();
      if (copiesPresent) {
        int offset = 17 + count;
        if (offset >= fields.size())
          throw new IllegalStateException("missing record-erasure copy count");
        int copyCount = Integer.parseInt(fields.get(offset));
        if (copyCount < 0 || copyCount > fields.size() - offset - 1)
          throw new IllegalStateException("record-erasure copy count does not match ledger entry");
        int end = offset + 1 + copyCount;
        copies.addAll(fields.subList(offset + 1, end));
        int next = end;
        if (revisionPresent) revision = Long.parseLong(fields.get(next++));
        if (turnsPresent) {
          int turnCount = Integer.parseInt(fields.get(next++));
          if (turnCount < 0
              || turnCount > (fields.size() - next) / 3
              || (long) turnCount * 3 != fields.size() - next)
            throw new IllegalStateException("source-turn count does not match ledger entry");
          for (int i = 0; i < turnCount; i++) {
            if (!turns.add(
                new ErasureCertificate.SourceTurn(
                    fields.get(next++), fields.get(next++), fields.get(next++))))
              throw new IllegalStateException("duplicate source-turn identity");
          }
        }
        if (next != fields.size())
          throw new IllegalStateException("unexpected record-erasure ledger fields");
        if (copies.size() != copyCount)
          throw new IllegalStateException("duplicate record-erasure copy identity");
      }
      selection =
          Optional.of(
              new ErasureCertificate.Selection(
                  fields.get(14),
                  fields.get(15).isEmpty() ? Optional.empty() : Optional.of(fields.get(15)),
                  ids,
                  copies,
                  revision,
                  turns));
    } else if (fields.size() != 12 && fields.size() != 13) {
      throw new IllegalStateException(
          "erasure ledger entry has " + fields.size() + " fields, expected 13");
    }
    return new ErasureCertificate(
        MemoryScope.of(fields.get(0), fields.get(1)),
        fields.get(2),
        Instant.parse(fields.get(3)),
        Long.parseLong(fields.get(4)),
        ErasureMethod.valueOf(fields.get(5)),
        fields.get(6),
        fields.get(7).isEmpty()
            ? OptionalInt.empty()
            : OptionalInt.of(Integer.parseInt(fields.get(7))),
        PurgeStatus.valueOf(fields.get(8)),
        Instant.parse(fields.get(9)),
        fields.get(10).isEmpty() ? Optional.empty() : Optional.of(Instant.parse(fields.get(10))),
        Long.parseLong(fields.get(11)),
        // Entries written before the field existed were written by a journal that could redact.
        fields.size() < 13 || Boolean.parseBoolean(fields.get(12)),
        selection);
  }
}
