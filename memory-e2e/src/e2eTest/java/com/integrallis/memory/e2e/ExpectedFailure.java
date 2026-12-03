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
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A scenario's {@code expectedToFail:}: a known product gap, filed as an issue, that the scenario
 * states as the behaviour the product owes. Unlike {@code blocked:} (skipped, so no longer
 * evidence), the scenario runs on every build:
 *
 * <ul>
 *   <li>failing at {@code step} (1-based, counted as {@link ScenarioRunner} counts steps), with
 *       {@code failure} in the failure message when given, is the expected outcome and passes;
 *   <li>failing anywhere else, or at that step for another reason, fails: the scenario is broken,
 *       not the gap it names;
 *   <li>passing fails the build with "remove expectedToFail, #N is fixed", so the field cannot
 *       outlive the gap.
 * </ul>
 *
 * <pre>
 * expectedToFail:
 *   issue: "#470"                          # required, the issue describing the gap
 *   step: 3                                # required, the step that must fail
 *   failure: "body contains 'sk-live'"     # optional, text the failure message must contain
 *   reason: secrets are served verbatim    # required, the gap in a sentence
 * </pre>
 *
 * @param issue the issue, {@code #<number>}
 * @param step the step that must fail, 1-based
 * @param failure text the step's failure message must contain, when given
 * @param reason the gap, in a sentence
 */
record ExpectedFailure(String issue, int step, Optional<String> failure, String reason) {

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
    var reason = node.path("reason").asText("").strip();
    if (reason.isEmpty()) {
      throw new IllegalArgumentException(file + ": expectedToFail must give its reason");
    }
    var failure =
        Optional.ofNullable(node.get("failure"))
            .map(JsonNode::asText)
            .map(String::strip)
            .filter(text -> !text.isEmpty());
    return Optional.of(new ExpectedFailure(issue, step, failure, reason));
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
    if (this.failure.isPresent() && !failure.getMessage().contains(this.failure.get())) {
      throw new AssertionError(
          scenario
              + " failed at step "
              + step
              + " as "
              + issue
              + " expects, but not with \""
              + this.failure.get()
              + "\": "
              + failure.getMessage(),
          failure);
    }
  }
}
