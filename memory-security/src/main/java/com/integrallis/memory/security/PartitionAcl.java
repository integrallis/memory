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

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Who may reach one partition, and how (#459, slice S3 of docs/proposals/credential-identity.md,
 * section 6.1). An entry's key is a principal id or {@code group:<name>}.
 *
 * <p>A {@link Kind#PERSON} partition whose scope id equals a principal's id has that principal as
 * its implicit {@link Role#OWNER}, so a user reaches their own segment without an entry ({@link
 * #roleOf}). A partition with no ACL at all is governed by the server's closed default (section
 * 6.3, owner decision D2), not by this class.
 *
 * @param segmentKey the partition ({@code MemoryScope.segmentKey()}: tenant and scope id)
 * @param kind whether the partition is a person's or shared
 * @param entries principal ids and {@code group:<name>} keys, each with its role
 */
public record PartitionAcl(String segmentKey, Kind kind, Map<String, Role> entries) {

  /** The prefix of an entry key that names a group rather than a principal. */
  public static final String GROUP_PREFIX = "group:";

  /** Whether a partition belongs to one person or is shared (a channel, a DM, a team space). */
  public enum Kind {
    PERSON,
    SHARED
  }

  /**
   * A role on a partition, highest first (section 6.1): {@code OWNER} reads, writes and administers
   * the ACL; {@code MEMBER} reads and writes; {@code READER} reads, and its writes are refused;
   * {@code GUEST} reads and writes this partition only.
   */
  public enum Role {
    OWNER,
    MEMBER,
    READER,
    GUEST;

    /** Whether this role may write to the partition: every role but {@link #READER}. */
    public boolean mayWrite() {
      return this != READER;
    }

    /** Whether this role administers the partition's ACL: {@link #OWNER} only. */
    public boolean administers() {
      return this == OWNER;
    }
  }

  public PartitionAcl {
    Objects.requireNonNull(segmentKey, "segmentKey");
    Objects.requireNonNull(kind, "kind");
    entries = Map.copyOf(entries);
    for (var key : entries.keySet()) {
      requireEntryKey(key);
    }
  }

  /**
   * The role {@code principalId} holds here: its own entry, a {@code group:} entry for one of
   * {@code groups}, or the implicit owner of a {@link Kind#PERSON} partition named after it,
   * whichever is highest.
   *
   * @param scopeId the partition's scope id (the part of {@link #segmentKey} after the tenant)
   * @param principalId the principal asking
   * @param groups the principal's groups, without the {@code group:} prefix
   */
  public Optional<Role> roleOf(String scopeId, String principalId, Set<String> groups) {
    Role best = null;
    if (kind == Kind.PERSON && scopeId.equals(principalId)) {
      best = Role.OWNER;
    }
    best = higher(best, entries.get(principalId));
    for (var group : groups) {
      best = higher(best, entries.get(GROUP_PREFIX + group));
    }
    return Optional.ofNullable(best);
  }

  private static Role higher(Role current, Role candidate) {
    if (candidate == null) {
      return current;
    }
    return current == null || candidate.ordinal() < current.ordinal() ? candidate : current;
  }

  /**
   * Refuses an entry key that is blank or carries a control character, which the stored form could
   * not keep apart from its separators.
   *
   * @throws IllegalArgumentException for such a key
   */
  public static String requireEntryKey(String key) {
    if (key == null || key.isBlank() || key.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException(
          "an ACL entry names a principal id or group:<name>, without control characters");
    }
    if (key.startsWith(GROUP_PREFIX) && key.length() == GROUP_PREFIX.length()) {
      throw new IllegalArgumentException("a group entry names its group: group:<name>");
    }
    return key;
  }
}
