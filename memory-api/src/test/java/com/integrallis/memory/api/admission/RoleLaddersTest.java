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
package com.integrallis.memory.api.admission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RoleLaddersTest {
  @Test
  void usesTheHighestMatchingRoleInTheAuthorsOwnTenant() {
    var roles = new RoleLadders(Map.of("acme", "vp > lead > engineer", "other", "engineer > vp"));
    assertThat(roles.rank("acme", List.of("engineer", "lead", "visitor"))).hasValue(1);
    assertThat(roles.rank("other", List.of("engineer", "lead"))).hasValue(0);
    assertThat(roles.rank("unknown", List.of("vp"))).isEmpty();
    assertThat(roles.rank("acme", List.of("visitor"))).isEmpty();
  }

  @Test
  void assertedOrUnattributedMetadataDoesNotEstablishRank() {
    var roles = new RoleLadders(Map.of("acme", "vp > engineer"));
    var record =
        MemoryRecord.create(
            "claim",
            MemoryScope.of("acme", "team"),
            MemoryType.SEMANTIC,
            "Atlas uses Postgres.",
            Map.of("authorRoles", "vp"),
            Instant.EPOCH);
    assertThat(roles.rank(record)).isEmpty();
    assertThat(roles.rank(record.withMetadata("author", "priya"))).hasValue(0);
    assertThat(
            roles.rank(
                record.withMetadata("author", "priya").withMetadata("authorAsserted", "true")))
        .isEmpty();
  }

  @Test
  void refusesRoleNamesThatCouldSplitIntoMorePrivilegedRolesWhenStamped() {
    assertThatThrownBy(
            () ->
                com.integrallis.memory.api.security.Principal.user("visitor", "acme")
                    .credentialed(java.util.Set.of("visitor,vp")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void refusesAmbiguousOrEmptyLaddersInsteadOfSilentlyDisablingProtection() {
    for (var ladder : List.of("", "vp >", "> vp", "vp > vp", "vp,,lead", "vp >> engineer")) {
      assertThatThrownBy(() -> new RoleLadders(Map.of("acme", ladder)))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }
}
