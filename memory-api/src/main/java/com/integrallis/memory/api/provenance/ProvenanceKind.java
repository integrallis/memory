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

import java.util.Locale;
import java.util.Map;

/**
 * How a memory's value says it came about (#59): stated by a writer, or produced by a computation
 * it carries an {@link Attestation} for.
 *
 * <p>This is the declaration, read from metadata. Whether a re-run reproduced the value is a
 * separate fact, recorded by a {@link Validator} as a verification and shown on a recalled copy
 * under {@link Validation#STATUS_KEY}: an attested memory nobody has checked is {@code ATTESTED}
 * with no validation, and one whose re-run disagreed is withheld from recall.
 */
public enum ProvenanceKind {

  /** Stated by its writer: a person, an agent, a model's extraction. The default. */
  ASSERTED,

  /** Carries an {@link Attestation}: the writer says a computation produced it. */
  ATTESTED;

  /** The kind a memory's metadata declares: attested exactly when it carries an attestation. */
  public static ProvenanceKind of(Map<String, String> metadata) {
    return Attestation.of(metadata).isPresent() ? ATTESTED : ASSERTED;
  }

  /** The kind as every surface writes it: lower case. */
  public String declared() {
    return name().toLowerCase(Locale.ROOT);
  }
}
