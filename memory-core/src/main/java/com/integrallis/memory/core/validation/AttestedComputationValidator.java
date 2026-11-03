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
package com.integrallis.memory.core.validation;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.provenance.Validation;
import com.integrallis.memory.api.provenance.Validator;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Re-runs an attested computation and compares its output with the attested one (#59).
 *
 * <p><b>What it runs.</b> Exactly three computations, all pure, deterministic and local, on the
 * runtime {@link #RUNTIME}: {@code sum} and {@code product} over plain decimal inputs, and {@code
 * sha256} of one UTF-8 input named {@code data}. They are a closed set of methods in this class,
 * selected by matching the attested name against fixed strings. Nothing a record says is ever
 * resolved as a class, a command, a script or a URL: a record is data, and an attestation naming
 * any other runtime or computation (OKF's {@code python3.12}, a shell, a class name) is {@link
 * Validation.Outcome#UNRESOLVABLE} with the reason, never executed. Inputs are bounded in count and
 * size, and a number must be a plain decimal (no exponent), so a hostile input cannot make a re-run
 * expensive.
 *
 * <p><b>What it concludes.</b>
 *
 * <ul>
 *   <li>{@code CONFIRMED}: the re-run produced the attested output, and the record's content states
 *       that output;
 *   <li>{@code REFUTED}: the re-run produced something else (a tampered output or input), or the
 *       content no longer states the attested output (a value edited under an old attestation);
 *   <li>{@code UNRESOLVABLE}: the memory is asserted, or its computation is not one of the three,
 *       or it lacks what a re-run needs (an output, a required input, a readable number).
 * </ul>
 *
 * Only {@code CONFIRMED} is evidence that the value is computed. An attestation is a declaration
 * any writer can make, and one that cannot be re-run here is handed out as {@code UNRESOLVABLE},
 * visibly, never as confirmed.
 */
public final class AttestedComputationValidator implements Validator {

  /** The runtime whose computations this validator re-runs. Any other runtime is not re-run. */
  public static final String RUNTIME = "memory-builtin/1";

  /** The most inputs a re-run reads. */
  static final int MAX_INPUTS = 64;

  /** The longest {@code sha256} input, in characters. */
  static final int MAX_DATA = 1 << 20;

  /** A plain decimal: optional sign, at most 40 digits each side of an optional point. */
  private static final Pattern PLAIN_DECIMAL = Pattern.compile("-?\\d{1,40}(?:\\.\\d{1,40})?");

  private static final String ID = "attested-computation";

  /**
   * The computations, by the name an attestation gives. A closed set; never extended at runtime.
   */
  private enum Computation {
    PRODUCT,
    SHA256,
    SUM;

    String declared() {
      return name().toLowerCase(Locale.ROOT);
    }

    static Optional<Computation> named(String name) {
      return Arrays.stream(values()).filter(c -> c.declared().equals(name)).findFirst();
    }
  }

  @Override
  public String id() {
    return ID;
  }

  /**
   * The validator's policy as {@code /config} reports it: one string, so a harness can assert it
   * whole, and it changes when the policy does.
   */
  public static String describePolicy() {
    return "validator="
        + ID
        + " runtime="
        + RUNTIME
        + " computations="
        + names(",")
        + " shell=false network=false classLoading=false other=unresolvable"
        + " confirmsOnly=re-run-equals-output-and-content-states-it";
  }

  /**
   * Runs a built-in computation and returns the attestation for its output, for a writer storing a
   * computed value. The content it stores must state {@link Attestation#output()}.
   *
   * @throws IllegalArgumentException when the computation is not built in or the inputs are not
   *     ones it accepts
   */
  public static Attestation attest(
      String computation, Map<String, String> inputs, String executor, String attester) {
    Objects.requireNonNull(inputs, "inputs");
    var kind =
        Computation.named(computation)
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "not a built-in computation: " + computation + " (" + names() + ")"));
    var output = run(kind, inputs);
    if (output.problem() != null) {
      throw new IllegalArgumentException(output.problem());
    }
    return new Attestation(
        RUNTIME, kind.declared(), executor, attester, List.of(), inputs, output.value());
  }

  @Override
  public Validation validate(MemoryRecord record, Instant now) {
    var declared = Attestation.of(record.metadata());
    if (declared.isEmpty()) {
      return unresolvable("asserted, not attested: there is no computation to re-run");
    }
    var attestation = declared.get();
    if (!RUNTIME.equals(attestation.runtime())) {
      return unresolvable(
          "runtime '"
              + attestation.runtime()
              + "' is not re-runnable here: only "
              + RUNTIME
              + " ("
              + names()
              + ") is re-run, and nothing else is executed");
    }
    var kind = Computation.named(attestation.computation());
    if (kind.isEmpty()) {
      return unresolvable(
          "computation '"
              + attestation.computation()
              + "' is not one of "
              + RUNTIME
              + "'s ("
              + names()
              + "); not re-runnable");
    }
    if (attestation.output().isEmpty()) {
      return unresolvable("the attestation states no output to compare a re-run with");
    }
    for (var parameter : attestation.parameters()) {
      if (parameter.required() && !attestation.inputs().containsKey(parameter.name())) {
        return unresolvable("required parameter '" + parameter.name() + "' has no input");
      }
    }
    var rerun = run(kind.get(), attestation.inputs());
    if (rerun.problem() != null) {
      return unresolvable(rerun.problem());
    }
    var call = kind.get().declared() + "(" + String.join(", ", attestation.inputs().keySet()) + ")";
    if (!same(kind.get(), rerun.value(), attestation.output())) {
      return new Validation(
          Validation.Outcome.REFUTED,
          "re-ran "
              + call
              + " = "
              + rerun.value()
              + ", but the attestation says "
              + attestation.output());
    }
    if (!record.content().contains(attestation.output())) {
      return new Validation(
          Validation.Outcome.REFUTED,
          "the content does not state the attested output "
              + attestation.output()
              + "; the value was changed under an attestation of another");
    }
    return new Validation(
        Validation.Outcome.CONFIRMED, "re-ran " + call + " on " + RUNTIME + " = " + rerun.value());
  }

  // ---- the computations ----

  /** A re-run's output, or why there is none. */
  private record Output(String value, String problem) {}

  private static Output run(Computation kind, Map<String, String> inputs) {
    if (inputs.isEmpty()) {
      return new Output(null, kind.declared() + " needs at least one input");
    }
    if (inputs.size() > MAX_INPUTS) {
      return new Output(null, kind.declared() + " reads at most " + MAX_INPUTS + " inputs");
    }
    return switch (kind) {
      case SHA256 -> sha256(inputs);
      case SUM -> arithmetic(kind, inputs, BigDecimal.ZERO);
      case PRODUCT -> arithmetic(kind, inputs, BigDecimal.ONE);
    };
  }

  private static Output arithmetic(
      Computation kind, Map<String, String> inputs, BigDecimal identity) {
    var result = identity;
    for (var input : inputs.entrySet()) {
      var number = decimal(input.getValue());
      if (number == null) {
        return new Output(
            null,
            "input '"
                + input.getKey()
                + "' is not a plain decimal (digits, an optional sign and point, no exponent)");
      }
      result = kind == Computation.SUM ? result.add(number) : result.multiply(number);
    }
    return new Output(result.toPlainString(), null);
  }

  private static Output sha256(Map<String, String> inputs) {
    var data = inputs.get("data");
    if (data == null || inputs.size() != 1) {
      return new Output(null, "sha256 takes exactly one input, named 'data'");
    }
    if (data.length() > MAX_DATA) {
      return new Output(null, "sha256 reads at most " + MAX_DATA + " characters");
    }
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return new Output(
          HexFormat.of().formatHex(digest.digest(data.getBytes(StandardCharsets.UTF_8))), null);
    } catch (NoSuchAlgorithmException absent) {
      // Every Java platform is required to provide SHA-256 (MessageDigest's javadoc).
      throw new IllegalStateException("SHA-256 is unavailable", absent);
    }
  }

  /** Numbers compare as numbers ({@code 5} is {@code 5.0}); a digest compares ignoring case. */
  private static boolean same(Computation kind, String rerun, String attested) {
    if (kind == Computation.SHA256) {
      return rerun.equalsIgnoreCase(attested.strip());
    }
    var claimed = decimal(attested.strip());
    return claimed != null && claimed.compareTo(new BigDecimal(rerun)) == 0;
  }

  private static BigDecimal decimal(String value) {
    return value != null && PLAIN_DECIMAL.matcher(value).matches() ? new BigDecimal(value) : null;
  }

  private static Validation unresolvable(String why) {
    return new Validation(Validation.Outcome.UNRESOLVABLE, why);
  }

  private static String names() {
    return names(", ");
  }

  private static String names(String separator) {
    return Arrays.stream(Computation.values())
        .map(Computation::declared)
        .sorted()
        .collect(Collectors.joining(separator));
  }
}
