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

import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** How a command writes its document: {@code -o human|json|ndjson|yaml}. */
public enum OutputFormat {
  /** Text for a person; not a contract, and free to change. */
  HUMAN,
  /** One JSON document, versioned by its {@code "v"} field. */
  JSON,
  /** One JSON document per line: one per item for a list, else the whole document on one line. */
  NDJSON,
  /** The JSON document, as YAML. */
  YAML;

  /** The name given on the command line. */
  public String label() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** Whether this format is for programs rather than people. */
  public boolean machineReadable() {
    return this != HUMAN;
  }

  /** Every label, in declaration order. */
  public static List<String> labels() {
    return Arrays.stream(values()).map(OutputFormat::label).toList();
  }

  /**
   * The format a label names, in any case.
   *
   * @param label the label
   * @return the format
   * @throws CliException a usage error naming the accepted labels
   */
  public static OutputFormat parse(String label) {
    for (var format : values()) {
      if (format.label().equalsIgnoreCase(label.strip())) {
        return format;
      }
    }
    throw CliException.usage(
        "unknown output format '" + label.strip() + "'; expected one of " + labels());
  }

  /** The labels as picocli completion candidates. */
  static final class Candidates implements Iterable<String> {
    @Override
    public Iterator<String> iterator() {
      return labels().iterator();
    }
  }
}
