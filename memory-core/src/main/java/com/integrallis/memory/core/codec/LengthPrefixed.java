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
package com.integrallis.memory.core.codec;

/**
 * The length-prefixed field format shared by the codecs in this package.
 *
 * <p>Each field is {@code <length>:<bytes>}, fields separated by a single space. Length prefixes
 * mean field content never needs escaping, and a cursor that walks them fails loudly on anything
 * malformed rather than returning partial data.
 */
final class LengthPrefixed {

  static final char SEPARATOR = ' ';
  static final char LENGTH_TERMINATOR = ':';

  private LengthPrefixed() {}

  static void append(StringBuilder out, String value) {
    if (!out.isEmpty()) {
      out.append(SEPARATOR);
    }
    out.append(value.length()).append(LENGTH_TERMINATOR).append(value);
  }

  /** Walks a length-prefixed sequence, failing loudly rather than returning partial data. */
  static final class Cursor {

    private final String text;
    private int position;

    Cursor(String text) {
      this.text = text;
    }

    String next() {
      if (position > 0) {
        expect(SEPARATOR);
      }
      var terminator = text.indexOf(LENGTH_TERMINATOR, position);
      if (terminator < 0) {
        throw malformed("missing length terminator");
      }
      int length;
      try {
        length = Integer.parseInt(text, position, terminator, 10);
      } catch (NumberFormatException e) {
        throw malformed("unparsable field length");
      }
      if (length < 0) {
        throw malformed("negative field length");
      }
      var start = terminator + 1;
      var end = start + length;
      if (end > text.length()) {
        throw malformed("field extends past the end of the input");
      }
      position = end;
      return text.substring(start, end);
    }

    boolean exhausted() {
      return position >= text.length();
    }

    private void expect(char expected) {
      if (position >= text.length() || text.charAt(position) != expected) {
        throw malformed("missing field separator");
      }
      position++;
    }

    private IllegalArgumentException malformed(String reason) {
      return new IllegalArgumentException("malformed encoded value: " + reason);
    }
  }
}
