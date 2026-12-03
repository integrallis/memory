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
package com.integrallis.memory.server;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Test bodies for POST /api/v1/memories carry a write authority (#22), which the server requires.
 * Tests that are not about authority write as the agent; {@code WriteAuthorityHttpTest} is where a
 * missing or unknown authority, and a policy refusal, are asserted.
 */
final class Authored {

  private Authored() {}

  /**
   * The body unchanged unless it is a memory body (text and memoryType) without an authority; then
   * AGENT is added. A search body naming a memoryType is left alone: search takes no authority and
   * refuses a field it does not take (#471).
   */
  static Object body(Object body) {
    if (body instanceof Map<?, ?> map
        && map.containsKey("memoryType")
        && map.containsKey("text")
        && !map.containsKey("authority")) {
      var copy = new LinkedHashMap<Object, Object>(map);
      copy.put("authority", "AGENT");
      return copy;
    }
    return body;
  }
}
