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
import com.integrallis.memory.workbench.MemoryRig;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Service;

/** The reference type registry, over this library's built-in memory types. */
@Service
public class MemoryTypeRegistry {

  private final Map<String, MemoryTypeModule> modules = new LinkedHashMap<>();

  public MemoryTypeRegistry(MemoryRig rig) {
    for (var type : MemoryType.values()) {
      modules.put(
          type.id(),
          new MemoryTypeModule(
              rig,
              type.id(),
              type.name().charAt(0) + type.name().substring(1).toLowerCase(Locale.ROOT),
              type.id() + " memory"));
    }
  }

  public MemoryTypeModule getRequired(String typeId) {
    var module = modules.get(typeId);
    if (module == null) {
      throw new IllegalArgumentException("Unknown memory type: " + typeId);
    }
    return module;
  }

  public List<MemoryTypeModule> getAll() {
    return new ArrayList<>(modules.values());
  }
}
