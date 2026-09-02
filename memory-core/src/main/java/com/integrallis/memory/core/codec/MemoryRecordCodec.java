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
package com.integrallis.memory.core.codec;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;

/**
 * Encodes a {@link MemoryRecord} to and from the text a {@link
 * com.integrallis.memory.api.store.DocumentStore} holds.
 *
 * <p>The format is a sequence of length-prefixed fields, {@code <length>:<value>} separated by a
 * single space. Because every value announces its length, no value needs escaping and no content —
 * however adversarial, including text that mimics the encoding itself — can be mistaken for a
 * delimiter. That removes the class of bugs a delimiter-and-escape format invites, and keeps the
 * core free of a serialization dependency.
 *
 * <p>The first field is a format version, so a later format can be introduced without misreading
 * existing data.
 */
public final class MemoryRecordCodec {

  private static final String VERSION = "v1";
  private static final char SEPARATOR = ' ';
  private static final char LENGTH_TERMINATOR = ':';

  private MemoryRecordCodec() {}

  /** Encodes {@code record} as length-prefixed text. */
  public static String encode(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    var out = new StringBuilder();
    var validity = record.validity();
    append(out, VERSION);
    append(out, record.id());
    append(out, record.scope().tenantId());
    append(out, record.scope().scopeId());
    append(out, record.scope().agentId().orElse(""));
    append(out, record.scope().sessionId().orElse(""));
    append(out, record.typeId());
    append(out, record.content());
    append(out, validity.validFrom().toString());
    append(out, validity.recordedAt().toString());
    append(out, validity.expiredAt().toString());
    append(out, Integer.toString(validity.invalidations().size()));
    // Sorted so an equal record encodes identically regardless of claim iteration order.
    validity.invalidations().stream()
        .sorted(
            Comparator.comparing(InvalidationClaim::at)
                .thenComparing(InvalidationClaim::writerId)
                .thenComparing(c -> c.reason().name()))
        .forEach(
            claim -> {
              append(out, claim.at().toString());
              append(out, claim.reason().name());
              append(out, claim.causeContentHash().orElse(""));
              append(out, claim.writerId());
              append(out, claim.recordedAt().toString());
            });
    append(out, record.lastAccessedAt().toString());
    append(out, Long.toString(record.accessCount()));
    append(out, Double.toString(record.importance()));
    append(out, Integer.toString(record.metadata().size()));
    // Sorted so encoding an equal record yields equal text.
    record.metadata().entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(
            entry -> {
              append(out, entry.getKey());
              append(out, entry.getValue());
            });
    return out.toString();
  }

  /**
   * Decodes text produced by {@link #encode}.
   *
   * @throws IllegalArgumentException if the text is malformed, truncated, or of an unknown version
   */
  public static MemoryRecord decode(String encoded) {
    Objects.requireNonNull(encoded, "encoded");
    var cursor = new Cursor(encoded);

    var version = cursor.next();
    if (!VERSION.equals(version)) {
      throw new IllegalArgumentException("unsupported record format version: " + version);
    }

    var id = cursor.next();
    var scope = decodeScope(cursor);
    var typeId = cursor.next();
    var content = cursor.next();
    var validFrom = Instant.parse(cursor.next());
    var recordedAt = Instant.parse(cursor.next());
    var expiredAt = Instant.parse(cursor.next());
    var claimCount = Integer.parseInt(cursor.next());
    var claims = new LinkedHashSet<InvalidationClaim>();
    for (var i = 0; i < claimCount; i++) {
      var at = Instant.parse(cursor.next());
      var reason = InvalidationReason.valueOf(cursor.next());
      var cause = cursor.next();
      var writerId = cursor.next();
      var claimRecordedAt = Instant.parse(cursor.next());
      claims.add(
          cause.isEmpty()
              ? InvalidationClaim.of(at, reason, writerId, claimRecordedAt)
              : InvalidationClaim.causedBy(at, reason, cause, writerId, claimRecordedAt));
    }
    var validity = new TemporalValidity(validFrom, claims, recordedAt, expiredAt);
    var lastAccessedAt = Instant.parse(cursor.next());
    var accessCount = Long.parseLong(cursor.next());
    var importance = Double.parseDouble(cursor.next());

    var metadataSize = Integer.parseInt(cursor.next());
    var metadata = LinkedHashMap.<String, String>newLinkedHashMap(Math.max(metadataSize, 1));
    for (var i = 0; i < metadataSize; i++) {
      metadata.put(cursor.next(), cursor.next());
    }

    return new MemoryRecord(
        id, scope, typeId, content, metadata, validity, lastAccessedAt, accessCount, importance);
  }

  /** Reads the four scope fields; an empty agent or session is encoded as an empty string. */
  private static MemoryScope decodeScope(Cursor cursor) {
    var scope = MemoryScope.of(cursor.next(), cursor.next());
    var agentId = cursor.next();
    if (!agentId.isEmpty()) {
      scope = scope.withAgent(agentId);
    }
    var sessionId = cursor.next();
    return sessionId.isEmpty() ? scope : scope.withSession(sessionId);
  }

  private static void append(StringBuilder out, String value) {
    if (!out.isEmpty()) {
      out.append(SEPARATOR);
    }
    out.append(value.length()).append(LENGTH_TERMINATOR).append(value);
  }

  /** Walks a length-prefixed sequence, failing loudly rather than returning partial data. */
  private static final class Cursor {

    private final String text;
    private int position;

    Cursor(String text) {
      this.text = text;
    }

    String next() {
      if (position > 0) {
        expect(SEPARATOR);
      }
      var terminator = text.indexOf(LENGTH_TERMINATOR, position);
      if (terminator < 0) {
        throw malformed("missing length terminator");
      }
      int length;
      try {
        length = Integer.parseInt(text, position, terminator, 10);
      } catch (NumberFormatException e) {
        throw malformed("unparsable field length");
      }
      if (length < 0) {
        throw malformed("negative field length");
      }
      var start = terminator + 1;
      var end = start + length;
      if (end > text.length()) {
        throw malformed("field extends past the end of the input");
      }
      position = end;
      return text.substring(start, end);
    }

    private void expect(char expected) {
      if (position >= text.length() || text.charAt(position) != expected) {
        throw malformed("expected a field separator");
      }
      position++;
    }

    private IllegalArgumentException malformed(String reason) {
      return new IllegalArgumentException(
          "malformed memory record at offset " + position + ": " + reason);
    }
  }
}
