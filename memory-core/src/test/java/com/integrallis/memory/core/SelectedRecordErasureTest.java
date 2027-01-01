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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.erasure.ErasureLedger;
import com.integrallis.memory.api.erasure.ErasureMethod;
import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SelectedRecordErasureTest {
  static final MemoryScope SHARED = MemoryScope.of("acme", "channel");
  static final Instant AT = Instant.parse("2026-12-21T00:00:00Z");

  static MemoryRecord record(String id, String author) {
    return MemoryRecord.create(
        id, SHARED, MemoryType.SEMANTIC, "private " + id, Map.of("author", author), AT);
  }

  static ErasureCertificate begun(String request, Set<String> ids) {
    return new ErasureCertificate(
        SHARED,
        request,
        AT,
        0,
        ErasureMethod.PHYSICAL_DELETE,
        "privacy",
        OptionalInt.empty(),
        PurgeStatus.BEGUN,
        AT.plusSeconds(60),
        Optional.empty(),
        0,
        true,
        Optional.of(new ErasureCertificate.Selection("dana", Optional.empty(), ids)));
  }

  /**
   * #460, a refusal kept by design: a review item raised before #685 does not say which records its
   * evidence names, so no author erasure can tell whether it quotes the selected records. It
   * refuses before anything is frozen or deleted, naming why.
   */
  @Test
  void aLegacyReviewOfUnknownProvenanceRefusesBeforeMutation() {
    var documents = new InMemoryDocumentStore();
    try (var store = new MemoryStore(documents, new BruteForceVectorIndex(2))) {
      store.remember(record("selected", "dana"), new float[] {1, 0});
      var legacy =
          new com.integrallis.memory.api.review.ReviewItem(
              "legacy-review",
              SHARED,
              com.integrallis.memory.api.review.ReviewItem.Kind.CONFLICT,
              "selected",
              Optional.empty(),
              java.util.List.of(),
              "evidence text of unknown provenance",
              com.integrallis.memory.api.review.ReviewItem.Status.OPEN,
              AT,
              Optional.empty());
      documents.put(
          "review:" + SHARED.segmentKey() + (char) 0x1F + "legacy-review",
          ReviewItemCodec.encode(legacy));
      assertThatThrownBy(
              () ->
                  store.selectForErasure(
                      SHARED,
                      "dana",
                      Optional.empty(),
                      Set.of(),
                      Set.of(),
                      WorkingMemorySessions.Replies.none()))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("review provenance is unknown");
      assertThatThrownBy(
              () -> store.eraseRecords(SHARED, "dana", Optional.empty(), "request", AT, "privacy"))
          .isInstanceOf(UnsupportedOperationException.class);
      assertThat(store.erasureLedger().entries()).isEmpty();
      assertThat(store.records(SHARED)).extracting(MemoryRecord::id).containsExactly("selected");
    }
  }

  @Test
  void sessionRestoreUsesTheCertificateAndPreservesTranscriptFlags() {
    try (var store = new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(2))) {
      var documents = new InMemoryDocumentStore();
      var sessions = new WorkingMemorySessions(documents, store);
      var scope = SHARED.withSession("restored");
      var hidden = com.integrallis.memory.api.model.MemoryMessage.user("hidden turn", AT);
      var failed =
          com.integrallis.memory.api.model.MemoryMessage.user("failed turn", AT.plusSeconds(1))
              .markFailed();
      var kept = MemoryRecord.create("kept", SHARED, MemoryType.SEMANTIC, "kept", Map.of(), AT);
      var selected =
          MemoryRecord.create("selected", SHARED, MemoryType.SEMANTIC, "selected", Map.of(), AT);
      sessions.save(
          com.integrallis.memory.api.model.WorkingMemory.create(scope, AT)
              .withMessages(java.util.List.of(hidden, failed))
              .withData(com.integrallis.memory.api.model.WorkingMemory.hiddenKey(hidden), "true")
              .stage(selected)
              .stage(kept));
      var before = sessions.get(scope, AT).orElseThrow();
      var entry = begun("request", Set.of("selected"));
      assertThat(store.erasureLedger().entries()).isEmpty();
      assertThat(sessions.eraseRestored(entry)).isEqualTo(1);
      var after = sessions.get(scope, AT).orElseThrow();
      assertThat(after.staged()).containsExactly(kept);
      assertThat(after.messages()).isEqualTo(before.messages());
      assertThat(after.data()).isEqualTo(before.data());
      assertThat(after.contextMessages()).isEmpty();
      assertThat(sessions.eraseRestored(entry)).isZero();
    }
  }

  @Test
  void aSourceRemovedDuringTheGraphReadIsStillCoveredByItsDurableCopyIdentity() {
    var raw = new InMemoryDocumentStore();
    var interleave = new java.util.concurrent.atomic.AtomicReference<Runnable>();
    var documents =
        (com.integrallis.memory.api.store.DocumentStore)
            java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {com.integrallis.memory.api.store.DocumentStore.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("keysWithPrefix")) {
                    var action = interleave.getAndSet(null);
                    if (action != null) action.run();
                  }
                  try {
                    return method.invoke(raw, args);
                  } catch (java.lang.reflect.InvocationTargetException failure) {
                    throw failure.getCause();
                  }
                });
    try (var store = new MemoryStore(documents, new BruteForceVectorIndex(2))) {
      store.remember(record("root", "dana"), new float[] {1, 0});
      store.remember(
          record("bridge", "tom").withMetadata("derivedFrom", "root"), new float[] {0, 1});
      var bridgeKey =
          raw.keysWithPrefix("memory:").stream()
              .filter(k -> k.endsWith("bridge"))
              .findFirst()
              .orElseThrow();
      var backup = raw.get(bridgeKey).orElseThrow();
      raw.delete(bridgeKey);
      var erasure = store.eraseRecords(SHARED, "dana", Optional.empty(), "request", AT, "privacy");
      store.completeErasure(erasure);
      raw.put(bridgeKey, backup);
      // Reproduce the reader/purger interleaving exactly, without relying on scheduling sleeps.
      interleave.set(() -> store.eraseRestored(erasure));
      var erased =
          store.selectedCopyIds(
              SHARED,
              java.util.List.of(record("leaf", "tom").withMetadata("derivedFrom", "bridge")));
      assertThat(raw.get(bridgeKey)).isEmpty();
      assertThat(erased).contains("root", "bridge", "leaf");
    }
  }

  @Test
  void selectedIdsCannotBeReusedOrCitedAfterPurgeButOtherSegmentsCanUseThem() {
    var vectors = new BruteForceVectorIndex(2);
    try (var store = new MemoryStore(new InMemoryDocumentStore(), vectors)) {
      var selected = record("same-id", "dana");
      store.remember(selected, new float[] {1, 0});
      var cert = store.eraseRecords(SHARED, "dana", Optional.empty(), "request", AT, "privacy");
      store.completeErasure(cert);
      store.purgeErasedBytes();
      assertThat(store.erasureEpoch(SHARED)).isZero();
      assertThatThrownBy(() -> store.remember(selected, new float[] {1, 0}))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("erased");
      assertThatThrownBy(
              () ->
                  store.remember(
                      record("derived", "tom").withMetadata("derivedFrom", "same-id"),
                      new float[] {1, 0}))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("erased");
      assertThat(store.records(SHARED)).isEmpty();
      assertThat(vectors.size()).isZero();
      var outside =
          MemoryRecord.create(
              "same-id",
              MemoryScope.of("elsewhere", "channel"),
              MemoryType.SEMANTIC,
              "kept elsewhere",
              Map.of("author", "dana"),
              AT);
      store.remember(outside, new float[] {0, 1});
      store.remember(record("fresh", "dana"), new float[] {1, 0});
      var retry =
          store.eraseRecords(
              SHARED, "dana", Optional.empty(), "request", AT.plusSeconds(5), "privacy");
      assertThat(retry.selection().orElseThrow().recordIds()).containsExactly("same-id");
      assertThat(store.records(SHARED)).extracting(MemoryRecord::id).containsExactly("fresh");
      assertThat(store.get(outside.scope(), outside.id())).contains(outside);
    }
  }

  @Test
  void standaloneErasureRefusesExactSourceTurnsBeforeMutation() {
    var vectors = new BruteForceVectorIndex(2);
    try (var store = new MemoryStore(new InMemoryDocumentStore(), vectors)) {
      var selected =
          MemoryRecord.create(
              "selected",
              SHARED.withSession("thread"),
              MemoryType.SEMANTIC,
              "private source",
              Map.of(
                  "author",
                  "dana",
                  WorkingMemorySessions.SOURCE_TURNS,
                  "turn",
                  WorkingMemorySessions.SOURCE_SESSION,
                  "incarnation"),
              AT);
      store.remember(selected, new float[] {1, 0});
      assertThatThrownBy(
              () -> store.eraseRecords(SHARED, "dana", Optional.empty(), "request", AT, "privacy"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("coordinated session erasure");
      assertThat(store.records(SHARED)).containsExactly(selected);
      assertThat(vectors.size()).isEqualTo(1);
      assertThat(store.erasureLedger().entries()).isEmpty();
    }
  }

  @Test
  void derivedClosureIsFrozenSeparatelyFromTheAuthorSelection() {
    try (var store = new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(2))) {
      store.remember(record("source", "dana"), new float[] {1, 0});
      store.remember(record("kept", "tom"), new float[] {0, 1});
      store.remember(
          record("derived", "tom").withMetadata("derivedFrom", "source"), new float[] {0, 1});
      store.remember(
          record("leaf", "tom").withMetadata("derivedFrom", "derived"), new float[] {0, 1});
      var preview =
          store.selectForErasure(
              SHARED,
              "dana",
              Optional.empty(),
              Set.of(),
              Set.of(),
              WorkingMemorySessions.Replies.none());
      assertThat(preview.recordIds()).containsExactly("source");
      assertThat(preview.copyIds()).containsExactlyInAnyOrder("derived", "leaf");
      assertThat(store.records(SHARED)).hasSize(4);
      var result = store.eraseRecords(SHARED, "dana", Optional.empty(), "request", AT, "privacy");
      assertThat(result.selection().orElseThrow().allRecordIds())
          .containsExactlyInAnyOrder("source", "derived", "leaf");
      assertThat(store.records(SHARED)).extracting(MemoryRecord::id).containsExactly("kept");
      assertThat(store.erasureEpoch(SHARED)).isZero();
      assertThatThrownBy(
              () ->
                  store.remember(
                      record("restored", "tom").withMetadata("derivedFrom", "leaf"),
                      new float[] {1, 0}))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void aJournalThatCannotRedactTheDerivedCopiesRefusesBeforeMutation() {
    try (var store = new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(2))) {
      store.remember(record("root", "dana"), new float[] {1, 0});
      store.remember(record("copy", "tom").withMetadata("derivedFrom", "root"), new float[] {0, 1});
      store.admissionJournal(
          new com.integrallis.memory.api.admission.AdmissionJournal() {
            public void record(Entry entry) {}

            public boolean canRedact() {
              return true;
            }

            public OptionalInt redactBelow(String segment, long epoch) {
              return OptionalInt.of(0);
            }

            public boolean canRedactRecords(String segment, Set<String> ids) {
              return !ids.contains("copy");
            }
          });
      assertThatThrownBy(
              () -> store.eraseRecords(SHARED, "dana", Optional.empty(), "request", AT, "privacy"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("journal");
      assertThat(store.records(SHARED))
          .extracting(MemoryRecord::id)
          .containsExactlyInAnyOrder("root", "copy");
      assertThat(store.erasureLedger().entries()).isEmpty();
    }
  }

  @Test
  void crashAfterDocumentDeleteStillDeletesOrphanedIndexPayload() {
    var documents = new InMemoryDocumentStore();
    var vectors = new BruteForceVectorIndex(2);
    try (var store = new MemoryStore(documents, vectors)) {
      store.remember(record("selected", "dana"), new float[] {1, 0});
      store.remember(record("kept", "tom"), new float[] {0, 1});
      var entry = begun("interrupted", Set.of("selected"));
      var ledger = ErasureLedger.inMemory();
      ledger.record(entry);
      // A crash between document deletion and vector deletion leaves the old vector payload.
      documents.keysWithPrefix("").stream()
          .filter(k -> k.endsWith("selected"))
          .forEach(documents::delete);
      store.erasureLedger(ledger);
      store.eraseRestored(entry);
      assertThat(store.records(SHARED)).extracting(MemoryRecord::id).containsExactly("kept");
      assertThat(vectors.size()).isEqualTo(1);
    }
  }

  @Test
  void retryOfBegunSelectionMustFinishDeletionAndNeverPromoteAnotherSelection() {
    var documents = new InMemoryDocumentStore();
    var vectors = new BruteForceVectorIndex(2);
    try (var store = new MemoryStore(documents, vectors)) {
      store.remember(record("selected", "dana"), new float[] {1, 0});
      var first = begun("first", Set.of("selected"));
      var second = begun("second", Set.of("unrelated"));
      var ledger = ErasureLedger.inMemory();
      ledger.record(first);
      ledger.record(second);
      store.erasureLedger(ledger);
      var retried =
          store.eraseRecords(
              SHARED, "dana", Optional.empty(), "first", AT.plusSeconds(5), "privacy");
      store.completeErasure(retried);
      assertThat(vectors.size()).isZero();
      assertThat(ledger.find("acme", "second").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.BEGUN);
      assertThat(
              MemoryStore.pendingFrom(retried.purged(AT.plusSeconds(10)), AT.plusSeconds(60))
                  .selection())
          .isEqualTo(first.selection());
      assertThatThrownBy(() -> store.beginErasure(SHARED, "first", AT, "privacy"))
          .isInstanceOf(MemoryStore.DuplicateErasureRequestException.class);
    }
  }

  @Test
  void retryCommitsADeletionEvenWhenTheFirstAttemptAlreadyRemovedEveryLiveKey() {
    var delegate = new BruteForceVectorIndex(2);
    var failCommit = new java.util.concurrent.atomic.AtomicBoolean();
    var publishedContainsSelected = new java.util.concurrent.atomic.AtomicBoolean();
    var index =
        (com.integrallis.memory.api.store.VectorIndex)
            java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {com.integrallis.memory.api.store.VectorIndex.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("commit")) {
                    if (failCommit.getAndSet(false)) {
                      throw new IllegalStateException("injected index commit failure");
                    }
                    publishedContainsSelected.set(delegate.contains(SHARED, "selected"));
                  }
                  try {
                    return method.invoke(delegate, args);
                  } catch (java.lang.reflect.InvocationTargetException failed) {
                    throw failed.getCause();
                  }
                });
    try (var store = new MemoryStore(new InMemoryDocumentStore(), index)) {
      store.remember(record("selected", "dana"), new float[] {1, 0});
      assertThat(publishedContainsSelected).isTrue();
      failCommit.set(true);
      assertThatThrownBy(
              () -> store.eraseRecords(SHARED, "dana", Optional.empty(), "request", AT, "privacy"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("injected index commit failure");
      assertThat(store.records(SHARED)).isEmpty();
      assertThat(delegate.contains(SHARED, "selected")).isFalse();
      assertThat(publishedContainsSelected)
          .as("failed commit retains the old published payload")
          .isTrue();
      var entry = store.erasureLedger().find("acme", "request").orElseThrow();
      assertThat(entry.purgeStatus()).isEqualTo(PurgeStatus.BEGUN);
      store.eraseRestored(entry);
      assertThat(publishedContainsSelected)
          .as("recovery must commit even when delete returns false")
          .isFalse();
    }
  }
}
