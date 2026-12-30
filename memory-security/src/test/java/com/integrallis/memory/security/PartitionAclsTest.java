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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.security.PartitionAcl.Kind;
import com.integrallis.memory.security.PartitionAcl.Role;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #459 S3 (docs/proposals/credential-identity.md sections 6.1 and 6.2): the roles a partition ACL
 * gives, and ACLs kept in a document store surviving a restart, exactly as attachments do.
 */
class PartitionAclsTest {

  private static final MemoryScope LEADERSHIP = MemoryScope.of("acme", "ch-leadership");
  private static final MemoryScope TOM = MemoryScope.of("acme", "u-tom");

  @Test
  void roleIsTheHighestOfOwnEntryGroupEntryAndImplicitOwner() {
    var acl =
        new PartitionAcl(
            LEADERSHIP.segmentKey(),
            Kind.SHARED,
            Map.of("u-mei", Role.READER, "group:leads", Role.MEMBER, "guest-victor", Role.GUEST));
    assertThat(acl.roleOf("ch-leadership", "u-mei", Set.of())).contains(Role.READER);
    assertThat(acl.roleOf("ch-leadership", "u-mei", Set.of("leads"))).contains(Role.MEMBER);
    assertThat(acl.roleOf("ch-leadership", "guest-victor", Set.of())).contains(Role.GUEST);
    assertThat(acl.roleOf("ch-leadership", "u-tom", Set.of("engineers"))).isEmpty();
    // A shared partition named like a principal has no implicit owner; a person's partition does.
    assertThat(acl.roleOf("u-tom", "u-tom", Set.of())).isEmpty();
    var person =
        new PartitionAcl(TOM.segmentKey(), Kind.PERSON, Map.of("tom-assistant", Role.MEMBER));
    assertThat(person.roleOf("u-tom", "u-tom", Set.of())).contains(Role.OWNER);
    assertThat(person.roleOf("u-tom", "tom-assistant", Set.of())).contains(Role.MEMBER);
    assertThat(Role.READER.mayWrite()).isFalse();
    assertThat(Role.GUEST.mayWrite()).isTrue();
    assertThat(Role.MEMBER.administers()).isFalse();
    assertThat(Role.OWNER.administers()).isTrue();
  }

  @Test
  void aclsInAStoreAreInForceForTheNextInstance(@TempDir Path dir) {
    var log = dir.resolve("attachments.log");
    try (var store = new FileDocumentStore(log)) {
      var first = new PartitionAcls(store, ignored -> 0);
      first.put(LEADERSHIP, "u-mei", Role.OWNER, Kind.SHARED);
      first.put(LEADERSHIP, "u-priya", Role.MEMBER, Kind.PERSON);
      first.put(LEADERSHIP, "group:board", Role.READER, Kind.PERSON);
      first.put(TOM, "tom-assistant", Role.MEMBER, Kind.PERSON);
      first.remove(TOM, "tom-assistant");
    }
    try (var store = new FileDocumentStore(log)) {
      var reopened = new PartitionAcls(store, ignored -> 0);
      var leadership = reopened.find(LEADERSHIP).orElseThrow();
      // An existing ACL keeps the kind it was created with.
      assertThat(leadership.kind()).isEqualTo(Kind.SHARED);
      assertThat(leadership.entries())
          .containsExactlyInAnyOrderEntriesOf(
              Map.of("u-mei", Role.OWNER, "u-priya", Role.MEMBER, "group:board", Role.READER));
      // Removing the last entry keeps the ACL, so the partition stays closed after a restart.
      assertThat(reopened.find(TOM).orElseThrow().entries()).isEmpty();
      assertThat(reopened.drop(TOM)).isTrue();
      assertThat(reopened.drop(TOM)).isFalse();
    }
    try (var store = new FileDocumentStore(log)) {
      var afterDrop = new PartitionAcls(store, ignored -> 0);
      assertThat(afterDrop.find(TOM)).isEmpty();
      assertThat(afterDrop.find(LEADERSHIP)).isPresent();
    }
  }

  @Test
  void replaceSetsTheWholeAclAndSharesTheStoreWithAttachments() {
    var store = new InMemoryDocumentStore();
    var attachments = new Attachments(store);
    attachments.attach(
        com.integrallis.memory.api.security.Principal.user("ops", "acme"),
        LEADERSHIP,
        com.integrallis.memory.api.security.AccessMode.READ_ONLY);
    var acls = new PartitionAcls(store, ignored -> 0);
    acls.put(LEADERSHIP, "u-mei", Role.OWNER, Kind.SHARED);
    acls.replace(LEADERSHIP, Kind.SHARED, Map.of("u-priya", Role.MEMBER));
    assertThat(new PartitionAcls(store, ignored -> 0).find(LEADERSHIP).orElseThrow().entries())
        .containsExactlyEntriesOf(Map.of("u-priya", Role.MEMBER));
    // Each reads its own prefix: neither mistakes the other's entries for its own.
    assertThat(new Attachments(store).count()).isEqualTo(1);
    assertThat(new PartitionAcls(store, ignored -> 0).find(LEADERSHIP)).isPresent();
    assertThat(store.keysWithPrefix(PartitionAcls.KEY_PREFIX)).hasSize(1);
  }

  @Test
  void anUnreadableStoredAclStopsTheOpenRatherThanDroppingIt() {
    var store = new InMemoryDocumentStore();
    store.put(PartitionAcls.KEY_PREFIX + LEADERSHIP.segmentKey(), "SHARED\nNOT_A_ROLE u-mei");
    assertThatIllegalStateException().isThrownBy(() -> new PartitionAcls(store, ignored -> 0));
  }

  @Test
  void aRacingErasureCannotRestampOldGrantsAsFresh() {
    var epoch = new java.util.concurrent.atomic.AtomicLong();
    var advanceOnRead = new java.util.concurrent.atomic.AtomicBoolean();
    var acls =
        new PartitionAcls(
            null,
            ignored -> advanceOnRead.getAndSet(false) ? epoch.getAndIncrement() : epoch.get());
    acls.put(LEADERSHIP, "old-owner", Role.OWNER, Kind.SHARED);
    advanceOnRead.set(true);
    acls.put(LEADERSHIP, "racing-member", Role.MEMBER, Kind.SHARED);
    assertThat(acls.find(LEADERSHIP)).isEmpty();
    acls.put(LEADERSHIP, "fresh-member", Role.MEMBER, Kind.SHARED);
    assertThat(acls.find(LEADERSHIP).orElseThrow().entries()).containsOnlyKeys("fresh-member");
  }

  @Test
  void persistedEpochsHideRestoredGrantsAndKeepFreshMembership(@TempDir Path dir) {
    var epoch = new java.util.concurrent.atomic.AtomicLong(2);
    var path = dir.resolve("acl.log");
    try (var store = new FileDocumentStore(path)) {
      new PartitionAcls(store, ignored -> epoch.get())
          .put(LEADERSHIP, "old-agent", Role.OWNER, Kind.SHARED);
    }
    epoch.set(3);
    try (var store = new FileDocumentStore(path)) {
      var restored = new PartitionAcls(store, ignored -> epoch.get());
      assertThat(restored.find(LEADERSHIP)).isEmpty();
      assertThat(restored.dropBelow(LEADERSHIP, 3)).isTrue();
      restored.put(LEADERSHIP, "fresh-agent", Role.MEMBER, Kind.SHARED);
    }
    try (var store = new FileDocumentStore(path)) {
      var reopened = new PartitionAcls(store, ignored -> epoch.get());
      assertThat(reopened.dropBelow(LEADERSHIP, 3)).isFalse();
      assertThat(reopened.find(LEADERSHIP).orElseThrow().entries()).containsOnlyKeys("fresh-agent");
    }
  }

  @Test
  void entryKeysWithControlCharactersOrAnEmptyGroupAreRefused() {
    var acls = new PartitionAcls();
    assertThatIllegalArgumentException()
        .isThrownBy(() -> acls.put(LEADERSHIP, "u-mei\nOWNER u-tom", Role.READER, Kind.SHARED));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> acls.put(LEADERSHIP, "group:", Role.READER, Kind.SHARED));
    assertThat(acls.find(LEADERSHIP)).isEmpty();
  }
}
