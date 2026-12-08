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
package com.integrallis.memory.core.graph;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryScope;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The segment lock every trunk re-derivation and rebuild holds (#656 item 2): one entry per segment
 * only while some thread holds or waits for it, so the map cannot grow with every segment a process
 * ever touched, and mutual exclusion holds while entries come and go.
 */
class SegmentLockTest {

  private static MemoryScope segment(String tenant, int i) {
    return MemoryScope.of(tenant, "user-" + i);
  }

  private static long entriesOf(String tenant) {
    return ClaimTrunk.lockedSegments().stream().filter(key -> key.startsWith(tenant)).count();
  }

  @Test
  void aSegmentsEntryIsRemovedOnceNoThreadHoldsOrWaitsForIt() {
    var tenant = "locks-released";
    for (var i = 0; i < 1_000; i++) {
      var scope = segment(tenant, i);
      ClaimTrunk.underSegmentLock(
          scope,
          () -> {
            assertThat(entriesOf(tenant)).as("held while inside").isEqualTo(1);
            // Reentrant: a re-derivation inside a rebuild takes the same lock again.
            return ClaimTrunk.underSegmentLock(scope, () -> entriesOf(tenant));
          });
    }
    assertThat(entriesOf(tenant)).as("no entry left after 1,000 segments").isZero();
  }

  @Test
  void aLockInUseIsNeverRemovedSoMutualExclusionHoldsWhileEntriesComeAndGo() throws Exception {
    var tenant = "locks-churn";
    var inside = new ConcurrentHashMap<Integer, AtomicInteger>();
    var worst = new AtomicInteger();
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(8);
    var done = new ArrayList<java.util.concurrent.Future<?>>();
    try {
      for (var t = 0; t < 8; t++) {
        var seed = t;
        done.add(
            pool.submit(
                () -> {
                  start.await();
                  for (var n = 0; n < 2_000; n++) {
                    var i = (seed + n) % 3;
                    ClaimTrunk.underSegmentLock(
                        segment(tenant, i),
                        () -> {
                          var now =
                              inside.computeIfAbsent(i, k -> new AtomicInteger()).incrementAndGet();
                          worst.accumulateAndGet(now, Math::max);
                          Thread.onSpinWait();
                          inside.get(i).decrementAndGet();
                          return null;
                        });
                  }
                  return null;
                }));
      }
      start.countDown();
      for (var future : done) {
        future.get(60, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(worst).as("threads inside one segment's lock at once").hasValue(1);
    assertThat(entriesOf(tenant)).isZero();
  }
}
