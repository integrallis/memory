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
package com.integrallis.memory.api.extraction;

import java.util.Objects;

/**
 * How claims are extracted from text or transcripts (#269).
 *
 * @param salience whether to keep every factual claim or only salient ones
 * @param attribution whether extracted records carry speaker origin metadata
 */
public record ExtractionPolicy(
    ExtractionSalience salience, ExtractionAttribution attribution, GroundingPolicy grounding) {

  public ExtractionPolicy {
    Objects.requireNonNull(salience, "salience");
    Objects.requireNonNull(attribution, "attribution");
    Objects.requireNonNull(grounding, "grounding");
  }

  /** The default: extract all claims, no attribution, no grounding. */
  public static ExtractionPolicy defaults() {
    return new ExtractionPolicy(
        ExtractionSalience.ALL, ExtractionAttribution.OFF, GroundingPolicy.OFF);
  }

  public ExtractionPolicy withSalience(ExtractionSalience salience) {
    return new ExtractionPolicy(salience, attribution, grounding);
  }

  public ExtractionPolicy withAttribution(ExtractionAttribution attribution) {
    return new ExtractionPolicy(salience, attribution, grounding);
  }

  public ExtractionPolicy withGrounding(GroundingPolicy grounding) {
    return new ExtractionPolicy(salience, attribution, grounding);
  }

  /** A one-line rendering for {@code /config}. */
  public String describe() {
    return "salience="
        + salience.name().toLowerCase()
        + " attribution="
        + attribution.name().toLowerCase()
        + (grounding != GroundingPolicy.OFF ? " grounding=" + grounding.name().toLowerCase() : "");
  }
}
