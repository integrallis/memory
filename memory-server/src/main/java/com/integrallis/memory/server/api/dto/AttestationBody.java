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
package com.integrallis.memory.server.api.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.integrallis.memory.api.provenance.Attestation;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An attested computation over REST (#59), in OKF's field names plus this library's {@code inputs}
 * and {@code output}: see {@link Attestation}. Taken on store and update, returned on every record
 * that has one. Declaring one makes the memory attested; it does not make it believed.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AttestationBody(
    String runtime,
    String computation,
    String executor,
    String attester,
    List<Parameter> parameters,
    Map<String, String> inputs,
    String output) {

  /** One declared parameter, OKF's {@code Parameter}. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Parameter(String name, String type, Boolean required) {}

  public AttestationBody {
    parameters = parameters == null ? List.of() : List.copyOf(parameters);
    inputs = inputs == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(inputs));
  }

  /**
   * The attestation this body declares.
   *
   * @throws IllegalArgumentException when it names nothing, or a parameter has no name
   */
  public Attestation toAttestation() {
    return new Attestation(
        runtime,
        computation,
        executor,
        attester,
        parameters.stream()
            .map(
                p ->
                    new Attestation.Parameter(
                        p.name(), p.type(), Boolean.TRUE.equals(p.required())))
            .toList(),
        inputs,
        output);
  }

  /** The body for a stored attestation; empty strings stay empty, so the shape is stable. */
  public static AttestationBody of(Attestation attestation) {
    return new AttestationBody(
        attestation.runtime(),
        attestation.computation(),
        attestation.executor(),
        attestation.attester(),
        attestation.parameters().stream()
            .map(p -> new Parameter(p.name(), p.type(), p.required()))
            .toList(),
        attestation.inputs(),
        attestation.output());
  }
}
