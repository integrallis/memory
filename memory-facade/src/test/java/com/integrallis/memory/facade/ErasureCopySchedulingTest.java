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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Timeout;

class ErasureCopySchedulingTest {
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"new-copy", "known-root", "known-copy"})
  @Timeout(30)
  void discoveringCopiesWakesAnIdlePurgeScheduler(String kind) throws Exception {
    var at = Instant.parse("2026-12-29T00:00:00Z");
    var scope = MemoryScope.of("acme", "channel");
    var session = scope.withSession("restored");
    var actor = Principal.user("channel", "acme");
    var purgedCopies = new CountDownLatch(1);
    var restored = new java.util.concurrent.atomic.AtomicBoolean();
    var delegate = ErasureLedger.inMemory();
    var ledger =
        new ErasureLedger() {
          public void record(ErasureCertificate entry) {
            delegate.record(entry);
            if (entry.purgeStatus() == PurgeStatus.PURGED && restored.get())
              purgedCopies.countDown();
          }

          public List<ErasureCertificate> entries() {
            return delegate.entries();
          }

          public void close() {
            delegate.close();
          }
        };
    var embedder =
        new Embedder() {
          public int dimension() {
            return 2;
          }

          public float[] embed(String text) {
            return new float[] {1, 0};
          }
        };
    var sessions = new InMemoryDocumentStore();
    var backup = new TreeMap<String, String>();
    try (var memory =
        Memory.builder()
            .embedder(embedder)
            .sessionStore(sessions)
            .erasureLedger(ledger)
            .clock(Clock.fixed(at, ZoneOffset.UTC))
            .purgeScheduling(false)
            .build()) {
      memory
          .engine()
          .remember(
              MemoryRecord.create(
                  "root",
                  scope,
                  MemoryType.SEMANTIC,
                  "private-root-canary",
                  Map.of("author", "dana"),
                  at),
              new float[] {1, 0});
      var held = WorkingMemory.create(session, at);
      if (kind.equals("known-root")) {
        held =
            held.stage(
                MemoryRecord.create(
                    "root", scope, MemoryType.SEMANTIC, "private-root-canary", Map.of(), at));
      } else {
        held =
            held.stage(
                    MemoryRecord.create(
                        "bridge",
                        scope,
                        MemoryType.SEMANTIC,
                        "private-bridge-canary",
                        Map.of("derivedFrom", "root"),
                        at))
                .stage(
                    MemoryRecord.create(
                        "leaf",
                        scope,
                        MemoryType.SEMANTIC,
                        "private-leaf-canary",
                        Map.of("derivedFrom", "bridge"),
                        at));
      }
      memory.sessions().save(held);
      sessions.keysWithPrefix("").forEach(key -> backup.put(key, sessions.get(key).orElseThrow()));
      memory.sessions().delete(session, at);
      memory.eraseRecords(actor, scope, "dana", Optional.empty(), "request");
      memory.purgePending();
      if (kind.equals("known-copy")) {
        backup.forEach(sessions::put);
        memory.erasurePurge().resume();
        memory.purgePending();
        memory.sessions().delete(session, at);
      }
    }
    // Startup revalidates the clean, purged ledger synchronously: there is no scheduled work.
    try (var memory =
        Memory.builder()
            .embedder(embedder)
            .sessionStore(sessions)
            .erasureLedger(ledger)
            .clock(Clock.fixed(at, ZoneOffset.UTC))
            .purgeSchedule(Duration.ZERO, 1)
            .build()) {
      assertThat(memory.erasurePurge().pending()).isEmpty();
      backup.forEach(sessions::put);
      restored.set(true);
      memory.append(actor, session, MemoryMessage.user("retained conversation", at));
      assertThat(purgedCopies.await(10, TimeUnit.SECONDS))
          .as("copy discovery schedules its purge")
          .isTrue();
      assertThat(memory.erasureStatus("acme", "request").orElseThrow().purgeStatus())
          .isEqualTo(PurgeStatus.PURGED);
      assertThat(sessions.keysWithPrefix("").stream().map(key -> sessions.get(key).orElseThrow()))
          .noneMatch(value -> value.contains("private-"));
    }
  }
}
