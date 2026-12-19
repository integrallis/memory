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
package com.integrallis.memory.cli;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Bounded, session-local completion hints from successful memory command results only. */
final class ShellMemoryIds {
  static final int LIMIT = 256;
  private final LinkedHashSet<String> ids = new LinkedHashSet<>();

  void observe(CliDocument document) {
    var fields = document.asMap();
    switch (document.kind()) {
      case "memory" -> remember(fields);
      case "remembered", "updated", "retracted" -> remember(fields.get("memory"));
      case "memories", "recall", "history", "blame" -> {
        if (fields.get("items") instanceof List<?> items) {
          items.forEach(this::remember);
        }
      }
      case "forgotten" -> ids.clear();
      default -> {
        /* Profile, task and arbitrary result ids are not memory ids. */
      }
    }
  }

  private void remember(Object value) {
    if (value instanceof Map<?, ?> fields
        && fields.get("id") instanceof String id
        && !id.isBlank()
        && id.length() <= 256
        && id.codePoints().noneMatch(ShellMemoryIds::unsafe)) {
      ids.remove(id);
      ids.add(id);
      if (ids.size() > LIMIT) {
        ids.removeFirst();
      }
    }
  }

  static boolean unsafe(int codePoint) {
    return Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT;
  }

  List<String> values() {
    return List.copyOf(ids);
  }
}
