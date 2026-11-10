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
package com.integrallis.memory.api.provenance;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * A statement that a memory's value came from a computation, not from a model's or a person's
 * opinion (#59): OKF's {@code AttestedComputation}, carried on the record.
 *
 * <p><b>OKF's five fields, and two of this library's.</b> OKF v0.2 defines {@code runtime}, {@code
 * computation}, {@code executor}, {@code attester} and {@code parameters} (each a {@code name},
 * {@code type}, {@code required}), every one optional ({@code pkg/okf/types.go}, {@code
 * AttestedComputation}, okf-agent-memory). Those describe a routine; they do not say what it was
 * run on or what it produced, so they alone cannot be re-run against a stored value. This library
 * adds {@link #inputs()}, the argument values the computation was run on, and {@link #output()},
 * the value it produced. Both travel inside OKF's {@code attestation} block, which OKF's own reader
 * keeps verbatim as an unknown block ({@code pkg/okf/parser.go} {@code setExtra}), so a bundle
 * carrying them still reads and validates as OKF.
 *
 * <p>This is okf-agent-memory's reading of the model. The normative OKF v0.2 text's {@code type:
 * Attested Computation} concept uses the same names for a contract (how to run and check a
 * computation, not who ran it), which is carried as a {@link ComputationContract} instead (#367).
 *
 * <p><b>Declared, not proven.</b> Any writer can attach an attestation. It changes what the memory
 * <em>says about itself</em>, never how far it is believed: trust is unchanged, and only a {@link
 * Validator} that re-runs the computation and gets the same output ({@code
 * AttestedComputationValidator}, memory-core) confirms it. {@link ProvenanceKind} reads the
 * declaration; {@link Validation#STATUS_KEY} on a recalled copy reads the check.
 *
 * <p><b>Storage.</b> Flat metadata keys under {@link #PREFIX}, like {@code Trust} and {@code
 * Verification}, so the record shape and its codec are untouched and a store dump stays greppable.
 * The two lists are encoded with escaped separators, so a name or value containing one cannot forge
 * an extra entry. Every key is part of the content hash: see {@code MemoryRecord.contentHash()}.
 *
 * @param runtime what the computation runs on (OKF), or empty
 * @param computation which computation (OKF), or empty
 * @param executor who or what ran it (OKF), or empty
 * @param attester who attests that it was run (OKF), or empty
 * @param parameters the computation's declared parameters (OKF), in declared order
 * @param inputs the argument values it was run on, by parameter name, in order (this library)
 * @param output the value it produced, as text (this library), or empty
 */
public record Attestation(
    String runtime,
    String computation,
    String executor,
    String attester,
    List<Parameter> parameters,
    Map<String, String> inputs,
    String output) {

  /** The prefix every attestation key carries in record metadata. */
  public static final String PREFIX = "attestation.";

  /** Metadata key of {@link #runtime()}. */
  public static final String RUNTIME_KEY = PREFIX + "runtime";

  /** Metadata key of {@link #computation()}. */
  public static final String COMPUTATION_KEY = PREFIX + "computation";

  /** Metadata key of {@link #executor()}. */
  public static final String EXECUTOR_KEY = PREFIX + "executor";

  /** Metadata key of {@link #attester()}. */
  public static final String ATTESTER_KEY = PREFIX + "attester";

  /** Metadata key of the encoded {@link #parameters()}. */
  public static final String PARAMETERS_KEY = PREFIX + "parameters";

  /** Metadata key of the encoded {@link #inputs()}. */
  public static final String INPUTS_KEY = PREFIX + "inputs";

  /** Metadata key of {@link #output()}. */
  public static final String OUTPUT_KEY = PREFIX + "output";

  private static final char ENTRY = ';';
  private static final char FIELD = '|';

  /**
   * One declared parameter of the computation, OKF's {@code Parameter}.
   *
   * @param name the parameter's name; required
   * @param type its declared type, free text as in OKF, or empty
   * @param required whether the computation needs it
   */
  public record Parameter(String name, String type, boolean required) {
    public Parameter {
      if (name == null || name.isBlank()) {
        throw new IllegalArgumentException("a parameter needs a name");
      }
      type = type == null ? "" : type;
    }
  }

  public Attestation {
    runtime = text(runtime);
    computation = text(computation);
    executor = text(executor);
    attester = text(attester);
    output = output == null ? "" : output;
    parameters = parameters == null ? List.of() : List.copyOf(parameters);
    var copied = new LinkedHashMap<String, String>();
    if (inputs != null) {
      inputs.forEach(
          (name, value) ->
              copied.put(
                  Objects.requireNonNull(name, "input name"),
                  Objects.requireNonNull(value, "input value")));
    }
    inputs = Collections.unmodifiableMap(copied);
    if (Stream.of(runtime, computation, executor, attester, output).allMatch(String::isEmpty)
        && parameters.isEmpty()
        && inputs.isEmpty()) {
      throw new IllegalArgumentException(
          "an attestation that names nothing (no runtime, computation, executor, attester,"
              + " parameters, inputs or output) says nothing about where a value came from");
    }
  }

  /**
   * The attestation a memory's metadata declares.
   *
   * @return the attestation, or empty when no attestation key is present, which makes the memory
   *     {@link ProvenanceKind#ASSERTED}. An encoded list that cannot be read keeps what it can,
   *     like {@link Verification#decode}: a damaged list must not make the memory unreadable, and a
   *     re-run over what is left will not reproduce the output, so the damage shows as a refusal.
   */
  public static Optional<Attestation> of(Map<String, String> metadata) {
    if (metadata == null || metadata.keySet().stream().noneMatch(Attestation::isKnownKey)) {
      return Optional.empty();
    }
    var parameters = new ArrayList<Parameter>();
    for (var fields : decode(metadata.get(PARAMETERS_KEY))) {
      if (!fields.isEmpty() && !fields.getFirst().isBlank()) {
        parameters.add(
            new Parameter(
                fields.getFirst(),
                fields.size() > 1 ? fields.get(1) : "",
                fields.size() > 2 && "true".equals(fields.get(2))));
      }
    }
    var inputs = new LinkedHashMap<String, String>();
    for (var fields : decode(metadata.get(INPUTS_KEY))) {
      if (!fields.isEmpty()) {
        inputs.put(fields.getFirst(), fields.size() > 1 ? fields.get(1) : "");
      }
    }
    try {
      return Optional.of(
          new Attestation(
              metadata.get(RUNTIME_KEY),
              metadata.get(COMPUTATION_KEY),
              metadata.get(EXECUTOR_KEY),
              metadata.get(ATTESTER_KEY),
              parameters,
              inputs,
              metadata.get(OUTPUT_KEY)));
    } catch (IllegalArgumentException namesNothing) {
      return Optional.empty();
    }
  }

  /** Writes this attestation into {@code metadata}, replacing any attestation already there. */
  public void putInto(Map<String, String> metadata) {
    Objects.requireNonNull(metadata, "metadata");
    strip(metadata);
    put(metadata, RUNTIME_KEY, runtime);
    put(metadata, COMPUTATION_KEY, computation);
    put(metadata, EXECUTOR_KEY, executor);
    put(metadata, ATTESTER_KEY, attester);
    if (!parameters.isEmpty()) {
      metadata.put(
          PARAMETERS_KEY,
          encode(
              parameters.stream()
                  .map(p -> List.of(p.name(), p.type(), String.valueOf(p.required())))
                  .toList()));
    }
    if (!inputs.isEmpty()) {
      metadata.put(
          INPUTS_KEY,
          encode(inputs.entrySet().stream().map(e -> List.of(e.getKey(), e.getValue())).toList()));
    }
    put(metadata, OUTPUT_KEY, output);
  }

  /** This attestation as the metadata entries {@link #putInto} writes. */
  public Map<String, String> metadata() {
    var out = new LinkedHashMap<String, String>();
    putInto(out);
    return Collections.unmodifiableMap(out);
  }

  /**
   * Removes every attestation key from {@code metadata}. A changed value must not keep the
   * attestation of the value it replaced, so a write path that edits the content strips it.
   */
  public static void strip(Map<String, String> metadata) {
    Objects.requireNonNull(metadata, "metadata");
    metadata.keySet().removeIf(key -> key.startsWith(PREFIX));
  }

  private static boolean isKnownKey(String key) {
    return key.equals(RUNTIME_KEY)
        || key.equals(COMPUTATION_KEY)
        || key.equals(EXECUTOR_KEY)
        || key.equals(ATTESTER_KEY)
        || key.equals(PARAMETERS_KEY)
        || key.equals(INPUTS_KEY)
        || key.equals(OUTPUT_KEY);
  }

  private static void put(Map<String, String> metadata, String key, String value) {
    if (!value.isEmpty()) {
      metadata.put(key, value);
    }
  }

  private static String text(String value) {
    return value == null ? "" : value.strip();
  }

  // ---- the list codec: entries split by ';', fields by '|', both and '\' escaped ----

  static String encode(List<List<String>> entries) {
    var out = new StringBuilder();
    for (var entry : entries) {
      if (!out.isEmpty()) {
        out.append(ENTRY);
      }
      for (var i = 0; i < entry.size(); i++) {
        if (i > 0) {
          out.append(FIELD);
        }
        escape(out, entry.get(i));
      }
    }
    return out.toString();
  }

  static List<List<String>> decode(String encoded) {
    if (encoded == null || encoded.isEmpty()) {
      return List.of();
    }
    var entries = new ArrayList<List<String>>();
    var fields = new ArrayList<String>();
    var current = new StringBuilder();
    for (var i = 0; i < encoded.length(); i++) {
      var c = encoded.charAt(i);
      if (c == '\\' && i + 1 < encoded.length()) {
        var next = encoded.charAt(++i);
        current.append(
            switch (next) {
              case 's' -> ENTRY;
              case 'p' -> FIELD;
              default -> next;
            });
      } else if (c == FIELD) {
        fields.add(current.toString());
        current.setLength(0);
      } else if (c == ENTRY) {
        fields.add(current.toString());
        current.setLength(0);
        entries.add(List.copyOf(fields));
        fields.clear();
      } else {
        current.append(c);
      }
    }
    fields.add(current.toString());
    entries.add(List.copyOf(fields));
    return entries;
  }

  private static void escape(StringBuilder out, String value) {
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      switch (c) {
        case '\\' -> out.append("\\\\");
        case ENTRY -> out.append("\\s");
        case FIELD -> out.append("\\p");
        default -> out.append(c);
      }
    }
  }
}
