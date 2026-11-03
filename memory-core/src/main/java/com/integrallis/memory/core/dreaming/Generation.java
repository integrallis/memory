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
package com.integrallis.memory.core.dreaming;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.codec.MemoryRecordCodec;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * One segment's memory at a point in its history: every record, and every journal entry, as one
 * immutable value (#27).
 *
 * <p><b>What a generation is.</b> The store has no generation counter; what it has is a segment's
 * records (current and closed alike, because history is part of the segment — {@link
 * MemoryStore#records}) and the segment's journal, whose entries carry a contiguous per-segment
 * sequence. A generation is the pair, read together under the store's write lock ({@link
 * MemoryStore#snapshot}). It is identified by {@link #contentHash()}, a SHA-256 over the canonical
 * encoding of every record ({@link MemoryRecordCodec}, the bytes the store itself persists) and
 * every journal line ({@link AdmissionJournal.Entry#toJsonLine()}), and positioned by {@link
 * #sequence()}, the sequence of the last journal entry it includes.
 *
 * <p><b>Why a value and not a view.</b> A dreaming job reads a generation and proposes the next
 * one. If it held the store it could write to it, and "the input is never modified" would be a
 * promise; holding immutable records and immutable lists, it cannot, and the promise is a property
 * of the types. Records are ordered by id and journal entries by sequence, so two snapshots of an
 * unchanged segment are equal and hash equally.
 *
 * <p><b>The journal is optional, and its absence is not emptiness.</b> A store with no journal
 * installed has no trail to snapshot; that is {@code Optional.empty()}, never an empty list,
 * because "nothing was ever decided" and "nobody wrote decisions down" are different facts.
 *
 * <p><b>What the hash covers.</b> Everything the codec encodes, access state included. Recall's
 * access-time write-back is deliberately unlocked in the store, so a recall between two snapshots
 * moves the hash; a caller using the hash as a precondition (#29) sees that as a change.
 *
 * @param scope the segment; any agent or session narrowing is removed
 * @param records every record in the segment, ordered by id; copied
 * @param journal every journal entry for the segment, ordered by sequence; empty when the store has
 *     no readable journal
 */
public record Generation(
    MemoryScope scope, List<MemoryRecord> records, Optional<List<AdmissionJournal.Entry>> journal) {

  public Generation {
    scope = Objects.requireNonNull(scope, "scope").segment();
    var byId = new ArrayList<>(Objects.requireNonNull(records, "records"));
    byId.sort(Comparator.comparing(MemoryRecord::id));
    records = List.copyOf(byId);
    journal =
        Objects.requireNonNull(journal, "journal")
            .map(
                entries ->
                    entries.stream()
                        .sorted(Comparator.comparingLong(AdmissionJournal.Entry::sequence))
                        .toList());
    for (var record : records) {
      if (!record.scope().sameSegment(scope)) {
        throw new IllegalArgumentException(
            "record " + record.id() + " belongs to another segment than " + scope.segmentKey());
      }
    }
    var segment = scope.segmentKey();
    for (var entry : journal.orElse(List.of())) {
      if (!entry.scope().equals(segment)) {
        throw new IllegalArgumentException(
            "journal entry " + entry.sequence() + " belongs to another segment");
      }
    }
  }

  /**
   * The segment's current generation, read from the store under its write lock, so no admission,
   * supersession, invalidation or erasure lands between the records and the journal.
   */
  public static Generation of(MemoryStore store, MemoryScope scope) {
    Objects.requireNonNull(store, "store");
    var snapshot = store.snapshot(scope);
    return new Generation(scope, snapshot.records(), snapshot.journal());
  }

  /**
   * The sequence of the last journal entry this generation includes; empty when there is no journal
   * or it holds nothing for the segment.
   */
  public OptionalLong sequence() {
    return journal
        .filter(entries -> !entries.isEmpty())
        .map(entries -> OptionalLong.of(entries.getLast().sequence()))
        .orElse(OptionalLong.empty());
  }

  /** The record with this id, if the generation holds one. */
  public Optional<MemoryRecord> record(String id) {
    Objects.requireNonNull(id, "id");
    return records.stream().filter(record -> record.id().equals(id)).findFirst();
  }

  /**
   * A SHA-256 over the generation's canonical bytes: the segment, each record's codec encoding in
   * id order, then each journal line in sequence order or a marker that there is no journal.
   */
  public String contentHash() {
    var digest = new FieldDigest().add("generation-v1").add(scope.segmentKey());
    digest.add("records").add(Integer.toString(records.size()));
    for (var record : records) {
      digest.add(MemoryRecordCodec.encode(record));
    }
    if (journal.isEmpty()) {
      digest.add("journal-absent");
    } else {
      digest.add("journal").add(Integer.toString(journal.get().size()));
      for (var entry : journal.get()) {
        digest.add(entry.toJsonLine());
      }
    }
    return digest.hex();
  }

  /** How a proposal names the generation it was computed from. */
  public Basis basis() {
    return new Basis(
        contentHash(),
        records.size(),
        journal.map(entries -> OptionalInt.of(entries.size())).orElse(OptionalInt.empty()),
        sequence());
  }

  /**
   * The generation a proposal was computed from, as the proposal records it.
   *
   * @param hash the generation's {@link Generation#contentHash()}
   * @param records how many records it held
   * @param journalEntries how many journal entries it held; empty when it had no journal
   * @param sequence the sequence of its last journal entry, when there was one
   */
  public record Basis(String hash, int records, OptionalInt journalEntries, OptionalLong sequence) {

    public Basis {
      Objects.requireNonNull(hash, "hash");
      Objects.requireNonNull(journalEntries, "journalEntries");
      Objects.requireNonNull(sequence, "sequence");
      if (records < 0) {
        throw new IllegalArgumentException("records must not be negative: " + records);
      }
    }
  }
}
