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
package com.integrallis.memory.cli;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * One version of a memory as the command line shows it, whichever backend it came from: the
 * embedded store hands over the record itself, the server its JSON, and both become this.
 *
 * <p>The validity is the library's own {@link TemporalValidity}, rebuilt from the server's fields
 * in remote mode, so a point-in-time question ({@code --as-of}, {@code --known-at}) is answered by
 * the same code in both modes: {@link #holdsAt}.
 *
 * @param id the version's id
 * @param type the memory type
 * @param content the text
 * @param tenant the tenant
 * @param user the subject the memory is about
 * @param agent the agent the memory is scoped to, if any
 * @param authority the write authority it was stored under, if recorded
 * @param contentHash what {@code --if-match} names
 * @param validity both timelines and the claims that closed the first
 * @param supersededBy the version that replaced this one, if any
 * @param lastAccessedAt the last recorded read
 * @param accessCount how many reads were recorded
 */
record CliRecord(
    String id,
    String type,
    String content,
    String tenant,
    String user,
    Optional<String> agent,
    Optional<String> authority,
    String contentHash,
    TemporalValidity validity,
    Optional<String> supersededBy,
    Instant lastAccessedAt,
    long accessCount) {

  /** The metadata key a superseded version names its replacement under (MemoryStore). */
  static final String SUPERSEDED_BY_KEY = "supersededBy";

  CliRecord {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(validity, "validity");
  }

  /** A stored memory, as the embedded backend reads it. */
  static CliRecord of(MemoryRecord record) {
    return new CliRecord(
        record.id(),
        record.typeId(),
        record.content(),
        record.scope().tenantId(),
        record.scope().scopeId(),
        record.scope().agentId(),
        Optional.ofNullable(record.metadata().get(WriteAuthority.KEY)),
        record.contentHash(),
        record.validity(),
        Optional.ofNullable(record.metadata().get(SUPERSEDED_BY_KEY)),
        record.lastAccessedAt(),
        record.accessCount());
  }

  /**
   * A memory as memory-server answers it ({@code MemoryResponse}): {@code createdAt} is when it was
   * recorded, {@code occurredAt} when it became true, and {@code validTo}, {@code expiredAt} and
   * {@code invalidations} close the two timelines.
   *
   * @throws CliException when a field the command line needs is missing
   */
  static CliRecord fromServer(JsonNode node) {
    var metadata = node.path("metadata");
    var claims = new HashSet<InvalidationClaim>();
    for (var claim : node.path("invalidations")) {
      claims.add(
          InvalidationClaim.of(
              instant(claim, "at"),
              InvalidationReason.valueOf(text(claim, "reason")),
              text(claim, "writerId"),
              instant(claim, "recordedAt")));
    }
    var expiredAt = node.path("expiredAt");
    var validity =
        new TemporalValidity(
            instant(node, "occurredAt"),
            claims,
            instant(node, "createdAt"),
            expiredAt.isNull() || expiredAt.isMissingNode()
                ? Instant.MAX
                : instant(node, "expiredAt"));
    return new CliRecord(
        text(node, "id"),
        text(node, "memoryType"),
        text(node, "text"),
        text(node, "namespace"),
        text(node, "userId"),
        optional(node, "agentId"),
        optional(metadata, WriteAuthority.KEY),
        text(node, "contentHash"),
        validity,
        optional(metadata, SUPERSEDED_BY_KEY),
        instant(node, "lastAccessedAt"),
        node.path("accessCount").asLong(0));
  }

  /** Whether this version was true at {@code asOf} as the store knew it at {@code knownAt}. */
  boolean holdsAt(Instant asOf, Optional<Instant> knownAt) {
    return knownAt
        .map(known -> validity.wasKnownAt(known) && validity.isValidAt(asOf, known))
        .orElseGet(() -> validity.isValidAt(asOf));
  }

  /** Whether this version is what the store believes now: still true and still the record. */
  boolean isCurrent(Instant now) {
    return validity.isValidAt(now) && validity.isCurrentRecord();
  }

  /** Who wrote this version: its agent, else the user it is about (a user writes only its own). */
  String writer() {
    return agent.orElse(user);
  }

  /** The claim that closed this version's valid time first, if one has. */
  Optional<InvalidationClaim> endedBy() {
    return validity.invalidations().stream()
        .min(
            Comparator.comparing(InvalidationClaim::at)
                .thenComparing(InvalidationClaim::recordedAt));
  }

  /** The document fields: the same keys, in the same order, in both modes. */
  Map<String, Object> fields(Instant now) {
    var map = new LinkedHashMap<String, Object>();
    map.put("id", id);
    map.put("type", type);
    map.put("content", content);
    map.put("tenant", tenant);
    map.put("user", user);
    map.put("agent", agent.orElse(null));
    map.put("authority", authority.orElse(null));
    map.put("contentHash", contentHash);
    map.put("current", isCurrent(now));
    map.put("validFrom", validity.validFrom().toString());
    map.put("validTo", validity.isOpenValidity() ? null : validity.validTo().toString());
    map.put("recordedAt", validity.recordedAt().toString());
    map.put("expiredAt", validity.isCurrentRecord() ? null : validity.expiredAt().toString());
    map.put("supersededBy", supersededBy.orElse(null));
    var claims = new ArrayList<Map<String, Object>>();
    validity.invalidations().stream()
        .sorted(
            Comparator.comparing(InvalidationClaim::at)
                .thenComparing(InvalidationClaim::recordedAt))
        .forEach(claim -> claims.add(claim(claim)));
    map.put("invalidations", claims);
    map.put("lastAccessedAt", lastAccessedAt.toString());
    map.put("accessCount", accessCount);
    return map;
  }

  /** A claim's fields. */
  static Map<String, Object> claim(InvalidationClaim claim) {
    var row = new LinkedHashMap<String, Object>();
    row.put("at", claim.at().toString());
    row.put("reason", claim.reason().name());
    row.put("writerId", claim.writerId());
    row.put("recordedAt", claim.recordedAt().toString());
    return row;
  }

  /** One line for a person: id, state, type and text. */
  String line(Instant now) {
    var state = isCurrent(now) ? "current" : validity.isOpenValidity() ? "replaced" : "closed";
    return id + "  " + state + "  " + type + "  " + content;
  }

  /** The labelled detail a person reads for one version. */
  List<String[]> rows(Instant now) {
    var rows = new ArrayList<String[]>();
    fields(now)
        .forEach(
            (key, value) -> {
              if (!key.equals("invalidations")) {
                rows.add(new String[] {key, value == null ? "-" : value.toString()});
              }
            });
    for (var claim : validity.invalidations()) {
      rows.add(
          new String[] {"closed", claim.at() + " " + claim.reason() + " by " + claim.writerId()});
    }
    return rows;
  }

  private static String text(JsonNode node, String field) {
    var value = node.get(field);
    if (value == null || value.isNull()) {
      throw new CliException(
          ExitCode.ERROR, "the server's memory has no '" + field + "'; is it an older build?");
    }
    return value.asString();
  }

  private static Optional<String> optional(JsonNode node, String field) {
    var value = node.get(field);
    return value == null || value.isNull() ? Optional.empty() : Optional.of(value.asString());
  }

  /** An instant as the server writes it: ISO-8601 text, or epoch seconds with a fraction. */
  private static Instant instant(JsonNode node, String field) {
    var value = node.get(field);
    if (value != null && value.isNumber()) {
      var decimal = value.decimalValue();
      var seconds = decimal.longValue();
      var nanos = decimal.subtract(java.math.BigDecimal.valueOf(seconds)).movePointRight(9);
      return Instant.ofEpochSecond(seconds, nanos.longValue());
    }
    return Instant.parse(text(node, field));
  }
}
