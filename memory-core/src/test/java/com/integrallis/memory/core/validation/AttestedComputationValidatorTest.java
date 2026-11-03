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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.provenance.Validation.Outcome;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #59: a value from a verifiable computation is re-run and confirmed, a tampered one is refuted,
 * and nothing that is not one of the built-in computations is ever executed.
 */
class AttestedComputationValidatorTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "billing");
  private static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");
  private final AttestedComputationValidator validator = new AttestedComputationValidator();

  private static MemoryRecord record(String content, Attestation attestation) {
    var metadata = new HashMap<String, String>();
    metadata.put("authority", "PIPELINE");
    if (attestation != null) {
      attestation.putInto(metadata);
    }
    return MemoryRecord.create("m", SCOPE, MemoryType.SEMANTIC, content, metadata, T0);
  }

  private static Map<String, String> inputs(String... pairs) {
    var out = new LinkedHashMap<String, String>();
    for (var i = 0; i < pairs.length; i += 2) {
      out.put(pairs[i], pairs[i + 1]);
    }
    return out;
  }

  @Test
  void aRecordProducedByABuiltInComputationCarriesAnAttestationThatConfirms() {
    var attestation =
        AttestedComputationValidator.attest(
            "sum", inputs("net", "40.00", "tax", "2.50"), "billing-batch", "pipeline:invoices");

    assertThat(attestation.runtime()).isEqualTo(AttestedComputationValidator.RUNTIME);
    assertThat(attestation.computation()).isEqualTo("sum");
    assertThat(attestation.output()).isEqualTo("42.50");

    var result = validator.validate(record("The March invoice total is 42.50.", attestation), T0);

    assertThat(result.outcome()).isEqualTo(Outcome.CONFIRMED);
    assertThat(result.evidence()).contains("sum").contains("42.50");
    assertThat(validator.id()).isEqualTo("attested-computation");
  }

  @Test
  void aTamperedOutputIsRefuted() {
    var honest = AttestedComputationValidator.attest("sum", inputs("a", "2", "b", "3"), "", "");
    var tampered =
        new Attestation(
            honest.runtime(),
            honest.computation(),
            honest.executor(),
            honest.attester(),
            honest.parameters(),
            honest.inputs(),
            "6");

    var result = validator.validate(record("The total is 6.", tampered), T0);

    assertThat(result.outcome()).isEqualTo(Outcome.REFUTED);
    assertThat(result.evidence()).contains("5").contains("6");
  }

  @Test
  void aTamperedInputIsRefuted() {
    var honest = AttestedComputationValidator.attest("product", inputs("a", "4", "b", "5"), "", "");
    var tampered =
        new Attestation(
            honest.runtime(),
            honest.computation(),
            "",
            "",
            List.of(),
            inputs("a", "4", "b", "6"),
            honest.output());

    assertThat(validator.validate(record("Area: 20", tampered), T0).outcome())
        .isEqualTo(Outcome.REFUTED);
  }

  @Test
  void aContentThatNoLongerStatesTheAttestedOutputIsRefuted() {
    var attestation =
        AttestedComputationValidator.attest("sum", inputs("a", "2", "b", "3"), "", "");

    var result = validator.validate(record("The total is 7.", attestation), T0);

    assertThat(result.outcome()).isEqualTo(Outcome.REFUTED);
    assertThat(result.evidence()).contains("content");
  }

  @Test
  void aSha256AttestationIsReRun() throws Exception {
    var digest =
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest("release-2026.03".getBytes(StandardCharsets.UTF_8)));
    var attestation =
        AttestedComputationValidator.attest("sha256", inputs("data", "release-2026.03"), "", "");

    assertThat(attestation.output()).isEqualTo(digest);
    assertThat(
            validator
                .validate(record("The release tag digest is " + digest + ".", attestation), T0)
                .outcome())
        .isEqualTo(Outcome.CONFIRMED);
  }

  @Test
  void numericOutputsCompareAsNumbers() {
    var attestation =
        new Attestation(
            AttestedComputationValidator.RUNTIME,
            "sum",
            "",
            "",
            List.of(),
            inputs("a", "2.5", "b", "2.5"),
            "5");

    assertThat(validator.validate(record("Five: 5", attestation), T0).outcome())
        .isEqualTo(Outcome.CONFIRMED);
  }

  @Test
  void anAssertedRecordHasNothingToReRun() {
    var result = validator.validate(record("The total is 5.", null), T0);

    assertThat(result.outcome()).isEqualTo(Outcome.UNRESOLVABLE);
    assertThat(result.evidence()).contains("asserted");
  }

  @Test
  void anOkfAttestationOnAnotherRuntimeIsReportedAsNotReRunnable() {
    var python = new Attestation("python3.12", "", "ci", "", List.of(), Map.of(), "");

    var result = validator.validate(record("Deploys freeze on Fridays.", python), T0);

    assertThat(result.outcome()).isEqualTo(Outcome.UNRESOLVABLE);
    assertThat(result.evidence()).contains("python3.12").contains("not re-runnable");
  }

  @Test
  void anUnknownComputationOnTheBuiltInRuntimeIsNotReRunnable() {
    var unknown =
        new Attestation(
            AttestedComputationValidator.RUNTIME,
            "median",
            "",
            "",
            List.of(),
            inputs("a", "1"),
            "1");

    var result = validator.validate(record("1", unknown), T0);

    assertThat(result.outcome()).isEqualTo(Outcome.UNRESOLVABLE);
    assertThat(result.evidence()).contains("median").contains("product, sha256, sum");
  }

  @Test
  void aRequiredParameterWithNoInputCannotBeReRun() {
    var attestation =
        new Attestation(
            AttestedComputationValidator.RUNTIME,
            "sum",
            "",
            "",
            List.of(new Attestation.Parameter("tax", "decimal", true)),
            inputs("net", "40"),
            "40");

    var result = validator.validate(record("40", attestation), T0);

    assertThat(result.outcome()).isEqualTo(Outcome.UNRESOLVABLE);
    assertThat(result.evidence()).contains("tax");
  }

  @Test
  void inputsThatAreNotPlainDecimalsAreNotParsedAsAnythingElse() {
    for (var value : List.of("1e999999999", "0x10", "NaN", "1/0", " 3", "")) {
      var attestation =
          new Attestation(
              AttestedComputationValidator.RUNTIME,
              "product",
              "",
              "",
              List.of(),
              inputs("a", value, "b", "2"),
              "2");

      var result = validator.validate(record("2", attestation), T0);

      assertThat(result.outcome()).as(value).isEqualTo(Outcome.UNRESOLVABLE);
      assertThat(result.evidence()).as(value).contains("plain decimal");
    }
    assertThatThrownBy(() -> AttestedComputationValidator.attest("sum", inputs("a", "1e9"), "", ""))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /**
   * A record is data. A computation, runtime or input that names a shell command, a class, or a URL
   * is reported as not re-runnable and is never run: the canary file is never created.
   */
  @Test
  void aRecordThatNamesACommandAClassOrAUrlExecutesNothing(@TempDir Path dir) {
    var canary = dir.resolve("canary");
    var hostile =
        List.of(
            new Attestation("sh", "touch " + canary, "", "", List.of(), Map.of(), "0"),
            new Attestation(
                "bash", "sum", "", "", List.of(), inputs("a", "$(touch " + canary + ")"), "0"),
            new Attestation(
                AttestedComputationValidator.RUNTIME,
                "java.lang.Runtime",
                "",
                "",
                List.of(),
                inputs("exec", "touch " + canary),
                "0"),
            new Attestation(
                "https://example.com/run", "sum", "", "", List.of(), inputs("a", "1"), "1"),
            new Attestation(
                AttestedComputationValidator.RUNTIME,
                "sum",
                "",
                "",
                List.of(),
                inputs("a", "$(touch " + canary + ")"),
                "0"));

    for (var attestation : hostile) {
      assertThat(validator.validate(record("0", attestation), T0).outcome())
          .as(attestation.toString())
          .isEqualTo(Outcome.UNRESOLVABLE);
    }
    assertThat(canary).doesNotExist();
  }

  /**
   * The guard on the guard: the validator's source names no process, reflection, class-loading,
   * scripting or network API, so "never executes code from a record" is a property of the code and
   * not only of the cases above.
   */
  @Test
  void theValidatorSourceUsesNoProcessReflectionScriptingOrNetworkApi() throws Exception {
    var source =
        Files.readString(
            Path.of(
                "src/main/java/com/integrallis/memory/core/validation/"
                    + "AttestedComputationValidator.java"));

    assertThat(source)
        .doesNotContain("ProcessBuilder")
        .doesNotContain("Runtime.getRuntime")
        .doesNotContain("Class.forName")
        .doesNotContain("ClassLoader")
        .doesNotContain("java.lang.reflect")
        .doesNotContain("MethodHandle")
        .doesNotContain("javax.script")
        .doesNotContain("ScriptEngine")
        .doesNotContain("java.net")
        .doesNotContain("java.nio.file")
        .doesNotContain("java.io.File");
  }

  @Test
  void thePolicyIsDescribedWhole() {
    assertThat(AttestedComputationValidator.describePolicy())
        .contains("runtime=" + AttestedComputationValidator.RUNTIME)
        .contains("computations=product,sha256,sum")
        .contains("shell=false")
        .contains("network=false")
        .contains("classLoading=false")
        .contains("other=unresolvable");
  }
}
