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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.erasure.ErasureLedger;
import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RestoredErasureCopiesTest {
  private static final Instant AT = Instant.parse("2026-12-29T00:00:00Z");
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "channel");
  private static final Principal OPERATOR = Principal.user("channel", "acme");
  private static final Embedder EMBEDDER =
      new Embedder() {
        public int dimension() {
          return 2;
        }

        public float[] embed(String text) {
          return new float[] {1, 0};
        }
      };

  private static Memory.Builder builder() {
    return Memory.builder()
        .embedder(EMBEDDER)
        .clock(Clock.fixed(AT, ZoneOffset.UTC))
        .purgeScheduling(false);
  }

  private static MemoryRecord record(String id, String source, String text) {
    return MemoryRecord.create(
        id,
        SCOPE,
        MemoryType.SEMANTIC,
        text,
        source.isEmpty() ? Map.of("author", "dana") : Map.of("derivedFrom", source),
        AT);
  }

  private static void seed(Memory memory) {
    memory.engine().remember(record("root", "", "private-root-canary"), new float[] {1, 0});
    memory
        .sessions()
        .save(
            WorkingMemory.create(SCOPE.withSession("a-leaf"), AT)
                .stage(record("leaf", "bridge", "private-leaf-canary"))
                .stage(record("kept", "external", "retained-candidate")));
    memory
        .sessions()
        .save(
            WorkingMemory.create(SCOPE.withSession("z-bridge"), AT)
                .stage(record("bridge", "root,leaf", "private-bridge-canary")));
  }

  private static void erase(Memory memory) {
    memory.sessions().delete(SCOPE.withSession("a-leaf"), AT);
    memory.sessions().delete(SCOPE.withSession("z-bridge"), AT);
    memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "erase");
    memory.purgePending();
  }

  private static Map<String, String> snapshot(InMemoryDocumentStore documents) {
    var out = new TreeMap<String, String>();
    documents.keysWithPrefix("").forEach(key -> out.put(key, documents.get(key).orElseThrow()));
    return out;
  }

  @ParameterizedTest
  @ValueSource(strings = {"read", "append", "clear", "resume", "purge"})
  void cyclesAndCrossSessionCopiesCannotOutliveTheirProvenance(String operation) {
    var documents = new InMemoryDocumentStore();
    try (var memory = builder().sessionStore(documents).build()) {
      seed(memory);
      var backup = snapshot(documents);
      erase(memory);
      backup.forEach(documents::put);
      switch (operation) {
        case "read" -> {}
        case "append" ->
            memory.append(
                OPERATOR,
                SCOPE.withSession("z-bridge"),
                MemoryMessage.user("retained-turn", AT.plusSeconds(1)));
        case "clear" -> memory.sessions().delete(SCOPE.withSession("z-bridge"), AT);
        case "resume" -> memory.erasurePurge().resume();
        case "purge" -> {
          memory.erasurePurge().resume();
          memory.purgePending();
        }
        default -> throw new AssertionError(operation);
      }
      assertThat(memory.sessions().get(SCOPE.withSession("a-leaf"), AT).orElseThrow().staged())
          .extracting(MemoryRecord::id)
          .containsExactly("kept");
      if (!operation.equals("read")) {
        var selection =
            memory.erasureStatus("acme", "erase").orElseThrow().selection().orElseThrow();
        assertThat(selection.recordIds()).containsExactly("root");
        assertThat(selection.copyIds()).containsExactlyInAnyOrder("bridge", "leaf");
      }
      if (operation.equals("read")) {
        assertThat(snapshot(documents)).isEqualTo(backup);
      }
    }
  }

  @Test
  void copyTombstonesSurviveRestartAndASecondBackupWithOnlyTheLeaf(@TempDir Path directory)
      throws Exception {
    var sessions = new InMemoryDocumentStore();
    Map<String, String> backup;
    try (var memory = builder().persistentIn(directory).sessionStore(sessions).build()) {
      seed(memory);
      backup = snapshot(sessions);
      erase(memory);
      backup.forEach(sessions::put);
      memory.erasurePurge().resume();
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "erase").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
    }
    var leafOnly = new InMemoryDocumentStore();
    backup.forEach(
        (key, value) -> {
          if (key.endsWith("a-leaf")) leafOnly.put(key, value);
        });
    assertThat(snapshot(leafOnly)).hasSize(1);
    try (var memory = builder().persistentIn(directory).sessionStore(leafOnly).build()) {
      memory.purgePending();
      assertThat(memory.sessions().get(SCOPE.withSession("a-leaf"), AT).orElseThrow().staged())
          .extracting(MemoryRecord::id)
          .containsExactly("kept");
      assertThat(snapshot(leafOnly).values())
          .noneMatch(value -> value.contains("private-leaf-canary"));
      var session = SCOPE.withSession("fresh");
      memory.append(OPERATOR, session, MemoryMessage.user("new conversation", AT));
      assertThatThrownBy(
              () ->
                  memory
                      .sessions()
                      .stage(
                          session,
                          record("new-copy", "leaf", "private-late-canary"),
                          AT,
                          java.util.Map.of()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("erased");
      memory.engine().remember(record("new-dana", "", "new author record"), new float[] {1, 0});
      var other = MemoryScope.of("elsewhere", "channel").withSession("a-leaf");
      memory
          .sessions()
          .save(
              WorkingMemory.create(other, AT)
                  .stage(
                      MemoryRecord.create(
                          "leaf",
                          other.segment(),
                          MemoryType.SEMANTIC,
                          "unrelated tenant",
                          Map.of(),
                          AT)));
      assertThat(memory.sessions().get(other, AT).orElseThrow().staged()).hasSize(1);
    }
    assertThat(Files.readString(directory.resolve("erasures.log")))
        .doesNotContain("private-root-canary", "private-bridge-canary", "private-leaf-canary");
  }

  @Test
  void diskCompactionRemovesEveryCopyAndKeepsTheFrozenRequest(@TempDir Path directory)
      throws Exception {
    try (var memory = builder().persistentIn(directory).build()) {
      seed(memory);
    }
    var backup = Files.readAllBytes(directory.resolve("sessions.log"));
    try (var memory = builder().persistentIn(directory).build()) {
      erase(memory);
    }
    Files.write(directory.resolve("sessions.log"), backup);
    try (var memory = builder().persistentIn(directory).build()) {
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "erase").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
      var retried = memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "erase");
      assertThat(retried.selection().orElseThrow().recordIds()).containsExactly("root");
      assertThat(retried.selection().orElseThrow().copyIds())
          .containsExactlyInAnyOrder("bridge", "leaf");
    }
    assertThat(Files.readString(directory.resolve("sessions.log")))
        .doesNotContain("private-leaf-canary", "private-bridge-canary")
        .contains("retained-candidate");
  }

  @ParameterizedTest
  @ValueSource(strings = {"late-copy", "root"})
  void aCopyDiscoveredAtTheFinalLedgerWriteCannotReturnAPurgedCertificate(String restoredId) {
    var insert = new AtomicBoolean(true);
    var delegate = ErasureLedger.inMemory();
    var ledger =
        new ErasureLedger() {
          public void record(ErasureCertificate entry) {
            if (entry.purgeStatus() == PurgeStatus.PURGED && insert.compareAndSet(true, false)) {
              delegate.observeCopies(
                  entry.segment().tenantId(), entry.requestId(), java.util.Set.of(restoredId));
            }
            delegate.record(entry);
          }

          public List<ErasureCertificate> entries() {
            return delegate.entries();
          }

          public void close() {
            delegate.close();
          }
        };
    try (var memory = builder().erasureLedger(ledger).build()) {
      memory.engine().remember(record("root", "", "private-root-canary"), new float[] {1, 0});
      memory.eraseRecords(OPERATOR, SCOPE, "dana", Optional.empty(), "erase");
      assertThat(memory.purgePending()).isEmpty();
      assertThat(memory.erasureStatus("acme", "erase").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      assertThat(memory.purgePending())
          .singleElement()
          .extracting(ErasureCertificate::purgeStatus)
          .isEqualTo(PurgeStatus.PURGED);
    }
  }

  @Test
  void failedLedgerWriteKeepsTheProvenanceAndCannotCertifyPurged() {
    var failed = new AtomicBoolean();
    var delegate = ErasureLedger.inMemory();
    var ledger =
        new ErasureLedger() {
          public void record(ErasureCertificate entry) {
            if (failed.get() && entry.selection().map(s -> !s.copyIds().isEmpty()).orElse(false)) {
              throw new IllegalStateException("injected copy-ledger failure");
            }
            delegate.record(entry);
          }

          public List<ErasureCertificate> entries() {
            return delegate.entries();
          }

          public void close() {
            delegate.close();
          }
        };
    var sessions = new InMemoryDocumentStore();
    try (var memory = builder().sessionStore(sessions).erasureLedger(ledger).build()) {
      seed(memory);
      var backup = snapshot(sessions);
      erase(memory);
      backup.forEach(sessions::put);
      failed.set(true);
      memory.erasurePurge().resume();
      assertThatThrownBy(memory::purgePending).isInstanceOf(IllegalStateException.class);
      assertThat(snapshot(sessions)).isEqualTo(backup);
      assertThat(memory.erasureStatus("acme", "erase").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PENDING);
      failed.set(false);
      memory.purgePending();
      memory.purgePending();
      assertThat(memory.erasureStatus("acme", "erase").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
      assertThat(snapshot(sessions).values())
          .noneMatch(value -> value.contains("private-leaf-canary"));
    }
  }
}
