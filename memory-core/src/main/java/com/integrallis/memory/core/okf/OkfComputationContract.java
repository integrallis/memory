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
import com.integrallis.memory.api.provenance.ComputationContract;
import com.integrallis.memory.core.projection.Projection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads and writes the top-level contract of an OKF {@code type: Attested Computation} concept
 * (#367), as the normative OKF v0.2 text defines it ({@code
 * GoogleCloudPlatform/knowledge-catalog/okf/SPEC.md} at {@code 62432a0}, §10.2): {@code runtime},
 * {@code computation}, {@code parameters} ({@code name}, {@code type}, {@code required}), {@code
 * executor} ({@code resource}, {@code receipt}) and {@code attester} ({@code resource}).
 *
 * <p>{@link OkfBundle} keeps these keys as unknown keys, verbatim (its inline value, or its block
 * lines), so they arrive here raw. The shapes read are the ones the spec and its published bundles
 * write: scalars, a block or flow list of flow or block mappings for {@code parameters}, a block or
 * flow mapping for {@code executor} and {@code attester}, and a flow or block list for {@code
 * receipt}. Anything else, including a key the spec does not define inside {@code executor} or
 * {@code attester}, is not guessed at: the import keeps every key verbatim and reports why.
 *
 * <p>okf-agent-memory's nested {@code attestation:} block is a different thing with similar names
 * and is read by {@link OkfAttestation}; see {@link ComputationContract} for why the two are kept
 * apart.
 */
final class OkfComputationContract {

  /** What reading found: a contract, or why there is none. */
  record Read(ComputationContract contract, String problem) {}

  /** The top-level keys the contract occupies on an Attested Computation concept. */
  static final Set<String> KEYS =
      Set.of("runtime", "computation", "parameters", "executor", "attester");

  private static final String TYPE_ID = "attested-computation";

  private static final Pattern PLAIN = Pattern.compile("[A-Za-z_][A-Za-z0-9_./@+-]*");
  private static final Pattern YAML_TYPED =
      Pattern.compile("(?i)true|false|yes|no|on|off|null|~|y|n|\\.inf|\\.nan");

  private OkfComputationContract() {}

  /** Whether a concept's {@code type} is the spec's {@code Attested Computation}, in any case. */
  static boolean isContractType(String type) {
    return OkfImport.typeId(type).equals(TYPE_ID);
  }

  /** Reads the contract from a concept's unknown keys, as {@link OkfBundle} keeps them. */
  static Read read(Map<String, String> extra) {
    try {
      var runtime = scalar(extra, "runtime");
      var computation = scalar(extra, "computation");
      var parameters = parameters(extra.getOrDefault("parameters", ""));
      var executor =
          mapping(extra.getOrDefault("executor", ""), "executor", Set.of("resource", "receipt"));
      var attester = mapping(extra.getOrDefault("attester", ""), "attester", Set.of("resource"));
      return new Read(
          new ComputationContract(
              runtime,
              computation,
              parameters,
              OkfBundle.unquote(executor.getOrDefault("resource", "")),
              list(executor.getOrDefault("receipt", ""), "executor.receipt"),
              OkfBundle.unquote(attester.getOrDefault("resource", ""))),
          null);
    } catch (IllegalArgumentException unreadable) {
      return new Read(null, unreadable.getMessage());
    }
  }

  /** Writes the contract at the top level, in the spec's shape, each string a JSON literal. */
  static void write(StringBuilder out, ComputationContract contract) {
    out.append("runtime: ").append(text(contract.runtime())).append('\n');
    if (!contract.computation().isEmpty()) {
      out.append("computation: ").append(text(contract.computation())).append('\n');
    }
    if (!contract.parameters().isEmpty()) {
      out.append("parameters:\n");
      for (var p : contract.parameters()) {
        out.append("  - { name: ").append(text(p.name()));
        if (!p.type().isEmpty()) {
          out.append(", type: ").append(text(p.type()));
        }
        out.append(", required: ").append(p.required()).append(" }\n");
      }
    }
    if (!contract.executorResource().isEmpty() || !contract.executorReceipt().isEmpty()) {
      out.append("executor:\n");
      if (!contract.executorResource().isEmpty()) {
        out.append("  resource: ").append(text(contract.executorResource())).append('\n');
      }
      if (!contract.executorReceipt().isEmpty()) {
        out.append("  receipt: [")
            .append(
                String.join(
                    ", ",
                    contract.executorReceipt().stream().map(OkfComputationContract::text).toList()))
            .append("]\n");
      }
    }
    if (!contract.attesterResource().isEmpty()) {
      out.append("attester:\n");
      out.append("  resource: ").append(text(contract.attesterResource())).append('\n');
    }
  }

  private static String scalar(Map<String, String> extra, String key) {
    var raw = extra.getOrDefault(key, "");
    if (raw.contains("\n") || raw.startsWith(" ") || raw.startsWith("\t")) {
      throw new IllegalArgumentException(key + " is not a scalar");
    }
    var value = raw.strip();
    if (value.startsWith("{") || value.startsWith("[")) {
      throw new IllegalArgumentException(key + " is not a scalar");
    }
    return OkfBundle.unquote(value);
  }

  private static List<Attestation.Parameter> parameters(String raw) {
    var items = new ArrayList<Map<String, String>>();
    var trimmed = raw.strip();
    if (trimmed.isEmpty()) {
      return List.of();
    }
    if (trimmed.startsWith("[")) {
      if (!trimmed.endsWith("]")) {
        throw new IllegalArgumentException("parameters is an unterminated flow list");
      }
      for (var part : OkfBundle.splitFlowItems(trimmed.substring(1, trimmed.length() - 1))) {
        if (part.isBlank()) {
          continue;
        }
        if (!part.strip().startsWith("{")) {
          throw new IllegalArgumentException("a parameter is not a mapping: " + part.strip());
        }
        items.add(OkfBundle.flowMapping(part.strip()));
      }
    } else {
      Map<String, String> item = null;
      for (var line : raw.split("\n", -1)) {
        var text = line.strip();
        if (text.isEmpty()) {
          continue;
        }
        if (text.startsWith("-")) {
          item = new LinkedHashMap<>();
          items.add(item);
          text = text.substring(1).strip();
          if (text.startsWith("{")) {
            item.putAll(OkfBundle.flowMapping(text));
            continue;
          }
          if (text.isEmpty()) {
            continue;
          }
        }
        var pair = OkfBundle.cutYamlPair(text);
        if (pair == null || item == null) {
          throw new IllegalArgumentException("parameter line '" + text + "' is not readable");
        }
        item.put(OkfBundle.unquote(pair[0]), OkfBundle.unquote(pair[1]));
      }
    }
    var out = new ArrayList<Attestation.Parameter>();
    for (var p : items) {
      var name = p.getOrDefault("name", "");
      var required = p.getOrDefault("required", "false");
      if (name.isBlank()) {
        throw new IllegalArgumentException("a parameter has no name");
      }
      if (!required.equals("true") && !required.equals("false")) {
        throw new IllegalArgumentException("parameter '" + name + "' has required: " + required);
      }
      for (var key : p.keySet()) {
        if (!Set.of("name", "type", "required").contains(key)) {
          throw new IllegalArgumentException(
              "parameter '" + name + "' has unknown key '" + key + "'");
        }
      }
      out.add(new Attestation.Parameter(name, p.getOrDefault("type", ""), required.equals("true")));
    }
    return out;
  }

  /**
   * A one-level mapping: a flow mapping, or block lines at one indentation whose values may be a
   * flow list or a deeper block list (kept as {@code [a, b]} so {@link #list} reads either).
   */
  private static Map<String, String> mapping(String raw, String name, Set<String> allowed) {
    var out = new LinkedHashMap<String, String>();
    var trimmed = raw.strip();
    if (trimmed.isEmpty()) {
      return out;
    }
    if (trimmed.startsWith("{")) {
      for (var part : OkfBundle.splitFlowItems(trimmed.substring(1, trimmed.length() - 1))) {
        if (part.isBlank()) {
          continue;
        }
        var pair = OkfBundle.cutYamlPair(part);
        if (pair == null) {
          throw new IllegalArgumentException(
              name + " entry '" + part.strip() + "' is not readable");
        }
        out.put(OkfBundle.unquote(pair[0]), pair[1].strip());
      }
    } else {
      var base = -1;
      String open = null;
      var nested = new ArrayList<String>();
      for (var line : raw.split("\n", -1)) {
        if (line.isBlank()) {
          continue;
        }
        var indent = indent(line);
        if (base < 0) {
          base = indent;
        }
        var text = line.strip();
        if (indent > base && open != null && text.startsWith("-")) {
          nested.add(text.substring(1).strip());
          continue;
        }
        if (indent != base) {
          throw new IllegalArgumentException(name + " line '" + text + "' is outside any field");
        }
        if (open != null) {
          out.put(open, "[" + String.join(", ", nested) + "]");
          open = null;
          nested.clear();
        }
        var pair = OkfBundle.cutYamlPair(text);
        if (pair == null) {
          throw new IllegalArgumentException(
              name + " line '" + text + "' is not a key: value pair");
        }
        var key = OkfBundle.unquote(pair[0]);
        if (pair[1].isBlank()) {
          open = key;
        } else {
          out.put(key, pair[1].strip());
        }
      }
      if (open != null) {
        out.put(open, "[" + String.join(", ", nested) + "]");
      }
    }
    for (var key : out.keySet()) {
      if (!allowed.contains(key)) {
        throw new IllegalArgumentException(
            name + " has key '" + key + "', which OKF does not define");
      }
    }
    return out;
  }

  private static List<String> list(String raw, String name) {
    var trimmed = raw.strip();
    if (trimmed.isEmpty()) {
      return List.of();
    }
    if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
      throw new IllegalArgumentException(name + " is not a list");
    }
    var out = new ArrayList<String>();
    for (var part : OkfBundle.splitFlowItems(trimmed.substring(1, trimmed.length() - 1))) {
      var item = OkfBundle.unquote(part);
      if (!item.isEmpty()) {
        out.add(item);
      }
    }
    return out;
  }

  /**
   * A value as the spec's own bundles write it: a plain scalar when it is a word, path or name that
   * a YAML reader cannot take for anything else, so a round trip writes back the author's spelling;
   * otherwise a JSON string literal, which every YAML reader reads as a string.
   */
  private static String text(String value) {
    return PLAIN.matcher(value).matches() && !YAML_TYPED.matcher(value).matches()
        ? value
        : Projection.quote(value);
  }

  private static int indent(String line) {
    var i = 0;
    while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
      i++;
    }
    return i;
  }
}
