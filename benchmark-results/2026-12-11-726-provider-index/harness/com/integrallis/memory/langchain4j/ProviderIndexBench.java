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
package com.integrallis.memory.langchain4j;

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/** The re-index portion of one sweep, without the one-second sweep throttle masking its cost. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class ProviderIndexBench {
  @Param({"128", "512", "2048"}) public int count;
  private MemoryStore engine;
  private WorkingMemorySessions sessions;
  private MemoryChatMemoryProvider[] providers;
  private MemoryScope[] scopes;
  private MemoryMessage[] turns;
  private UUID[] ids;

  @Setup(Level.Trial)
  public void setup() {
    var now = Instant.parse("2026-03-01T00:00:00Z");
    engine = new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(8),
        new Bm25TextIndex(), RetrievalSettings.defaults());
    sessions = new WorkingMemorySessions(new InMemoryDocumentStore(), engine);
    providers = new MemoryChatMemoryProvider[count];
    scopes = new MemoryScope[count];
    turns = new MemoryMessage[count];
    ids = new UUID[count];
    for (int i = 0; i < count; i++) {
      var provider = MemoryChatMemoryProvider.builder().sessions(sessions)
          .conversationScoped("bench", "reader").clock(Clock.fixed(now, ZoneOffset.UTC))
          .executor(Runnable::run).build();
      providers[i] = provider;
      scopes[i] = MemoryScope.of("bench", "reader").withSession("s" + i);
      turns[i] = MemoryMessage.user("pending " + i, now);
      ids[i] = new UUID(0, i + 1);
      provider.turns().started(scopes[i], ids[i], turns[i].content(), true);
      if (provider.turns().claimQuestion(scopes[i], turns[i]).isEmpty()) throw new AssertionError("claim");
      SessionProviders.hold(provider, scopes[i]);
    }
    verifyPending();
  }

  private void verifyPending() {
    if (SessionProviders.busy(sessions) != count) throw new AssertionError("busy providers");
    for (int i = 0; i < count; i++) {
      if (!providers[i].turns().isPending(scopes[i], turns[i])) throw new AssertionError("lost turn");
    }
  }

  @Benchmark
  public int reindexAll() {
    for (var provider : providers) SessionProviders.reindex(provider);
    return SessionProviders.busy(sessions);
  }

  @TearDown(Level.Trial)
  public void close() {
    verifyPending();
    for (int i = 0; i < count; i++) {
      providers[i].turns().finished(providers[i].turns().settle(ids[i]));
      SessionProviders.reindex(providers[i]);
    }
    if (SessionProviders.busy(sessions) != 0) throw new AssertionError("idle provider retained");
    engine.close();
  }

  /** Identical correctness oracle output must precede timing for both runtime arms. */
  public static void main(String[] args) {
    for (int size : new int[] {128, 512, 2048}) {
      var fixture = new ProviderIndexBench();
      fixture.count = size;
      fixture.setup();
      if (fixture.reindexAll() != size) throw new AssertionError("reindex");
      fixture.close();
      System.out.println("providers=" + size + " pending=" + size + " idle-retained=0");
    }
  }
}
