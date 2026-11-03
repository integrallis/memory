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
import com.integrallis.memory.api.provenance.Validation;
import com.integrallis.memory.api.provenance.Validator;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Checks a claim against an application-supplied lookup (#25): the key is {@code
 * subject.predicate}, the claim's value is its {@code object}. The lookup agreeing confirms, a
 * different value refutes, no value (or a memory that is not a claim) is unresolvable.
 */
public final class KeyValueValidator implements Validator {

  private final String id;
  private final Function<String, Optional<String>> lookup;

  public KeyValueValidator(String id, Function<String, Optional<String>> lookup) {
    this.id = Objects.requireNonNull(id, "id");
    this.lookup = Objects.requireNonNull(lookup, "lookup");
  }

  @Override
  public String id() {
    return id;
  }

  @Override
  public Validation validate(MemoryRecord record, Instant now) {
    var subject = record.metadata().get("subject");
    var predicate = record.metadata().get("predicate");
    var object = record.metadata().get("object");
    if (subject == null || predicate == null || object == null) {
      return new Validation(
          Validation.Outcome.UNRESOLVABLE, "not a subject-predicate-object claim");
    }
    var key = subject + "." + predicate;
    Optional<String> truth;
    try {
      truth = lookup.apply(key);
    } catch (RuntimeException e) {
      return new Validation(
          Validation.Outcome.UNRESOLVABLE, key + " lookup failed: " + e.getMessage());
    }
    if (truth.isEmpty()) {
      return new Validation(Validation.Outcome.UNRESOLVABLE, key + " is not in " + id);
    }
    return truth.get().equals(object)
        ? new Validation(Validation.Outcome.CONFIRMED, key + " = " + object)
        : new Validation(
            Validation.Outcome.REFUTED, key + " is " + truth.get() + ", not " + object);
  }
}
