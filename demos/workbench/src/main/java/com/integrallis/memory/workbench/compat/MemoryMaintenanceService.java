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
import java.util.ArrayList;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

/** The reference maintenance surface, over the library's real lifecycle engine. */
@Service
public class MemoryMaintenanceService {

  private final MemoryRig rig;

  public MemoryMaintenanceService(MemoryRig rig) {
    this.rig = rig;
  }

  public Flux<MaintenanceStats> runFullMaintenance() {
    return Flux.defer(
        () -> {
          var byType = rig.maintain();
          var stats = new ArrayList<MaintenanceStats>();
          byType.forEach(
              (typeId, outcome) ->
                  stats.add(
                      new MaintenanceStats(
                          typeId,
                          outcome.evicted() + outcome.belowThreshold(),
                          outcome.belowThreshold(),
                          outcome.processed())));
          return Flux.fromIterable(stats);
        });
  }
}
