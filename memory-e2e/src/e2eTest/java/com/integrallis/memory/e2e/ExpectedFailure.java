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
package com.integrallis.memory.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A scenario's {@code expectedToFail:}: a known product gap, filed as an issue, that the scenario
 * states as the behaviour the product owes. Unlike {@code blocked:} (skipped, so no longer
 * evidence), the scenario runs on every build, and the gap is pinned to its cause:
 *
 * <ul>
 *   <li>the run must fail at {@code step} (1-based, counted as {@link ScenarioRunner} counts
 *       steps), and every request that failed in that step (one, or each failing sub-step of a
 *       {@code parallel} step) must have answered {@code status}, carried {@code bodyContains} in
 *       its body when given, and failed an expectation whose statement contains {@code failure}. A
 *       statement never quotes the response body or the step's note ({@link
 *       ScenarioRunner.Assertion}), so text echoed by the server cannot satisfy {@code failure};
 *       that is what {@code bodyContains} is for. A step that never got a response (a dead server,
 *       a harness error) has no status, so it can never satisfy the expectation;
 *   <li>failing anywhere else, or at that step for another reason, fails: the scenario is broken,
 *       not the gap it names;
 *   <li>passing fails the build with "remove expectedToFail, #N is fixed", so the field cannot
 *       outlive the gap.
 * </ul>
 *
 * <pre>
 * expectedToFail:
 *   issue: "#470"                                   # required, the issue describing the gap
 *   step: 3                                         # required, the step that must fail
 *   status: 400                                     # required, the status the failing request answered
 *   failure: "status 400, expected 200"             # required, text of the failed expectation
 *   bodyContains: "does not take [author]"          # optional, text the response body must carry;
 *                                                   # a list accepts any one of its texts, for one
 *                                                   # cause that shows more than one symptom
 *   reason: the forget preview has no author field  # required, the gap in a sentence
 * </pre>
 *
 * @param issue the issue, {@code #<number>}
 * @param step the step that must fail, 1-based
 * @param status the HTTP status (or CLI exit code) the failing request answered
 * @param failure text a failed expectation's statement must contain
 * @param bodyContains texts of which the failing response's body must contain at least one; empty
 *     when not given
 * @param reason the gap, in a sentence
 */
record ExpectedFailure(
    String issue,
    int step,
    int status,
    String failure,
    java.util.List<String> bodyContains,
    String reason) {

  private static final Pattern ISSUE = Pattern.compile("#[0-9]+");

  /** The field of a scenario file, if it has one; a malformed field is refused. */
  static Optional<ExpectedFailure> read(JsonNode node, Path file) {
    if (node == null || node.isMissingNode() || node.isNull()) {
      return Optional.empty();
    }
    var issue = node.path("issue").asText("").strip();
    if (issue.isEmpty()) {
      throw new IllegalArgumentException(file + ": expectedToFail must name its issue");
    }
    if (!ISSUE.matcher(issue).matches()) {
      throw new IllegalArgumentException(
          file + ": expectedToFail.issue must be #<number>, not '" + issue + "'");
    }
    var step = node.path("step").asInt(0);
    if (step < 1) {
      throw new IllegalArgumentException(
          file + ": expectedToFail must name the step that fails, 1 or more");
    }
    if (!node.path("status").canConvertToInt()) {
      throw new IllegalArgumentException(
          file + ": expectedToFail must name the status the failing request answers");
    }
    var failure = node.path("failure").asText("").strip();
    if (failure.isEmpty()) {
      throw new IllegalArgumentException(
          file + ": expectedToFail must name the failure, the text of the expectation that fails");
    }
    var reason = node.path("reason").asText("").strip();
    if (reason.isEmpty()) {
      throw new IllegalArgumentException(file + ": expectedToFail must give its reason");
    }
    var bodyContains = new ArrayList<String>();
    var given = node.path("bodyContains");
    var texts = new ArrayList<JsonNode>();
    if (given.isArray()) {
      given.forEach(texts::add);
    } else if (!given.isMissingNode() && !given.isNull()) {
      texts.add(given);
    }
    for (var text : texts) {
      var value = text.asText("").strip();
      if (value.isEmpty()) {
        throw new IllegalArgumentException(
            file + ": expectedToFail.bodyContains must not be blank");
      }
      bodyContains.add(value);
    }
    return Optional.of(
        new ExpectedFailure(
            issue,
            step,
            node.path("status").asInt(),
            failure,
            java.util.List.copyOf(bodyContains),
            reason));
  }

  /**
   * Judges a run against the expectation.
   *
   * @param scenario the scenario's name, for the messages
   * @param failed the step failure the run ended with, or empty when every step passed
   * @throws AssertionError when the run passed, or failed other than as expected
   */
  void judge(String scenario, Optional<ScenarioRunner.StepFailure> failed) {
    if (failed.isEmpty()) {
      throw new AssertionError(
          scenario
              + " passed: remove expectedToFail, "
              + issue
              + " is fixed (it was expected to fail at step "
              + step
              + ": "
              + reason
              + ")");
    }
    var failure = failed.get();
    if (failure.step() != step) {
      throw new AssertionError(
          scenario
              + " was expected to fail at step "
              + step
              + " ("
              + issue
              + ") but failed at step "
              + failure.step()
              + ": "
              + failure.getMessage(),
          failure);
    }
    var mismatched = new ArrayList<String>();
    for (var outcome : failure.outcomes()) {
      if (!matches(outcome)) {
        mismatched.add(outcome.describe() + bodyOf(outcome));
      }
    }
    if (failure.outcomes().isEmpty() || !mismatched.isEmpty()) {
      throw new AssertionError(
          scenario
              + " failed at step "
              + step
              + ", but not as "
              + issue
              + " expects ("
              + expectation()
              + "):\n  "
              + String.join("\n  ", mismatched)
              + "\n"
              + failure.getMessage(),
          failure);
    }
  }

  private boolean matches(ScenarioRunner.Outcome outcome) {
    return outcome.status() == status
        && (bodyContains.isEmpty() || bodyContains.stream().anyMatch(outcome.body()::contains))
        && outcome.failed().stream()
            .anyMatch(a -> !a.kind().equals("error") && a.statement().contains(failure));
  }

  /** The expectation, as the messages state it. */
  String expectation() {
    return "status "
        + status
        + ", failure \""
        + failure
        + "\""
        + (bodyContains.isEmpty()
            ? ""
            : ", body containing \"" + String.join("\" or \"", bodyContains) + "\"");
  }

  /** The response body, shortened, for a mismatch report; nothing when there was no response. */
  private static String bodyOf(ScenarioRunner.Outcome outcome) {
    if (outcome.status() < 0 || outcome.body().isBlank()) {
      return "";
    }
    var body = outcome.body();
    return " (response: " + (body.length() <= 300 ? body : body.substring(0, 300) + "...") + ")";
  }
}
