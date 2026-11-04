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
package com.integrallis.memory.api.erasure;

import com.integrallis.memory.api.model.MemoryRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;

/**
 * Which memories a scoped forget selects (#85): by type, by predicate, by the window in which they
 * were recorded, or any combination (all given conditions must hold). A dry run lists at most
 * {@link #CAP} of the matches; an apply retires only ids a dry run listed.
 */
public record ForgetSelector(
    Optional<String> typeId,
    Optional<String> predicate,
    Optional<Instant> recordedFrom,
    Optional<Instant> recordedTo) {

  /** The most ids one dry run lists, and so the most one apply can retire. */
  public static final int CAP = 100;

  public ForgetSelector {
    Objects.requireNonNull(typeId, "typeId");
    Objects.requireNonNull(predicate, "predicate");
    Objects.requireNonNull(recordedFrom, "recordedFrom");
    Objects.requireNonNull(recordedTo, "recordedTo");
    if (typeId.isEmpty() && predicate.isEmpty() && recordedFrom.isEmpty() && recordedTo.isEmpty()) {
      throw new IllegalArgumentException(
          "a forget selector needs at least one condition; forgetting a whole segment is erasure");
    }
  }

  public static ForgetSelector ofType(String typeId) {
    return new ForgetSelector(
        Optional.of(typeId), Optional.empty(), Optional.empty(), Optional.empty());
  }

  public static ForgetSelector ofPredicate(String predicate) {
    return new ForgetSelector(
        Optional.empty(), Optional.of(predicate), Optional.empty(), Optional.empty());
  }

  public static ForgetSelector recordedBetween(Instant from, Instant to) {
    return new ForgetSelector(
        Optional.empty(), Optional.empty(), Optional.of(from), Optional.of(to));
  }

  /** Whether a memory is selected. The window is inclusive at both ends. */
  public boolean matches(MemoryRecord record) {
    var recorded = record.validity().recordedAt();
    return typeId.map(record.typeId()::equals).orElse(true)
        && predicate.map(p -> p.equals(record.metadata().get("predicate"))).orElse(true)
        && recordedFrom.map(from -> !recorded.isBefore(from)).orElse(true)
        && recordedTo.map(to -> !recorded.isAfter(to)).orElse(true);
  }

  /** {@code type=episodic predicate=employer from=... to=...}, the terms a certificate names. */
  public String describe() {
    var parts = new ArrayList<String>();
    typeId.ifPresent(t -> parts.add("type=" + t));
    predicate.ifPresent(p -> parts.add("predicate=" + p));
    recordedFrom.ifPresent(f -> parts.add("from=" + f));
    recordedTo.ifPresent(t -> parts.add("to=" + t));
    return String.join(" ", parts);
  }
}
