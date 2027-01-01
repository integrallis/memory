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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class SessionAttachmentErasureTest {
  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s1");
  private static final Instant NOW = Instant.parse("2026-11-10T00:00:00Z");

  private MemoryStore store() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(3),
        null,
        RetrievalSettings.defaults().semanticOnly());
  }

  @Test
  void writeAheadHidesAttachmentsBeforeDeletionAndKeepsOtherSegments() {
    try (var store = store()) {
      var documents = new InMemoryDocumentStore();
      var sessions = new WorkingMemorySessions(documents, store);
      var other = MemoryScope.of("acme", "riley").withSession("s1");
      var id = sessions.putAttachment(SESSION, "private image");
      sessions.putAttachment(other, "private image");
      store.beginErasure(SESSION, "erase", NOW, "test");
      assertThat(sessions.attachment(SESSION, id)).isEmpty();
      assertThat(sessions.attachment(other, id)).contains("private image");
      assertThat(sessions.eraseRestored(SESSION, store.erasureEpoch(SESSION))).isEqualTo(1);
      assertThat(documents.keysWithPrefix("wm-attachment")).hasSize(1);
    }
  }

  @Test
  void restoredOrphanIsRemovedWhileNewAttachmentsSurvive() {
    try (var store = store()) {
      var documents = new InMemoryDocumentStore();
      var sessions = new WorkingMemorySessions(documents, store);
      var id = sessions.putAttachment(SESSION, "erased image");
      var key = documents.keysWithPrefix("").iterator().next();
      var backup = documents.get(key).orElseThrow();
      store.beginErasure(SESSION, "erase", NOW, "test");
      sessions.eraseRestored(SESSION, store.erasureEpoch(SESSION));
      documents.put(key, backup);
      sessions.save(WorkingMemory.create(SESSION, NOW));
      var fresh = sessions.putAttachment(SESSION, "new image");
      var reopened = new WorkingMemorySessions(documents, store);
      assertThat(reopened.attachment(SESSION, id)).isEmpty();
      assertThat(reopened.eraseRestored(SESSION, store.erasureEpoch(SESSION))).isEqualTo(1);
      assertThat(documents.contains(key)).isFalse();
      assertThat(reopened.attachment(SESSION, fresh)).contains("new image");
      assertThat(reopened.eraseRestored(SESSION, store.erasureEpoch(SESSION))).isZero();
    }
  }

  @Test
  void anExplicitNewUploadOfTheSameBytesSurvivesRollForward() {
    try (var store = store()) {
      var documents = new InMemoryDocumentStore();
      var sessions = new WorkingMemorySessions(documents, store);
      sessions.save(WorkingMemory.create(SESSION, NOW));
      var id = sessions.putAttachment(SESSION, "image");
      store.beginErasure(SESSION, "erase", NOW, "test");
      assertThat(sessions.putAttachment(SESSION, "image")).isEqualTo(id);
      var gone = new ArrayList<MemoryScope>();
      sessions.onSessionGone(gone::add);
      sessions.eraseRestored(SESSION, store.erasureEpoch(SESSION));
      assertThat(sessions.attachment(SESSION, id)).contains("image");
      assertThat(gone).containsExactly(SESSION);
    }
  }

  /** #460: an attachment linked to its turn goes with its session and with its segment. */
  @Test
  void aLinkedAttachmentGoesWithItsSessionAndItsSegment() {
    try (var store = store()) {
      var documents = new InMemoryDocumentStore();
      var sessions = new WorkingMemorySessions(documents, store);
      var other = MemoryScope.of("acme", "riley").withSession("s1");
      sessions.save(WorkingMemory.create(SESSION, NOW));
      var id = sessions.putAttachment(SESSION, "t1", "private image");
      sessions.putAttachment(other, "t1", "private image");
      assertThat(sessions.attachment(SESSION, id)).contains("private image");
      store.beginErasure(SESSION, "erase", NOW, "test");
      assertThat(sessions.attachment(SESSION, id)).isEmpty();
      assertThat(sessions.attachment(other, id)).contains("private image");
      sessions.eraseRestored(SESSION, store.erasureEpoch(SESSION));
      assertThat(documents.keysWithPrefix("wm-attachment")).hasSize(1);

      sessions.save(WorkingMemory.create(other, NOW));
      sessions.delete(other, NOW);
      assertThat(documents.keysWithPrefix("wm-attachment")).isEmpty();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"legacy image", "~999~private image"})
  void legacyUnstampedAttachmentsAreEpochZero(String content) {
    try (var store = store()) {
      var documents = new InMemoryDocumentStore();
      var sessions = new WorkingMemorySessions(documents, store);
      var id = sessions.putAttachment(SESSION, content);
      var currentKey = documents.keysWithPrefix("").iterator().next();
      documents.delete(currentKey);
      var key = currentKey.replace("wm-attachment-epoch", "wm-attachment");
      documents.put(key, content);
      assertThat(sessions.attachment(SESSION, id)).contains(content);
      store.beginErasure(SESSION, "erase", NOW, "test");
      assertThat(sessions.attachment(SESSION, id)).isEmpty();
      sessions.eraseRestored(SESSION, store.erasureEpoch(SESSION));
      assertThat(documents.contains(key)).isFalse();
    }
  }
}
