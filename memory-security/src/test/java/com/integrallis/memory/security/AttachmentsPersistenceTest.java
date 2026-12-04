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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import org.junit.jupiter.api.Test;

/**
 * #222: attachments kept in a document store are in force for the next instance over it, so a
 * restart can neither drop nor widen a read-only attachment.
 */
class AttachmentsPersistenceTest {

  private static final MemoryScope RUNBOOK = MemoryScope.of("acme", "runbook");
  private static final Principal READER = Principal.user("ops:12", "acme");

  @Test
  void attachmentsInAStoreAreInForceForTheNextInstance() {
    var store = new InMemoryDocumentStore();
    var first = new Attachments(store);
    assertThat(first.persisted()).isTrue();
    first.attach(READER, RUNBOOK, AccessMode.READ_WRITE);
    first.attach(READER, RUNBOOK, AccessMode.READ_ONLY);
    first.attach(READER, MemoryScope.of("acme", "wiki"), AccessMode.READ_WRITE);

    var reopened = new Attachments(store);
    assertThat(reopened.modeFor(READER, RUNBOOK)).contains(AccessMode.READ_ONLY);
    assertThat(reopened.modeFor(READER, MemoryScope.of("acme", "wiki")))
        .contains(AccessMode.READ_WRITE);
    assertThat(reopened.describeFor(READER)).isEqualTo(first.describeFor(READER));
    assertThat(reopened.count()).isEqualTo(first.count()).isEqualTo(2);
    assertThatExceptionOfType(SecuredMemoryStore.AttachmentWideningException.class)
        .isThrownBy(() -> reopened.attach(READER, RUNBOOK, AccessMode.READ_WRITE));
    assertThat(new Attachments(store).modeFor(READER, RUNBOOK)).contains(AccessMode.READ_ONLY);
  }

  @Test
  void attachmentsWithoutAStoreSayTheyAreNotPersisted() {
    assertThat(new Attachments().persisted()).isFalse();
  }
}
