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
package com.integrallis.memory.workbench.compat;

import com.integrallis.memory.workbench.MemoryRig;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * The reference compaction surface. The library's compaction tier is not built yet (plan §6.7), so
 * this reports the truthful no-op rather than pretending: nothing removed, nothing merged.
 */
@Service
public class MemoryCompactionService {

  private final MemoryRig rig;

  public MemoryCompactionService(MemoryRig rig) {
    this.rig = rig;
  }

  public static final class CompactionStats {
    private final long before;

    CompactionStats(long before) {
      this.before = before;
    }

    public long getMemoriesBefore() {
      return before;
    }

    public long getMemoriesAfter() {
      return before;
    }

    public long getDuplicatesRemoved() {
      return 0;
    }

    public long getMemoriesMerged() {
      return 0;
    }

    public long getDurationMillis() {
      return 0;
    }
  }

  public Mono<CompactionStats> compactUserMemories(String userId, String namespace) {
    return Mono.fromCallable(() -> new CompactionStats(rig.countAll()));
  }
}
