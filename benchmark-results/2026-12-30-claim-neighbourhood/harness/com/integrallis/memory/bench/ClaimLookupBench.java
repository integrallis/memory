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
package com.integrallis.memory.bench;

import com.integrallis.memory.api.model.*;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.graph.ClaimGraph;
import com.integrallis.memory.core.graph.InMemoryClaimIndex;
import com.integrallis.memory.store.embedded.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class ClaimLookupBench {
  @Param({"100", "1000", "10000"}) public int count;
  @Param({"full", "indexed"}) public String route;
  private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
  private static final MemoryScope SCOPE = MemoryScope.of("bench", "team");
  private static final String QUERY = "anchor connects";
  private MemoryStore store;
  private InMemoryClaimIndex index;

  @Setup(Level.Trial)
  public void setup() {
    store = new MemoryStore(new InMemoryDocumentStore(), new BruteForceVectorIndex(1), null,
        RetrievalSettings.defaults().semanticOnly());
    index = new InMemoryClaimIndex();
    String[][] edges = {{"anchor", "left"}, {"left", "answer-left"}, {"anchor", "right"},
        {"right", "answer-right"}, {"answer-left", "terminal"}, {"answer-right", "terminal"}};
    for (int i = 0; i < count; i++) {
      String id = String.format(Locale.ROOT, "%05d", i);
      var record = MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, "claim " + id,
          Map.of("subject", i < edges.length ? edges[i][0] : "unrelated-" + id,
              "predicate", i < edges.length ? "connects" : "unrelated-relation",
              "object", i < edges.length ? edges[i][1] : "elsewhere-" + id), NOW);
      store.remember(record, new float[] {1});
      index.index(record);
    }
    if (!paths("full").equals(paths("indexed"))) throw new AssertionError("walk parity");
  }

  private List<String> paths(String selected) {
    ClaimGraph graph;
    List<String> seeds;
    int depth;
    if (selected.equals("full")) {
      graph = ClaimGraph.assemble(store, SCOPE, NOW, r -> true);
      seeds = graph.seedsIn(QUERY, 4);
      depth = graph.depthFor(QUERY, 3);
    } else {
      var view = ClaimGraph.neighbourhood(store, index, SCOPE, QUERY, List.of(), NOW, 3, r -> true);
      graph = view.graph(); seeds = view.seeds(); depth = view.depth();
    }
    var paths = new ArrayList<String>();
    for (String seed : seeds) for (var path : graph.walk(seed, depth))
      paths.add(seed + ":" + path.evidence().stream().map(MemoryRecord::id).toList());
    return paths;
  }

  @Benchmark
  public int prepareAndWalk() { return paths(route).hashCode(); }

  @TearDown(Level.Trial)
  public void close() { store.close(); }

  public static void main(String[] args) {
    for (int size : new int[] {100, 1000, 10000}) {
      var fixture = new ClaimLookupBench(); fixture.count = size; fixture.setup();
      System.out.println(size + " " + fixture.paths("full") + " " + fixture.paths("indexed"));
      fixture.close();
    }
  }
}
