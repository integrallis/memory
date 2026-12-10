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
package com.integrallis.memory.mcp;

/**
 * Caller text as it may appear in a server's log (#705, #702): every control character and the
 * Unicode line and paragraph separators written as an escape ({@code \n}, {@code \r}, {@code \t},
 * or {@code \}{@code uXXXX}), so a request id, a tool name or an exception message built from a
 * body cannot start a line of its own and pass for the server's.
 */
public final class LogText {

  private LogText() {}

  /** {@code value}'s text with its line-breaking characters escaped; {@code null} as "null". */
  public static String escaped(Object value) {
    var text = String.valueOf(value);
    StringBuilder out = null;
    for (var i = 0; i < text.length(); i++) {
      var c = text.charAt(i);
      if (!Character.isISOControl(c) && c != ' ' && c != ' ') {
        if (out != null) {
          out.append(c);
        }
        continue;
      }
      if (out == null) {
        out = new StringBuilder(text.length() + 16).append(text, 0, i);
      }
      switch (c) {
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> out.append(String.format("\\u%04x", (int) c));
      }
    }
    return out == null ? text : out.toString();
  }
}
