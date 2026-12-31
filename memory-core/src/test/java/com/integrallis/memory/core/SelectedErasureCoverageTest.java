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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.provenance.Authorship;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #460: author erasure must be exhaustive over the session store. Every kind of document the
 * sessions write is classified in {@link WorkingMemorySessions#SELECTED_ERASURE_COVERAGE}, every
 * key a working store actually holds falls under a classified kind, and every kind classified as
 * refused does refuse before mutation.
 */
class SelectedErasureCoverageTest {

  private static final char SEP = (char) 0x1F;
  private static final MemoryScope SHARED = MemoryScope.of("acme", "channel");
  private static final MemoryScope SESSION = SHARED.withSession("standup");
  private static final Instant AT = Instant.parse("2026-12-30T00:00:00Z");

  private final InMemoryDocumentStore sessionDocuments = new InMemoryDocumentStore();
  private final MemoryStore longTerm =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(16),
          null,
          RetrievalSettings.defaults().semanticOnly());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(sessionDocuments, longTerm);

  @AfterEach
  void close() {
    longTerm.close();
  }

  private static Set<String> declaredKinds() throws Exception {
    var kinds = new HashSet<String>();
    for (var field : WorkingMemorySessions.class.getDeclaredFields()) {
      if (Modifier.isStatic(field.getModifiers())
          && field.getType() == String.class
          && (field.getName().endsWith("_KIND") || field.getName().endsWith("_MARKER"))) {
        field.setAccessible(true);
        kinds.add((String) field.get(null));
      }
    }
    return kinds;
  }

  private void say(String author, String text) {
    sessions.append(
        SESSION,
        MemoryMessage.user(text, AT),
        AT,
        Trust.REPORTED,
        author == null ? Map.of() : Map.of(Authorship.AUTHOR, author));
  }

  private static ErasureCertificate.Selection nothingSelected() {
    return new ErasureCertificate.Selection("dana", Optional.empty(), Set.of());
  }

  @Test
  void everyDocumentKindTheSessionsDeclareIsClassified() throws Exception {
    assertThat(declaredKinds()).isNotEmpty();
    assertThat(WorkingMemorySessions.SELECTED_ERASURE_COVERAGE.keySet())
        .as("a new session document kind needs an author-erasure classification")
        .containsExactlyInAnyOrderElementsOf(declaredKinds());
  }

  @Test
  void everyKeyAWorkingSessionStoreHoldsHasAClassifiedKind() {
    say("dana", "Dana mentions her leave dates");
    say("tom", "Tom booked the meeting room");
    sessions.putAttachment(SESSION, "attachment body");
    var settled = SHARED.withSession("settled");
    sessions.serialized(
        settled,
        () -> {
          sessions.recordSettled(
              WorkingMemory.create(settled, AT).withData("task", "settled"), Duration.ofHours(1));
          return null;
        });
    var kinds = WorkingMemorySessions.SELECTED_ERASURE_COVERAGE.keySet();
    var keys = sessionDocuments.keysWithPrefix("");
    assertThat(keys).isNotEmpty();
    for (var key : keys) {
      assertThat(kinds.stream().anyMatch(kind -> key.equals(kind) || key.startsWith(kind + SEP)))
          .as("stored key %s has no author-erasure classification", key.replace(SEP, '|'))
          .isTrue();
    }
  }

  @Test
  void everyRefusedKindRefusesBeforeMutation() {
    say("tom", "Tom booked the meeting room");
    assertThatCode(() -> sessions.requireSelectedErasureSupport(SHARED, nothingSelected()))
        .as("plain stamped sessions are covered")
        .doesNotThrowAnyException();
    var refused = 0;
    for (var entry : WorkingMemorySessions.SELECTED_ERASURE_COVERAGE.entrySet()) {
      if (entry.getValue() != WorkingMemorySessions.SelectedErasureCoverage.REFUSED) continue;
      refused++;
      var key = entry.getKey() + SEP + SHARED.segmentKey() + SEP + "probe";
      sessionDocuments.put(key, "opaque caller content");
      assertThatThrownBy(() -> sessions.requireSelectedErasureSupport(SHARED, nothingSelected()))
          .as("kind %s", entry.getKey())
          .isInstanceOf(UnsupportedOperationException.class);
      assertThat(sessionDocuments.get(key)).contains("opaque caller content");
      sessionDocuments.delete(key);
    }
    assertThat(refused).isPositive();
  }

  @Test
  void authoredTurnsNameExactlyTheAuthorsStampedTurns() {
    say("dana", "Dana mentions her leave dates");
    say("tom", "Tom booked the meeting room");
    say(null, "An unattributed turn");
    say("dana", "Dana's second turn");
    var memory = sessions.get(SESSION, AT).orElseThrow();
    var danas =
        memory.messages().stream()
            .filter(turn -> turn.content().startsWith("Dana"))
            .map(MemoryMessage::turnId)
            .toList();
    assertThat(sessions.authoredTurns(SHARED, "dana"))
        .extracting(ErasureCertificate.SourceTurn::turnId)
        .containsExactlyInAnyOrderElementsOf(danas);
    assertThat(sessions.authoredTurns(SHARED, "dana"))
        .allSatisfy(turn -> assertThat(turn.sessionId()).isEqualTo("standup"));
    assertThat(sessions.authoredTurns(SHARED, "nobody")).isEmpty();
  }
}
