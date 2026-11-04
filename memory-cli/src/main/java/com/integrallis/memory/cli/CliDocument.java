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

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * What a command produces, independent of how it is written: a kind, its fields in order, and for a
 * list-shaped command its items. Every machine-readable form carries {@code "v": 1} and the kind
 * first; a change to a shape that a script could notice bumps {@link #VERSION}.
 */
public final class CliDocument {

  /** The version of every document shape this build writes. */
  public static final int VERSION = 1;

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final JsonMapper PRETTY =
      JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
  private static final YAMLMapper YAML = YAMLMapper.builder().build();

  private final String kind;
  private final Map<String, Object> fields;
  private final String itemKind;
  private final List<Map<String, Object>> items;
  private final String human;

  private CliDocument(
      String kind,
      Map<String, Object> fields,
      String itemKind,
      List<Map<String, Object>> items,
      String human) {
    this.kind = Objects.requireNonNull(kind, "kind");
    this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    this.itemKind = itemKind;
    this.items = items == null ? null : List.copyOf(items);
    this.human = Objects.requireNonNull(human, "human");
  }

  /**
   * A single-object document.
   *
   * @param kind what the document is, written as {@code "kind"}
   * @param fields its fields in order; values are strings, numbers, booleans, nulls, lists or maps
   * @param human the text written for {@code -o human}
   * @return the document
   */
  public static CliDocument of(String kind, Map<String, Object> fields, String human) {
    return new CliDocument(kind, fields, null, null, human);
  }

  /**
   * A list-shaped document: {@code "items"} in JSON and YAML, one line per item in NDJSON.
   *
   * @param kind what the whole list is
   * @param itemKind what each item is, written as each NDJSON line's {@code "kind"}
   * @param items the items, each a map of fields in order
   * @param human the text written for {@code -o human}
   * @return the document
   */
  public static CliDocument list(
      String kind, String itemKind, List<Map<String, Object>> items, String human) {
    return new CliDocument(
        kind, Map.of(), Objects.requireNonNull(itemKind, "itemKind"), items, human);
  }

  /** What the document is. */
  public String kind() {
    return kind;
  }

  /** The document as the map its JSON form serializes: version, kind, fields, then items. */
  public Map<String, Object> asMap() {
    var map = new LinkedHashMap<String, Object>();
    map.put("v", VERSION);
    map.put("kind", kind);
    map.putAll(fields);
    if (items != null) {
      map.put("items", items);
    }
    return map;
  }

  /** The document as indented JSON, without a trailing newline. */
  public String json() {
    return PRETTY.writeValueAsString(asMap());
  }

  /**
   * Writes the document in {@code format} to {@code out}.
   *
   * @param format the output format
   * @param out the stream
   */
  public void write(OutputFormat format, PrintStream out) {
    switch (format) {
      case HUMAN -> out.print(human.isEmpty() || human.endsWith("\n") ? human : human + "\n");
      case JSON -> out.println(json());
      case YAML -> out.print(YAML.writeValueAsString(asMap()));
      case NDJSON -> {
        if (items == null) {
          out.println(JSON.writeValueAsString(asMap()));
        } else {
          for (var item : items) {
            var line = new LinkedHashMap<String, Object>();
            line.put("v", VERSION);
            line.put("kind", itemKind);
            line.putAll(item);
            out.println(JSON.writeValueAsString(line));
          }
        }
      }
    }
    out.flush();
  }

  /**
   * The error document for a failure: on stderr, so stdout holds only results.
   *
   * @param code the exit code the process ends with
   * @param message what went wrong
   * @param format the output format; human writes {@code memory: message}
   * @param err the stream
   */
  public static void writeError(
      ExitCode code, String message, OutputFormat format, PrintStream err) {
    var text = message == null || message.isBlank() ? code.meaning() : message;
    if (format.machineReadable()) {
      var fields = new LinkedHashMap<String, Object>();
      fields.put("exit", code.code());
      fields.put("code", code.name());
      fields.put("message", text);
      // In NDJSON the error is one line too, so a line-reading consumer can parse stderr.
      of("error", fields, text).write(format, err);
    } else {
      err.println("memory: " + text);
      err.flush();
    }
  }

  /**
   * Text lines aligned in two columns, for human renderings.
   *
   * @param rows label and value pairs, in order
   * @param indent the prefix of every line
   * @return the text
   */
  static String columns(List<String[]> rows, String indent) {
    var width = 0;
    for (var row : rows) {
      width = Math.max(width, row[0].length());
    }
    var lines = new ArrayList<String>();
    for (var row : rows) {
      var label = row[0] + " ".repeat(width - row[0].length());
      lines.add((indent + label + "  " + row[1]).stripTrailing());
    }
    return String.join("\n", lines);
  }
}
