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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.store.DocumentStore;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The partition ACLs a deployment holds (#459, slice S3 of docs/proposals/credential-identity.md,
 * sections 6.1 and 6.2), keyed by segment.
 *
 * <p>Held in memory unless given a {@link DocumentStore}, in which case every change is written
 * through to it under the {@value #KEY_PREFIX} prefix before the call returns, and the ACLs it
 * holds are in force for the next instance over it, exactly as {@link Attachments} persists: a
 * restart can neither widen nor drop an ACL. Erasing a segment drops its ACL ({@link #drop}).
 *
 * <p>Nothing here decides who may change an ACL or what a role admits on a route; the server's
 * request gate does both.
 */
public final class PartitionAcls {

  /** The key prefix ACLs are stored under in their document store. */
  public static final String KEY_PREFIX = "acl:";

  private static final char LINE = '\n';
  private static final char FIELD = ' ';

  private final Map<String, PartitionAcl> bySegment = new ConcurrentHashMap<>();
  private final DocumentStore store;

  /** ACLs held for the life of this instance only. */
  public PartitionAcls() {
    this.store = null;
  }

  /**
   * ACLs kept in {@code store}: those it already holds are in force now, and each change is written
   * to it before the call that makes it returns.
   *
   * @throws IllegalStateException if the store holds an ACL this class cannot read
   */
  public PartitionAcls(DocumentStore store) {
    this.store = Objects.requireNonNull(store, "store");
    for (var key : store.keysWithPrefix(KEY_PREFIX)) {
      var value = store.get(key);
      if (value.isEmpty()) {
        continue;
      }
      var segment = key.substring(KEY_PREFIX.length());
      bySegment.put(segment, decode(segment, value.get()));
    }
  }

  /** The segment's ACL, or empty when it has none. */
  public Optional<PartitionAcl> find(MemoryScope segment) {
    return Optional.ofNullable(bySegment.get(segment.segmentKey()));
  }

  /**
   * Gives {@code entry} the role on the segment, creating its ACL when it has none.
   *
   * @param kindIfNew the kind of an ACL created by this call; an existing ACL keeps its kind
   * @return the ACL as it now stands
   */
  public PartitionAcl put(
      MemoryScope segment, String entry, PartitionAcl.Role role, PartitionAcl.Kind kindIfNew) {
    PartitionAcl.requireEntryKey(entry);
    Objects.requireNonNull(role, "role");
    Objects.requireNonNull(kindIfNew, "kindIfNew");
    return bySegment.compute(
        segment.segmentKey(),
        (key, existing) -> {
          var entries =
              new LinkedHashMap<String, PartitionAcl.Role>(
                  existing == null ? Map.of() : existing.entries());
          entries.put(entry, role);
          return written(
              new PartitionAcl(key, existing == null ? kindIfNew : existing.kind(), entries));
        });
  }

  /**
   * Replaces the segment's ACL with {@code entries}, as a connector mirroring a channel's
   * membership does.
   *
   * @return the ACL as it now stands
   */
  public PartitionAcl replace(
      MemoryScope segment, PartitionAcl.Kind kind, Map<String, PartitionAcl.Role> entries) {
    return bySegment.compute(
        segment.segmentKey(), (key, existing) -> written(new PartitionAcl(key, kind, entries)));
  }

  /**
   * Removes {@code entry} from the segment's ACL. The ACL itself stays, even with no entries left:
   * an ACL with nobody on it still closes the partition to everyone but its implicit owner.
   *
   * @return the ACL as it now stands, or empty when the segment has none
   */
  public Optional<PartitionAcl> remove(MemoryScope segment, String entry) {
    return Optional.ofNullable(
        bySegment.computeIfPresent(
            segment.segmentKey(),
            (key, existing) -> {
              if (!existing.entries().containsKey(entry)) {
                return existing;
              }
              var entries = new LinkedHashMap<>(existing.entries());
              entries.remove(entry);
              return written(new PartitionAcl(key, existing.kind(), entries));
            }));
  }

  /**
   * Drops the segment's ACL entirely, as erasing the segment does (section 6.2): the segment is
   * then governed by the closed default again.
   *
   * @return whether there was one
   */
  public boolean drop(MemoryScope segment) {
    var dropped = new boolean[1];
    bySegment.computeIfPresent(
        segment.segmentKey(),
        (key, existing) -> {
          // Every held ACL was written to the store, so a missing stored one means the two
          // disagree: refuse, keeping the ACL in force, rather than report a drop that may not
          // last.
          if (store != null && !store.delete(KEY_PREFIX + key)) {
            throw new IllegalStateException(
                "partition ACL " + key.replace((char) 0x1F, '/') + " is held but not stored");
          }
          dropped[0] = true;
          return null;
        });
    return dropped[0];
  }

  /** Written while the segment's entry is locked, so the stored order is the order applied. */
  private PartitionAcl written(PartitionAcl acl) {
    if (store != null) {
      store.put(KEY_PREFIX + acl.segmentKey(), encode(acl));
    }
    return acl;
  }

  /** The kind on the first line, then one {@code ROLE entry} line per entry. */
  private static String encode(PartitionAcl acl) {
    var text = new StringBuilder(acl.kind().name());
    acl.entries().entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(
            e -> text.append(LINE).append(e.getValue().name()).append(FIELD).append(e.getKey()));
    return text.toString();
  }

  private static PartitionAcl decode(String segment, String text) {
    try {
      var lines = text.split(String.valueOf(LINE), -1);
      var kind = PartitionAcl.Kind.valueOf(lines[0]);
      var entries = new LinkedHashMap<String, PartitionAcl.Role>();
      for (int i = 1; i < lines.length; i++) {
        var space = lines[i].indexOf(FIELD);
        entries.put(
            lines[i].substring(space + 1), PartitionAcl.Role.valueOf(lines[i].substring(0, space)));
      }
      return new PartitionAcl(segment, kind, entries);
    } catch (RuntimeException e) {
      throw new IllegalStateException(
          "unreadable stored partition ACL " + KEY_PREFIX + segment.replace((char) 0x1F, '/'), e);
    }
  }
}
