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

import com.integrallis.memory.api.model.MemoryType;
import java.util.ArrayList;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

/**
 * The reference maintenance surface. TTL/decay lifecycles land with the type-spec work (plan §6.8);
 * until then maintenance truthfully processes nothing rather than inventing numbers.
 */
@Service
public class MemoryMaintenanceService {

  public Flux<MaintenanceStats> runFullMaintenance() {
    var stats = new ArrayList<MaintenanceStats>();
    for (var type : MemoryType.values()) {
      stats.add(new MaintenanceStats(type.id()));
    }
    return Flux.fromIterable(stats);
  }
}
