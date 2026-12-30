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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.security.PartitionAcl;
import com.integrallis.memory.security.PartitionAcls;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import org.junit.jupiter.api.Test;

/**
 * #459 S3 (docs/proposals/credential-identity.md section 6.2): the facade keeps partition ACLs in
 * its attachment store, so they survive a restart wherever attachments do, and erasing a segment
 * removes its ACL with it.
 */
class PartitionAclLifecycleTest {

  private static final MemoryScope CHANNEL = MemoryScope.of("acme", "ch-leadership");
  private static final MemoryScope OTHER = MemoryScope.of("acme", "ch-ops");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  @Test
  void aclsLiveInTheAttachmentStoreAndErasureDropsTheSegmentsAcl() {
    var attachments = new InMemoryDocumentStore();
    var memory = Memory.builder().embedder(EMBEDDER).attachmentStore(attachments).build();
    memory.partitionAcls().put(CHANNEL, "u-mei", PartitionAcl.Role.OWNER, PartitionAcl.Kind.SHARED);
    memory.partitionAcls().put(OTHER, "u-tom", PartitionAcl.Role.MEMBER, PartitionAcl.Kind.SHARED);
    assertThat(new PartitionAcls(attachments, ignored -> 0).find(CHANNEL)).isPresent();

    memory.erase(Principal.user("ch-leadership", "acme"), CHANNEL, "erase-leadership");

    assertThat(memory.partitionAcls().find(CHANNEL)).isEmpty();
    assertThat(new PartitionAcls(attachments, ignored -> 0).find(CHANNEL)).isEmpty();
    assertThat(new PartitionAcls(attachments, ignored -> 0).find(OTHER)).isPresent();
  }
}
