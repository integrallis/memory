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
package com.integrallis.memory.core.temporal;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Default Unicode case folding, including expansions that Java lowercasing does not perform. */
final class UnicodeCaseFold {
  private static final Map<Integer, String> MAPPING = load();

  private UnicodeCaseFold() {}

  static String fold(String input) {
    var result = new StringBuilder();
    input
        .codePoints()
        .forEach(
            cp -> {
              String replacement = MAPPING.get(cp);
              if (replacement == null) {
                result.appendCodePoint(cp);
              } else {
                result.append(replacement);
              }
            });
    return result.toString();
  }

  private static Map<Integer, String> load() {
    var stream = UnicodeCaseFold.class.getResourceAsStream("casefold.txt");
    if (stream == null) {
      throw new IllegalStateException("Missing pinned Unicode case-fold mapping");
    }
    try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
      var result = new HashMap<Integer, String>();
      for (String line = reader.readLine(); line != null; line = reader.readLine()) {
        if (line.isBlank() || line.startsWith("#")) {
          continue;
        }
        var parts = line.split(";", -1);
        var replacement = new StringBuilder();
        for (String cp : parts[1].split(",")) {
          replacement.appendCodePoint(Integer.parseInt(cp, 16));
        }
        result.put(Integer.parseInt(parts[0], 16), replacement.toString());
      }
      return Map.copyOf(result);
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }
}
