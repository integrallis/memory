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
 * restart can neither widen nor drop an ACL. Erasing a segment drops its older ACL ({@link
 * #dropBelow}).
 *
 * <p>Nothing here decides who may change an ACL or what a role admits on a route; the server's
 * request gate does both.
 */
public final class PartitionAcls {

  /** The key prefix ACLs are stored under in their document store. */
  public static final String KEY_PREFIX = "acl:";

  private static final char LINE = '\n';
  private static final char FIELD = ' ';

  private record Stamped(PartitionAcl acl, long epoch) {}

  private final Map<String, Stamped> bySegment = new ConcurrentHashMap<>();
  private final java.util.function.ToLongFunction<MemoryScope> epochs;
  private final DocumentStore store;

  /** ACLs held for the life of this instance only. */
  public PartitionAcls() {
    this(null, ignored -> 0);
  }

  /** ACLs stamped with the segment's current erasure epoch; a null store keeps them in memory. */
  public PartitionAcls(DocumentStore store, java.util.function.ToLongFunction<MemoryScope> epochs) {
    this.store = store;
    this.epochs = Objects.requireNonNull(epochs, "epochs");
    if (store == null) return;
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
    return Optional.ofNullable(
            live(bySegment.get(segment.segmentKey()), epochs.applyAsLong(segment)))
        .map(Stamped::acl);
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
    return bySegment
        .compute(
            segment.segmentKey(),
            (key, existing) -> {
              var epoch = epochs.applyAsLong(segment);
              existing = live(existing, epoch);
              var entries =
                  new LinkedHashMap<String, PartitionAcl.Role>(
                      existing == null ? Map.of() : existing.acl().entries());
              entries.put(entry, role);
              return written(
                  epoch,
                  new PartitionAcl(
                      key, existing == null ? kindIfNew : existing.acl().kind(), entries));
            })
        .acl();
  }

  /**
   * Replaces the segment's ACL with {@code entries}, as a connector mirroring a channel's
   * membership does.
   *
   * @return the ACL as it now stands
   */
  public PartitionAcl replace(
      MemoryScope segment, PartitionAcl.Kind kind, Map<String, PartitionAcl.Role> entries) {
    return bySegment
        .compute(
            segment.segmentKey(),
            (key, existing) ->
                written(epochs.applyAsLong(segment), new PartitionAcl(key, kind, entries)))
        .acl();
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
                  var epoch = epochs.applyAsLong(segment);
                  existing = live(existing, epoch);
                  if (existing == null) {
                    if (store != null && !store.delete(KEY_PREFIX + key)) {
                      throw new IllegalStateException("stored partition ACL could not be removed");
                    }
                    return null;
                  }
                  if (!existing.acl().entries().containsKey(entry)) {
                    return existing;
                  }
                  var entries = new LinkedHashMap<>(existing.acl().entries());
                  entries.remove(entry);
                  return written(epoch, new PartitionAcl(key, existing.acl().kind(), entries));
                }))
        .map(Stamped::acl);
  }

  /** Drops the entire ACL when an authorized operator deletes the partition's membership. */
  public boolean drop(MemoryScope segment) {
    return dropMatching(segment, ignored -> true);
  }

  /** Removes only membership from before an erasure, retaining membership recreated afterward. */
  public boolean dropBelow(MemoryScope segment, long epoch) {
    return dropMatching(segment, existing -> existing.epoch() < epoch);
  }

  private boolean dropMatching(
      MemoryScope segment, java.util.function.Predicate<Stamped> predicate) {
    var dropped = new boolean[1];
    bySegment.computeIfPresent(
        segment.segmentKey(),
        (key, existing) -> {
          if (!predicate.test(existing)) return existing;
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
  private Stamped written(long epoch, PartitionAcl acl) {
    if (epoch < 0) throw new IllegalStateException("negative partition erasure epoch");
    var stamped = new Stamped(acl, epoch);
    if (store != null) {
      store.put(KEY_PREFIX + acl.segmentKey(), encode(stamped));
    }
    return stamped;
  }

  private static Stamped live(Stamped existing, long epoch) {
    return existing == null || existing.epoch() < epoch ? null : existing;
  }

  /** Epoch header, kind, then one {@code ROLE entry} line per entry. */
  private static String encode(Stamped stamped) {
    var acl = stamped.acl();
    var text =
        new StringBuilder("epochs-v1 ")
            .append(stamped.epoch())
            .append(LINE)
            .append(acl.kind().name());
    acl.entries().entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(
            e -> text.append(LINE).append(e.getValue().name()).append(FIELD).append(e.getKey()));
    return text.toString();
  }

  private static Stamped decode(String segment, String text) {
    try {
      var lines = text.split(String.valueOf(LINE), -1);
      int offset = 0;
      long epoch = 0;
      if (lines[0].startsWith("epochs-v1 ")) {
        epoch = Long.parseLong(lines[0].substring("epochs-v1 ".length()));
        if (epoch < 0) throw new IllegalArgumentException("negative ACL epoch");
        offset = 1;
      }
      var kind = PartitionAcl.Kind.valueOf(lines[offset]);
      var entries = new LinkedHashMap<String, PartitionAcl.Role>();
      for (int i = offset + 1; i < lines.length; i++) {
        var space = lines[i].indexOf(FIELD);
        entries.put(
            lines[i].substring(space + 1), PartitionAcl.Role.valueOf(lines[i].substring(0, space)));
      }
      return new Stamped(new PartitionAcl(segment, kind, entries), epoch);
    } catch (RuntimeException e) {
      throw new IllegalStateException(
          "unreadable stored partition ACL " + KEY_PREFIX + segment.replace((char) 0x1F, '/'), e);
    }
  }
}
