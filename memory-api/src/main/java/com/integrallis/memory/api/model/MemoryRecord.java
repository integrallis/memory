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
package com.integrallis.memory.api.model;

import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.temporal.TemporalValidity;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The central memory entity: an immutable record of one piece of content, its type, arbitrary
 * string metadata, its bi-temporal {@link TemporalValidity}, and the signals that drive retention
 * and ranking.
 *
 * <p>The embedding vector is deliberately <em>not</em> held here — it lives in the vector index
 * keyed by {@link #id()}, so a {@code MemoryRecord} stays a clean value type (no array breaking
 * equality) and the store maps between the two. Lifecycle transitions ({@link #withAccess}, {@link
 * #withImportance}, {@link #invalidate}, {@link #supersede}) return new records; instances are
 * never mutated.
 *
 * <p>Retention signals: {@code importance} is scored once at creation (Generative Agents, arXiv
 * 2304.03442), while {@link #strength()} is derived from the access count — recording a recall and
 * strengthening a memory are the same event, so only one of them is stored.
 *
 * @param id stable identifier; non-blank
 * @param scope the tenant, subject, and optional agent/session this memory belongs to
 * @param typeId open type identifier — a built-in {@link MemoryType#id()} or a custom vertical type
 * @param content the memory text
 * @param metadata arbitrary string key/values; defensively copied and unmodifiable
 * @param validity the bi-temporal validity window
 * @param lastAccessedAt time of the most recent read
 * @param accessCount number of reads; non-negative
 * @param importance salience in {@code [0, 1]}, scored once at creation
 */
public record MemoryRecord(
    String id,
    MemoryScope scope,
    String typeId,
    String content,
    Map<String, String> metadata,
    TemporalValidity validity,
    Instant lastAccessedAt,
    long accessCount,
    double importance,
    AccessPolicy access) {

  /** Neutral importance assigned when a memory is created without an explicit score. */
  public static final double DEFAULT_IMPORTANCE = 0.5;

  /** Retention strength of a memory that has never been recalled. */
  public static final double INITIAL_STRENGTH = 1.0;

  // The ASCII unit separator: will not occur in ordinary content, so the hashed field sequence
  // stays unambiguous across boundaries (type "type" + content "ab" must not collide with
  // "typea" + "b").
  private static final char SEP = (char) 0x1F;

  public MemoryRecord {
    Objects.requireNonNull(access, "access");
    id = requireNonBlank(id, "id");
    Objects.requireNonNull(scope, "scope");
    typeId = requireNonBlank(typeId, "typeId");
    Objects.requireNonNull(content, "content");
    metadata = Map.copyOf(Objects.requireNonNull(metadata, "metadata"));
    Objects.requireNonNull(validity, "validity");
    Objects.requireNonNull(lastAccessedAt, "lastAccessedAt");
    if (accessCount < 0L) {
      throw new IllegalArgumentException("accessCount must be non-negative: " + accessCount);
    }
    if (!(importance >= 0.0 && importance <= 1.0)) { // also rejects NaN
      throw new IllegalArgumentException("importance must be in [0, 1]: " + importance);
    }
  }

  /**
   * Retention strength, in the sense of MemoryBank (arXiv 2305.10250): a memory strengthens each
   * time it is recalled, so retention decays as {@code e^(-t/S)}.
   *
   * <p>This is <em>derived</em>, never stored. Recording an access and strengthening a memory are
   * the same event, so storing both would be storing one fact twice — and two nodes merging their
   * own copies of a derived value is exactly how increments get lost.
   */
  public double strength() {
    return INITIAL_STRENGTH + accessCount;
  }

  /**
   * Creates a new memory of a built-in type as of {@code now}: valid from now with both timelines
   * open, neutral importance, initial strength, and a zero access count.
   */
  public static MemoryRecord create(
      String id,
      MemoryScope scope,
      MemoryType type,
      String content,
      Map<String, String> metadata,
      Instant now) {
    return create(id, scope, Objects.requireNonNull(type, "type").id(), content, metadata, now);
  }

  /**
   * Creates a new memory of an arbitrary (possibly custom) type as of {@code now}. Verticals use
   * this overload to register domain-specific types without a core change.
   */
  public static MemoryRecord create(
      String id,
      MemoryScope scope,
      String typeId,
      String content,
      Map<String, String> metadata,
      Instant now) {
    Objects.requireNonNull(now, "now");
    return new MemoryRecord(
        id,
        scope,
        typeId,
        content,
        metadata,
        TemporalValidity.startingAt(now, now),
        now,
        0L,
        DEFAULT_IMPORTANCE,
        AccessPolicy.defaults());
  }

  /** When the memory was created (the start of its transaction timeline). */
  public Instant createdAt() {
    return validity.recordedAt();
  }

  /**
   * A SHA-256 digest over the memory's <em>content fields only</em> — type, content, and metadata
   * other than the write authority. Timestamps, access state, importance, strength, and validity
   * are excluded, so a record that has merely been read, re-scored, or had its validity closed
   * keeps the same hash. This is the exact dedup key: two memories with equal hashes carry
   * identical content.
   *
   * <p>The authored lifecycle (#58), {@link AuthoredStatus#KEY} and {@code StaleAfter.KEY}, is
   * covered, deliberately and unlike the write authority. Both are statements the author makes in
   * the same breath as the content (OKF puts them in the same front matter), so changing either is
   * an edit and becomes a new version through supersession, with the old reading kept. Two
   * consequences depend on it: a re-imported OKF concept whose status or date changed supersedes
   * its earlier reading instead of being dropped as an unchanged duplicate, and a stale memory
   * re-asserted with a later date (or none) is a new memory rather than a duplicate of the retired
   * one, so it reappears.
   *
   * <p>The authorship keys ({@code Authorship.KEYS}, #460) are excluded like the write authority:
   * the engine stamps them from the writing principal.
   *
   * <p>The repetition counter's keys ({@link Repetitions}, #85) are excluded like the write
   * authority: they count how often the content was said, which is not what it says.
   *
   * <p>Recall's current-version marks (#520), {@code EngineProvenance.RECALL_MARKS}, are excluded
   * too: they are set on a served copy and never stored.
   *
   * <p>An attestation (#59), every {@code Attestation.PREFIX} key, is covered for the same reason:
   * it is the writer's statement of where the value came from, made with the value. So the same
   * text attested and asserted are two memories, neither deduplicated into the other (which would
   * lose one provenance or invent the other), and a tampered attestation is a different version
   * rather than a silent duplicate of the honest one.
   */
  public String contentHash() {
    var digest = sha256();
    // The segment is part of content identity, so one tenant's memory can never be mistaken for
    // another's — the cross-tenant dedup leak that a bare content hash invites.
    digest.update(utf8(scope.segmentKey()));
    digest.update(separator());
    digest.update(utf8(typeId));
    digest.update(separator());
    digest.update(utf8(content));
    // Sorted so the digest is independent of the metadata map's iteration order.
    for (var entry : new TreeMap<>(metadata).entrySet()) {
      if (entry.getKey().equals(com.integrallis.memory.api.provenance.WriteAuthority.KEY)) {
        // Who wrote a memory does not change what it says (#22): the same text from a hook and
        // from a person is one memory, and the duplicate's decision still carries its own writer's
        // authority into the journal. No record held this key before it existed, so no stored
        // hash changes.
        continue;
      }
      if (com.integrallis.memory.api.provenance.EngineProvenance.RECALL_MARKS.contains(
          entry.getKey())) {
        // Recall's current-version marks (#520): set on a served copy to say which version is
        // current, never stored, so the copy hashes as the stored record does and a conditional
        // write or a replay comparison made from what was served still matches.
        continue;
      }
      if (com.integrallis.memory.api.provenance.Authorship.KEYS.contains(entry.getKey())) {
        // Who a memory is attributed to and who wrote it (#460), for the reason the write
        // authority is left out (#22): the engine stamps them on the way in, so the record a
        // caller sent and the one stored are the same memory, and a conditional write or a
        // duplicate check made from either still matches. No record held them before they existed.
        continue;
      }
      if (Repetitions.isKey(entry.getKey())) {
        // The repetition counter's bookkeeping (#85): counting a repeat must leave the memory the
        // same memory, or the next repeat would no longer be its exact duplicate. Only the counter
        // writes these keys, and no record held them before it existed, so no stored hash changes.
        continue;
      }
      digest.update(separator());
      digest.update(utf8(entry.getKey()));
      digest.update(separator());
      digest.update(utf8(entry.getValue()));
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  /**
   * Returns a copy marked as read at {@code at}: access count incremented and retention strength
   * grown by one (the MemoryBank spacing effect).
   */
  public MemoryRecord withAccess(Instant at) {
    Objects.requireNonNull(at, "at");
    return new MemoryRecord(
        id, scope, typeId, content, metadata, validity, at, accessCount + 1L, importance, access);
  }

  /**
   * The same memory under a different validity — how an invalidation claim lands on a record.
   *
   * <p>Everything else is unchanged on purpose: invalidation is a statement about when the memory
   * held, not an edit of what it said.
   */
  public MemoryRecord withValidity(TemporalValidity newValidity) {
    return new MemoryRecord(
        id,
        scope,
        typeId,
        content,
        metadata,
        newValidity,
        lastAccessedAt,
        accessCount,
        importance,
        access);
  }

  /**
   * The same memory filed under a different type — how promotion recategorizes a staged record.
   *
   * <p>Note the content hash covers the type, so a retyped record is a different memory for
   * deduplication purposes; that is correct, since "the launch happened" as an event and as a fact
   * are different claims.
   */
  public MemoryRecord withTypeId(String newTypeId) {
    Objects.requireNonNull(newTypeId, "newTypeId");
    return new MemoryRecord(
        id,
        scope,
        newTypeId,
        content,
        metadata,
        validity,
        lastAccessedAt,
        accessCount,
        importance,
        access);
  }

  /**
   * The same memory under a different access policy.
   *
   * <p>The content hash deliberately excludes the policy: sharing or reclassifying a memory is
   * governance, not a change to what is remembered, and must not make it a "different" memory for
   * deduplication.
   */
  public MemoryRecord withAccess(AccessPolicy newAccess) {
    return new MemoryRecord(
        id,
        scope,
        typeId,
        content,
        metadata,
        validity,
        lastAccessedAt,
        accessCount,
        importance,
        newAccess);
  }

  /**
   * The same memory with different text — the redaction escape hatch, and nothing else.
   *
   * <p>Editing remembered content is otherwise forbidden by design (corrections are new memories
   * plus invalidation claims); redaction is the one case where the stored text itself must change,
   * because the point is that the original words no longer exist here.
   */
  public MemoryRecord withContent(String newContent) {
    return new MemoryRecord(
        id,
        scope,
        typeId,
        newContent,
        metadata,
        validity,
        lastAccessedAt,
        accessCount,
        importance,
        access);
  }

  /** The same memory with one metadata entry added or replaced. */
  public MemoryRecord withMetadata(String key, String value) {
    var next = new java.util.LinkedHashMap<>(metadata);
    next.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
    return new MemoryRecord(
        id,
        scope,
        typeId,
        content,
        next,
        validity,
        lastAccessedAt,
        accessCount,
        importance,
        access);
  }

  /** Returns a copy without one metadata key; unchanged if the key is absent. */
  public MemoryRecord withoutMetadata(String key) {
    if (!metadata.containsKey(Objects.requireNonNull(key, "key"))) {
      return this;
    }
    var next = new java.util.LinkedHashMap<>(metadata);
    next.remove(key);
    return new MemoryRecord(
        id,
        scope,
        typeId,
        content,
        next,
        validity,
        lastAccessedAt,
        accessCount,
        importance,
        access);
  }

  /** Returns a copy with a different importance score. */
  public MemoryRecord withImportance(double newImportance) {
    return new MemoryRecord(
        id,
        scope,
        typeId,
        content,
        metadata,
        validity,
        lastAccessedAt,
        accessCount,
        newImportance,
        access);
  }

  /**
   * Returns a copy whose real-world validity is closed at {@code at} (see {@link
   * TemporalValidity}).
   */
  public MemoryRecord invalidate(Instant at) {
    return new MemoryRecord(
        id,
        scope,
        typeId,
        content,
        metadata,
        validity.invalidate(at),
        lastAccessedAt,
        accessCount,
        importance,
        access);
  }

  /** Returns a copy whose transaction window is closed at {@code transactionTime}. */
  public MemoryRecord supersede(Instant transactionTime) {
    return new MemoryRecord(
        id,
        scope,
        typeId,
        content,
        metadata,
        validity.supersede(transactionTime),
        lastAccessedAt,
        accessCount,
        importance,
        access);
  }

  /**
   * Whether this memory both held in the world and was known to the system at the given instants.
   */
  public boolean holdsAt(Instant eventTime, Instant transactionTime) {
    return validity.holdsAt(eventTime, transactionTime);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      // Every Java platform is required to support SHA-256.
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static byte[] utf8(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] separator() {
    return new byte[] {(byte) SEP};
  }

  private static String requireNonBlank(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }
}
