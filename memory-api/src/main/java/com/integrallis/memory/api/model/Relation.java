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
package com.integrallis.memory.api.model;

import com.integrallis.memory.api.temporal.TemporalValidity;
import java.time.Instant;
import java.util.Objects;

/**
 * A bi-temporal subject–predicate–object fact — the atom of the knowledge graph.
 *
 * <p>{@code weight} is the edge strength used by graph ranking (e.g. a {@code protagonist_in} edge
 * may weigh more than a generic mention); it is non-negative and finite. {@link #validity()}
 * carries the fact's two timelines, so a contradiction closes the prior edge's window instead of
 * deleting it. Contradictions are grouped by {@link #subjectPredicateKey()}: two relations with the
 * same subject and predicate but a different object disagree (refactor-plan §6.1/§6.2).
 *
 * @param subject the source node label; non-blank
 * @param predicate the relationship type; non-blank
 * @param object the target node label; non-blank
 * @param weight edge strength; non-negative and finite
 * @param validity the fact's bi-temporal validity window
 */
public record Relation(
    String subject, String predicate, String object, double weight, TemporalValidity validity) {

  // The ASCII unit separator (0x1F): will not occur in ordinary labels, so composed keys stay
  // unambiguous across part boundaries (subject "a b" + predicate "c" must not collide with
  // "a" + "b c").
  private static final char SEP = (char) 0x1F;

  public Relation {
    subject = requireNonBlank(subject, "subject");
    predicate = requireNonBlank(predicate, "predicate");
    object = requireNonBlank(object, "object");
    if (!Double.isFinite(weight) || weight < 0.0) {
      throw new IllegalArgumentException("weight must be non-negative and finite: " + weight);
    }
    Objects.requireNonNull(validity, "validity");
  }

  /** Creates a relation with unit weight, valid and current from {@code now} onward. */
  public static Relation of(String subject, String predicate, String object, Instant now) {
    Objects.requireNonNull(now, "now");
    return new Relation(subject, predicate, object, 1.0, TemporalValidity.startingAt(now, now));
  }

  /** Whether the fact was true in the world at {@code eventTime}. */
  public boolean isValidAt(Instant eventTime) {
    return validity.isValidAt(eventTime);
  }

  /** Returns a copy whose validity is closed at {@code at} (see {@link TemporalValidity}). */
  public Relation invalidate(Instant at) {
    return new Relation(subject, predicate, object, weight, validity.invalidate(at));
  }

  /** Returns a copy with a different edge weight. */
  public Relation withWeight(double newWeight) {
    return new Relation(subject, predicate, object, newWeight, validity);
  }

  /** Grouping key for contradiction detection: subject and predicate, ignoring the object. */
  public String subjectPredicateKey() {
    return subject + SEP + predicate;
  }

  /** Full identity of the fact: subject, predicate, and object. */
  public String key() {
    return subject + SEP + predicate + SEP + object;
  }

  private static String requireNonBlank(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
    return value;
  }
}
