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

import com.integrallis.memory.api.model.MemoryRecord;
import java.time.Instant;

/**
 * Checks a memory against a source of truth before it is used (#25), beside {@code Reranker}.
 *
 * <p>A coding agent's memory cites a code location and is checked against it before it is applied;
 * an enterprise fact is checked against its system of record before it is injected. Installed, the
 * recall path asks the validator about every memory it is about to hand out: a refuted one is
 * withheld, an unresolvable one is handed out with its status visible, and every outcome is
 * recorded on the memory as a {@link Verification} under {@link #id()}. Off by default, because a
 * check on read is a write on read, and a measurement taken with it on is not the same measurement.
 */
public interface Validator {

  /** The identity verifications are recorded under, and {@code /config} reports. */
  String id();

  /**
   * Checks one memory. Must not throw for a memory it cannot judge: that is {@link
   * Validation.Outcome#UNRESOLVABLE}, with the reason as evidence.
   */
  Validation validate(MemoryRecord record, Instant now);
}
