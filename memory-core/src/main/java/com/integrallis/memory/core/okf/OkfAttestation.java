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
package com.integrallis.memory.core.okf;

import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.core.projection.Projection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads and writes OKF's {@code attestation} front-matter block (#59).
 *
 * <p>OKF's reference reader has no case for {@code attestation}: its parser keeps the block as an
 * unknown block, verbatim ({@code pkg/okf/parser.go} {@code setExtra}), although its model declares
 * {@code AttestedComputation{runtime, computation, executor, attester, parameters[]{name, type,
 * required}}} ({@code pkg/okf/types.go}). {@link OkfBundle} is a port of that reader and does the
 * same, so the block reaches the import as raw lines and is read here into an {@link Attestation}.
 * Only the shape this library writes and the shapes OKF's model implies are read: scalar fields, a
 * {@code parameters} block list (or flow list) of mappings, an {@code inputs} block (or flow)
 * mapping, and this library's {@code output}. Anything else is not guessed at: the import keeps the
 * block verbatim as {@code okf.attestation} and reports why, as it does for an unreadable {@code
 * status}.
 */
final class OkfAttestation {

  /** What reading a block found: an attestation, or why there is none. */
  record Read(Attestation attestation, String problem) {}

  private static final Set<String> SCALARS =
      Set.of("runtime", "computation", "executor", "attester", "output");

  private OkfAttestation() {}

  /** Reads a block as {@link OkfBundle} keeps it: the inline value, or the block's lines. */
  static Read read(String raw) {
    if (raw == null || raw.isBlank()) {
      return new Read(null, "empty");
    }
    var fields = new LinkedHashMap<String, String>();
    var parameters = new ArrayList<Map<String, String>>();
    var inputs = new LinkedHashMap<String, String>();
    var trimmed = raw.strip();
    String problem;
    if (trimmed.startsWith("{")) {
      problem = flowFields(trimmed, fields);
    } else {
      problem = blockFields(raw.split("\n", -1), fields, parameters, inputs);
    }
    if (problem != null) {
      return new Read(null, problem);
    }
    var declared = new ArrayList<Attestation.Parameter>();
    for (var p : parameters) {
      var name = p.getOrDefault("name", "");
      var required = p.getOrDefault("required", "false");
      if (name.isBlank()) {
        return new Read(null, "a parameter has no name");
      }
      if (!required.equals("true") && !required.equals("false")) {
        return new Read(null, "parameter '" + name + "' has required: " + required);
      }
      for (var key : p.keySet()) {
        if (!Set.of("name", "type", "required").contains(key)) {
          return new Read(null, "parameter '" + name + "' has unknown key '" + key + "'");
        }
      }
      declared.add(
          new Attestation.Parameter(name, p.getOrDefault("type", ""), required.equals("true")));
    }
    try {
      return new Read(
          new Attestation(
              fields.get("runtime"),
              fields.get("computation"),
              fields.get("executor"),
              fields.get("attester"),
              declared,
              inputs,
              fields.get("output")),
          null);
    } catch (IllegalArgumentException empty) {
      return new Read(null, empty.getMessage());
    }
  }

  /** Writes the block in OKF's shape, each string a JSON string literal as the export writes. */
  static void write(StringBuilder out, Attestation attestation) {
    out.append("attestation:\n");
    scalar(out, "  runtime", attestation.runtime());
    scalar(out, "  computation", attestation.computation());
    scalar(out, "  executor", attestation.executor());
    scalar(out, "  attester", attestation.attester());
    if (!attestation.parameters().isEmpty()) {
      out.append("  parameters:\n");
      for (var p : attestation.parameters()) {
        out.append("    - name: ").append(Projection.quote(p.name())).append('\n');
        scalar(out, "      type", p.type());
        out.append("      required: ").append(p.required()).append('\n');
      }
    }
    if (!attestation.inputs().isEmpty()) {
      out.append("  inputs:\n");
      attestation
          .inputs()
          .forEach(
              (name, value) ->
                  out.append("    ")
                      .append(Projection.quote(name))
                      .append(": ")
                      .append(Projection.quote(value))
                      .append('\n'));
    }
    scalar(out, "  output", attestation.output());
  }

  private static void scalar(StringBuilder out, String key, String value) {
    if (!value.isEmpty()) {
      out.append(key).append(": ").append(Projection.quote(value)).append('\n');
    }
  }

  private static String flowFields(String flow, Map<String, String> fields) {
    for (var entry : OkfBundle.flowMapping(flow).entrySet()) {
      if (!SCALARS.contains(entry.getKey())) {
        return "key '" + entry.getKey() + "' is not readable in a flow mapping";
      }
      fields.put(entry.getKey(), entry.getValue());
    }
    return null;
  }

  private static String blockFields(
      String[] lines,
      Map<String, String> fields,
      List<Map<String, String>> parameters,
      Map<String, String> inputs) {
    var base = -1;
    String section = null;
    Map<String, String> item = null;
    for (var line : lines) {
      if (line.isBlank()) {
        continue;
      }
      var indent = indent(line);
      if (base < 0) {
        base = indent;
      }
      var text = line.strip();
      if (indent == base) {
        section = null;
        var pair = OkfBundle.cutYamlPair(text);
        if (pair == null) {
          return "line '" + text + "' is not a key: value pair";
        }
        var key = OkfBundle.unquote(pair[0]);
        var value = pair[1].strip();
        if (SCALARS.contains(key)) {
          fields.put(key, OkfBundle.unquote(value));
        } else if (key.equals("parameters")) {
          if (value.startsWith("[")) {
            for (var part : OkfBundle.splitFlowItems(value.substring(1, value.length() - 1))) {
              if (!part.isBlank()) {
                parameters.add(OkfBundle.flowMapping(part.strip()));
              }
            }
          } else if (!value.isEmpty()) {
            return "parameters is neither a list nor a block";
          }
          section = key;
        } else if (key.equals("inputs")) {
          if (value.startsWith("{")) {
            inputs.putAll(OkfBundle.flowMapping(value));
          } else if (!value.isEmpty()) {
            return "inputs is neither a mapping nor a block";
          }
          section = key;
        } else {
          return "unknown key '" + key + "'";
        }
        continue;
      }
      if (indent < base || section == null) {
        return "line '" + text + "' is outside any field";
      }
      if (section.equals("parameters")) {
        if (text.startsWith("-")) {
          item = new LinkedHashMap<>();
          parameters.add(item);
          text = text.substring(1).strip();
          if (text.startsWith("{")) {
            item.putAll(OkfBundle.flowMapping(text));
            continue;
          }
        }
        var pair = OkfBundle.cutYamlPair(text);
        if (pair == null || item == null) {
          return "parameter line '" + text + "' is not readable";
        }
        item.put(OkfBundle.unquote(pair[0]), OkfBundle.unquote(pair[1]));
      } else {
        var pair = OkfBundle.cutYamlPair(text);
        if (pair == null) {
          return "input line '" + text + "' is not a name: value pair";
        }
        inputs.put(OkfBundle.unquote(pair[0]), OkfBundle.unquote(pair[1]));
      }
    }
    return null;
  }

  private static int indent(String line) {
    var i = 0;
    while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
      i++;
    }
    return i;
  }
}
