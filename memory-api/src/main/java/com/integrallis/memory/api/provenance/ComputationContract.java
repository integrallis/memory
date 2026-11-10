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

/**
 * How to run a sanctioned computation and how to check a run (#367): the contract of an OKF {@code
 * type: Attested Computation} concept, as the normative OKF v0.2 text defines it ({@code
 * GoogleCloudPlatform/knowledge-catalog/okf/SPEC.md} at {@code 62432a0}, §10.2).
 *
 * <p><b>Not an {@link Attestation}.</b> The two read alike and mean different things, so they are
 * kept apart:
 *
 * <ul>
 *   <li>An {@link Attestation} says that <em>this memory's value</em> came from a computation: what
 *       ran, on which inputs, producing which output, and who ran it ({@code executor}) and who
 *       attests it ({@code attester}). It makes the memory {@link ProvenanceKind#ATTESTED}.
 *   <li>A contract describes a computation that has not necessarily run at all. In the spec, {@code
 *       executor} is run instructions or code plus the {@code receipt} fields a run must return,
 *       and {@code attester} is deterministic code that judges a receipt (SPEC.md §10.2). The spec
 *       says attestation itself is per run, at runtime, and "not stored in the bundle" (§10.6). A
 *       concept carrying a contract is therefore still {@link ProvenanceKind#ASSERTED}: its text is
 *       what its author wrote about the computation, not a value the computation produced.
 * </ul>
 *
 * <p>{@code runtime} and {@code parameters} mean the same thing in both, and use the same {@link
 * Attestation.Parameter} type, but are stored under this type's own keys so that carrying a
 * contract never makes a memory read as attested.
 *
 * <p><b>Storage.</b> Flat metadata keys under {@link #PREFIX}, the two lists encoded as {@link
 * Attestation} encodes its lists (escaped separators, so a value holding one cannot forge an
 * entry). Every key is part of the content hash. Nothing in this library runs a contract: it is
 * carried, typed, and written back by the OKF export.
 *
 * @param runtime how the computation is run, for example {@code bigquery}; required by the spec
 * @param computation a bundle path to the file holding the computation, or empty when the concept's
 *     body holds it
 * @param parameters the typed, named holes a caller may fill, in declared order
 * @param executorResource what a runner follows to run it ({@code executor.resource}), or empty
 * @param executorReceipt the fields a run must return ({@code executor.receipt}), in order
 * @param attesterResource the deterministic check over a receipt ({@code attester.resource}), or
 *     empty
 */
public record ComputationContract(
    String runtime,
    String computation,
    List<Attestation.Parameter> parameters,
    String executorResource,
    List<String> executorReceipt,
    String attesterResource) {

  /** The prefix every contract key carries in record metadata. */
  public static final String PREFIX = "contract.";

  /** Metadata key of {@link #runtime()}. */
  public static final String RUNTIME_KEY = PREFIX + "runtime";

  /** Metadata key of {@link #computation()}. */
  public static final String COMPUTATION_KEY = PREFIX + "computation";

  /** Metadata key of the encoded {@link #parameters()}. */
  public static final String PARAMETERS_KEY = PREFIX + "parameters";

  /** Metadata key of {@link #executorResource()}. */
  public static final String EXECUTOR_RESOURCE_KEY = PREFIX + "executor.resource";

  /** Metadata key of the encoded {@link #executorReceipt()}. */
  public static final String EXECUTOR_RECEIPT_KEY = PREFIX + "executor.receipt";

  /** Metadata key of {@link #attesterResource()}. */
  public static final String ATTESTER_RESOURCE_KEY = PREFIX + "attester.resource";

  public ComputationContract {
    runtime = text(runtime);
    computation = text(computation);
    executorResource = text(executorResource);
    attesterResource = text(attesterResource);
    parameters = parameters == null ? List.of() : List.copyOf(parameters);
    executorReceipt = executorReceipt == null ? List.of() : List.copyOf(executorReceipt);
    if (runtime.isEmpty()) {
      throw new IllegalArgumentException(
          "a computation contract needs a runtime: it is what says how to run the computation and"
              + " what its parameters mean");
    }
    for (var field : executorReceipt) {
      if (field.isBlank()) {
        throw new IllegalArgumentException("a receipt field needs a name");
      }
    }
  }

  /**
   * The contract a memory's metadata declares.
   *
   * @return the contract, or empty when no contract key is present or it names no runtime
   */
  public static Optional<ComputationContract> of(Map<String, String> metadata) {
    if (metadata == null || metadata.keySet().stream().noneMatch(k -> k.startsWith(PREFIX))) {
      return Optional.empty();
    }
    var parameters = new ArrayList<Attestation.Parameter>();
    for (var fields : Attestation.decode(metadata.get(PARAMETERS_KEY))) {
      if (!fields.isEmpty() && !fields.getFirst().isBlank()) {
        parameters.add(
            new Attestation.Parameter(
                fields.getFirst(),
                fields.size() > 1 ? fields.get(1) : "",
                fields.size() > 2 && "true".equals(fields.get(2))));
      }
    }
    var receipt = new ArrayList<String>();
    for (var fields : Attestation.decode(metadata.get(EXECUTOR_RECEIPT_KEY))) {
      if (!fields.isEmpty() && !fields.getFirst().isBlank()) {
        receipt.add(fields.getFirst());
      }
    }
    try {
      return Optional.of(
          new ComputationContract(
              metadata.get(RUNTIME_KEY),
              metadata.get(COMPUTATION_KEY),
              parameters,
              metadata.get(EXECUTOR_RESOURCE_KEY),
              receipt,
              metadata.get(ATTESTER_RESOURCE_KEY)));
    } catch (IllegalArgumentException unreadable) {
      return Optional.empty();
    }
  }

  /** Writes this contract into {@code metadata}, replacing any contract already there. */
  public void putInto(Map<String, String> metadata) {
    Objects.requireNonNull(metadata, "metadata");
    strip(metadata);
    metadata.put(RUNTIME_KEY, runtime);
    put(metadata, COMPUTATION_KEY, computation);
    if (!parameters.isEmpty()) {
      metadata.put(
          PARAMETERS_KEY,
          Attestation.encode(
              parameters.stream()
                  .map(p -> List.of(p.name(), p.type(), String.valueOf(p.required())))
                  .toList()));
    }
    put(metadata, EXECUTOR_RESOURCE_KEY, executorResource);
    if (!executorReceipt.isEmpty()) {
      metadata.put(
          EXECUTOR_RECEIPT_KEY,
          Attestation.encode(executorReceipt.stream().map(List::of).toList()));
    }
    put(metadata, ATTESTER_RESOURCE_KEY, attesterResource);
  }

  /** This contract as the metadata entries {@link #putInto} writes. */
  public Map<String, String> metadata() {
    var out = new LinkedHashMap<String, String>();
    putInto(out);
    return Collections.unmodifiableMap(out);
  }

  /** Removes every contract key from {@code metadata}. */
  public static void strip(Map<String, String> metadata) {
    Objects.requireNonNull(metadata, "metadata");
    metadata.keySet().removeIf(key -> key.startsWith(PREFIX));
  }

  private static void put(Map<String, String> metadata, String key, String value) {
    if (!value.isEmpty()) {
      metadata.put(key, value);
    }
  }

  private static String text(String value) {
    return value == null ? "" : value.strip();
  }
}
