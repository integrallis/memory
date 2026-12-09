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
import com.integrallis.memory.api.security.AccessGrant;
import com.integrallis.memory.api.security.AccessPolicy;
import com.integrallis.memory.api.security.Permission;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.security.Visibility;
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

  private static final String VERSION = "v3";

  /** The format version this build writes, for a scope's construction record (#55). */
  public static String formatVersion() {
    return VERSION;
  }

  /** Still readable: predates claim provenance, so its claims read back carrying none. */
  private static final String VERSION_2 = "v2";

  /**
   * Still readable: additionally predates access policies, so its records read back under the
   * default policy — exactly the behaviour they had when written.
   */
  private static final String VERSION_1 = "v1";

  private MemoryRecordCodec() {}

  /** Encodes {@code record} as length-prefixed text. */
  public static String encode(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    var out = new StringBuilder();
    var validity = record.validity();
    LengthPrefixed.append(out, VERSION);
    LengthPrefixed.append(out, record.id());
    LengthPrefixed.append(out, record.scope().tenantId());
    LengthPrefixed.append(out, record.scope().scopeId());
    LengthPrefixed.append(out, record.scope().agentId().orElse(""));
    LengthPrefixed.append(out, record.scope().sessionId().orElse(""));
    LengthPrefixed.append(out, record.typeId());
    LengthPrefixed.append(out, record.content());
    LengthPrefixed.append(out, validity.validFrom().toString());
    LengthPrefixed.append(out, validity.recordedAt().toString());
    LengthPrefixed.append(out, validity.expiredAt().toString());
    LengthPrefixed.append(out, Integer.toString(validity.invalidations().size()));
    // Sorted so an equal record encodes identically regardless of claim iteration order.
    validity.invalidations().stream()
        .sorted(
            Comparator.comparing(InvalidationClaim::at)
                .thenComparing(InvalidationClaim::writerId)
                .thenComparing(c -> c.reason().name()))
        .forEach(
            claim -> {
              LengthPrefixed.append(out, claim.at().toString());
              LengthPrefixed.append(out, claim.reason().name());
              LengthPrefixed.append(out, claim.causeContentHash().orElse(""));
              LengthPrefixed.append(out, claim.writerId());
              LengthPrefixed.append(out, claim.recordedAt().toString());
              LengthPrefixed.append(out, claim.provenanceRef().orElse(""));
            });
    LengthPrefixed.append(out, record.lastAccessedAt().toString());
    LengthPrefixed.append(out, Long.toString(record.accessCount()));
    LengthPrefixed.append(out, Double.toString(record.importance()));
    var access = record.access();
    LengthPrefixed.append(out, access.visibility().name());
    LengthPrefixed.append(out, access.sensitivity().name());
    LengthPrefixed.append(out, access.ownerId().orElse(""));
    LengthPrefixed.append(out, Integer.toString(access.grants().size()));
    for (var grant : access.grants()) {
      LengthPrefixed.append(out, grant.granteeId());
      LengthPrefixed.append(out, Integer.toString(grant.permissions().size()));
      for (var permission : grant.permissions().stream().sorted().toList()) {
        LengthPrefixed.append(out, permission.name());
      }
    }
    LengthPrefixed.append(out, Integer.toString(record.metadata().size()));
    // Sorted so encoding an equal record yields equal text.
    record.metadata().entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(
            entry -> {
              LengthPrefixed.append(out, entry.getKey());
              LengthPrefixed.append(out, entry.getValue());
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
    var cursor = new LengthPrefixed.Cursor(encoded);

    var version = cursor.next();
    if (!VERSION.equals(version) && !VERSION_2.equals(version) && !VERSION_1.equals(version)) {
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
      // v3 added the provenance reference; earlier versions carry none.
      var provenance = VERSION.equals(version) ? cursor.next() : "";
      var claim =
          cause.isEmpty()
              ? InvalidationClaim.of(at, reason, writerId, claimRecordedAt)
              : InvalidationClaim.causedBy(at, reason, cause, writerId, claimRecordedAt);
      claims.add(provenance.isEmpty() ? claim : claim.withProvenance(provenance));
    }
    var validity = new TemporalValidity(validFrom, claims, recordedAt, expiredAt);
    var lastAccessedAt = Instant.parse(cursor.next());
    var accessCount = Long.parseLong(cursor.next());
    var importance = Double.parseDouble(cursor.next());

    // v1 predates access policies; its records read back under the default policy, which is
    // exactly the behaviour they had when written.
    var access = AccessPolicy.defaults();
    if (VERSION.equals(version) || VERSION_2.equals(version)) {
      var visibility = Visibility.valueOf(cursor.next());
      var sensitivity = Sensitivity.valueOf(cursor.next());
      var ownerId = cursor.next();
      var grantCount = Integer.parseInt(cursor.next());
      var grants = new java.util.ArrayList<AccessGrant>(grantCount);
      for (var i = 0; i < grantCount; i++) {
        var granteeId = cursor.next();
        var permissionCount = Integer.parseInt(cursor.next());
        var permissions = new LinkedHashSet<Permission>();
        for (var j = 0; j < permissionCount; j++) {
          permissions.add(Permission.valueOf(cursor.next()));
        }
        grants.add(new AccessGrant(granteeId, permissions));
      }
      access =
          new AccessPolicy(
              visibility,
              sensitivity,
              ownerId.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(ownerId),
              grants);
    }

    var metadataSize = Integer.parseInt(cursor.next());
    var metadata = LinkedHashMap.<String, String>newLinkedHashMap(Math.max(metadataSize, 1));
    for (var i = 0; i < metadataSize; i++) {
      metadata.put(cursor.next(), cursor.next());
    }
    // #520: recall's current-version marks exist only on the copies a recall serves, set by the
    // engine. A stored value (a raw engine write, a record from before the keys were reserved) is
    // never read back, so no surface serves or renders a mark the engine did not set.
    metadata
        .keySet()
        .removeAll(com.integrallis.memory.api.provenance.EngineProvenance.RECALL_MARKS);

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
        access);
  }

  /** Reads the four scope fields; an empty agent or session is encoded as an empty string. */
  private static MemoryScope decodeScope(LengthPrefixed.Cursor cursor) {
    var scope = MemoryScope.of(cursor.next(), cursor.next());
    var agentId = cursor.next();
    if (!agentId.isEmpty()) {
      scope = scope.withAgent(agentId);
    }
    var sessionId = cursor.next();
    return sessionId.isEmpty() ? scope : scope.withSession(sessionId);
  }
}
