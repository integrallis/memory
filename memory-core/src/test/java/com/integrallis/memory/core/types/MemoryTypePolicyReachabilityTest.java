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
package com.integrallis.memory.core.types;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.types.MemoryTypePolicy;
import com.integrallis.memory.api.types.VerticalTypes;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * #612 item 3: {@link MemoryTypePolicy} says only knobs that are applied appear in it. A knob no
 * declaration can set is one nothing reads from configuration, and {@code conflictBearing} was such
 * a knob beside {@code supersede-types}. Every component of the record must therefore be settable
 * through the vertical-type grammar, and reported by {@link MemoryTypePolicy#overrides()} once set.
 */
class MemoryTypePolicyReachabilityTest {

  @Test
  void everyPolicyComponentIsSettableFromADeclarationAndReported() {
    for (var component : MemoryTypePolicy.class.getRecordComponents()) {
      var name = component.getName();
      var generic = component.getGenericType().getTypeName();
      var value = generic.contains("Boolean") ? "true" : "5";
      var specs =
          VerticalTypes.parse(
              List.of("probe\tProbe\tnone\tnever\t" + name + "=" + value), "reachability");
      assertThat(specs.getFirst().policy().overrides())
          .as("policy component %s", name)
          .containsEntry(name, value);
    }
  }
}
