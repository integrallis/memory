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
package com.integrallis.memory.core;

import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.core.codec.WorkingMemoryCodec;

/** Engine-owned creation boundary for opaque task status, outside caller-controlled data. */
record SettledSessionState(long generation, WorkingMemory memory) {
  private static final String PREFIX = "!settled:";

  static String encode(long generation, WorkingMemory memory) {
    if (generation < 0) throw new IllegalArgumentException("negative selected-erasure generation");
    return PREFIX + generation + "!" + WorkingMemoryCodec.encode(memory);
  }

  static SettledSessionState decode(String value) {
    if (!value.startsWith(PREFIX))
      return new SettledSessionState(0, WorkingMemoryCodec.decode(value));
    var end = value.indexOf('!', PREFIX.length());
    if (end < 0) throw new IllegalArgumentException("incomplete settled-state envelope");
    var declared = value.substring(PREFIX.length(), end);
    var generation = Long.parseLong(declared);
    if (generation < 0 || !Long.toString(generation).equals(declared))
      throw new IllegalArgumentException("invalid settled-state generation");
    return new SettledSessionState(generation, WorkingMemoryCodec.decode(value.substring(end + 1)));
  }
}
