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
 * 2304.03442), and {@code strength} grows by one on every recall — the spacing effect from
 * MemoryBank (arXiv 2305.10250), where retention is {@code e^(-t/S)}.
 *
 * @param id stable identifier; non-blank
 * @param typeId open type identifier — a built-in {@link MemoryType#id()} or a custom vertical type
 * @param content the memory text
 * @param metadata arbitrary string key/values; defensively copied and unmodifiable
 * @param validity the bi-temporal validity window
 * @param lastAccessedAt time of the most recent read
 * @param accessCount number of reads; non-negative
 * @param importance salience in {@code [0, 1]}, scored once at creation
 * @param strength retention strength; starts at {@code 1.0} and grows with each recall
 */
public record MemoryRecord(
    String id,
    String typeId,
    String content,
    Map<String, String> metadata,
    TemporalValidity validity,
    Instant lastAccessedAt,
    long accessCount,
    double importance,
    double strength) {

  /** Neutral importance assigned when a memory is created without an explicit score. */
  public static final double DEFAULT_IMPORTANCE = 0.5;

  /** Retention strength of a newly created memory. */
  public static final double INITIAL_STRENGTH = 1.0;

  // The ASCII unit separator: will not occur in ordinary content, so the hashed field sequence
  // stays unambiguous across boundaries (type "type" + content "ab" must not collide with
  // "typea" + "b").
  private static final char SEP = (char) 0x1F;

  public MemoryRecord {
    id = requireNonBlank(id, "id");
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
    if (!Double.isFinite(strength) || strength < INITIAL_STRENGTH) {
      throw new IllegalArgumentException(
          "strength must be finite and at least " + INITIAL_STRENGTH + ": " + strength);
    }
  }

  /**
   * Creates a new memory of a built-in type as of {@code now}: valid from now with both timelines
   * open, neutral importance, initial strength, and a zero access count.
   */
  public static MemoryRecord create(
      String id, MemoryType type, String content, Map<String, String> metadata, Instant now) {
    return create(id, Objects.requireNonNull(type, "type").id(), content, metadata, now);
  }

  /**
   * Creates a new memory of an arbitrary (possibly custom) type as of {@code now}. Verticals use
   * this overload to register domain-specific types without a core change.
   */
  public static MemoryRecord create(
      String id, String typeId, String content, Map<String, String> metadata, Instant now) {
    Objects.requireNonNull(now, "now");
    return new MemoryRecord(
        id,
        typeId,
        content,
        metadata,
        TemporalValidity.startingAt(now, now),
        now,
        0L,
        DEFAULT_IMPORTANCE,
        INITIAL_STRENGTH);
  }

  /** When the memory was created (the start of its transaction timeline). */
  public Instant createdAt() {
    return validity.recordedAt();
  }

  /**
   * A SHA-256 digest over the memory's <em>content fields only</em> — type, content, and metadata.
   * Timestamps, access state, importance, strength, and validity are excluded, so a record that has
   * merely been read, re-scored, or had its validity closed keeps the same hash. This is the exact
   * dedup key: two memories with equal hashes carry identical content.
   */
  public String contentHash() {
    var digest = sha256();
    digest.update(utf8(typeId));
    digest.update(separator());
    digest.update(utf8(content));
    // Sorted so the digest is independent of the metadata map's iteration order.
    for (var entry : new TreeMap<>(metadata).entrySet()) {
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
        id, typeId, content, metadata, validity, at, accessCount + 1L, importance, strength + 1.0);
  }

  /** Returns a copy with a different importance score. */
  public MemoryRecord withImportance(double newImportance) {
    return new MemoryRecord(
        id,
        typeId,
        content,
        metadata,
        validity,
        lastAccessedAt,
        accessCount,
        newImportance,
        strength);
  }

  /**
   * Returns a copy whose real-world validity is closed at {@code at} (see {@link
   * TemporalValidity}).
   */
  public MemoryRecord invalidate(Instant at) {
    return new MemoryRecord(
        id,
        typeId,
        content,
        metadata,
        validity.invalidate(at),
        lastAccessedAt,
        accessCount,
        importance,
        strength);
  }

  /** Returns a copy whose transaction window is closed at {@code transactionTime}. */
  public MemoryRecord supersede(Instant transactionTime) {
    return new MemoryRecord(
        id,
        typeId,
        content,
        metadata,
        validity.supersede(transactionTime),
        lastAccessedAt,
        accessCount,
        importance,
        strength);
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
