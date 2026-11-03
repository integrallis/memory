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
package com.integrallis.memory.core.dreaming;

import com.integrallis.memory.api.provenance.WriteAuthority;
import java.util.List;
import java.util.Objects;

/**
 * Why a dreaming job proposes a change (#27): which stage proposed it, what it read, what it
 * concluded, and under whose authority.
 *
 * <p>Together with the {@link Change#operation()} it explains, this is the deliberation record the
 * issue asks every change to carry. It exists so that a proposal can be reviewed rather than only
 * accepted: a reviewer reads the rationale against the cited inputs, and an auditor reads from it
 * which stage earned each change (#28 measures stages one at a time, and a change attributable to
 * no stage cannot be ablated).
 *
 * <p>The authority is always {@link WriteAuthority#CONSOLIDATION}: a dreaming job is this system's
 * own consolidation, and a change stamped with any other authority would let the job write as a
 * person or an agent. Anything else is refused at construction.
 *
 * @param stage the name of the stage that proposed the change; non-blank
 * @param inputs what the stage read to decide it; at least one, copied
 * @param rationale the stage's reason, in words a reviewer can check against the inputs; non-blank
 * @param authority always {@link WriteAuthority#CONSOLIDATION}
 */
public record Deliberation(
    String stage, List<Citation> inputs, String rationale, WriteAuthority authority) {

  public Deliberation {
    stage = requireNonBlank(stage, "stage");
    inputs = List.copyOf(inputs);
    rationale = requireNonBlank(rationale, "rationale");
    Objects.requireNonNull(authority, "authority");
    if (inputs.isEmpty()) {
      throw new IllegalArgumentException(
          "a deliberation must cite at least one input; a change that rests on nothing cannot be"
              + " reviewed");
    }
    if (authority != WriteAuthority.CONSOLIDATION) {
      throw new IllegalArgumentException(
          "a dreaming change carries CONSOLIDATION authority, not " + authority);
    }
  }

  /** A deliberation under {@link WriteAuthority#CONSOLIDATION}, the only authority it may carry. */
  public static Deliberation of(String stage, List<Citation> inputs, String rationale) {
    return new Deliberation(stage, inputs, rationale, WriteAuthority.CONSOLIDATION);
  }

  private static String requireNonBlank(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }
}
