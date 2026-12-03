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
package com.integrallis.memory.inference;

import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.models.decisions.Choice;
import com.integrallis.models.decisions.Verdict;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import org.modeljars.ModelJarDecisionRuntime;
import org.modeljars.ModelJars;

/**
 * The typed decision gate (#69) on a local ModelJars model: one closed question per candidate and
 * incumbent, answered by {@link ModelJarDecisionRuntime} as a probability over exactly three
 * outcomes, with no generation to parse.
 *
 * <p>The confidence handed to the store is the probability of the winning outcome, which is what
 * Graphiti's 0.7 and 0.8 thresholds are stated over; {@link Verdict#confidence()} is an entropy
 * measure and is not used. Whether that probability is calibrated is not known: no calibration set
 * has been run against this question (#33's gate), so the thresholds act on an uncalibrated number
 * and the stage is off by default.
 *
 * <p>The runtime serves a generative, generation-qualified model in constrained mode. A
 * typed-decision model such as Laya is refused by that runtime ({@code ModelJars
 * .requireGenerativeModel}) and needs another route; it is not offered here.
 */
public final class LocalDecisionGate implements TypedDecisionGate, AutoCloseable {

  /** The labels, in the order the answer's probabilities come back. */
  static final List<String> LABELS = List.of("duplicate", "contradicts", "new");

  /** The question every candidate is asked against its incumbent. */
  static final Choice QUESTION =
      new Choice(
          "The JSON object holds two memories about the same subject and relation: \"existing\""
              + " is stored, \"new\" is arriving. Is the new memory a duplicate of the existing"
              + " one, does it contradict it, or does it add something new beside it?",
          LABELS,
          Map.of(
              "duplicate", "states the same fact as the existing memory, perhaps in other words",
              "contradicts", "states a different value that cannot hold at the same time",
              "new", "states a fact that can hold together with the existing one"));

  private final String coordinate;
  private final ModelJarDecisionRuntime runtime;
  private final java.time.Duration maxWait;
  private final AtomicLong calls = new AtomicLong();

  /**
   * One runtime, used by one classification at a time: ModelJars does not document {@link
   * ModelJarDecisionRuntime} as safe for concurrent calls, so they are serialised, and a caller
   * waits for its turn at most {@code maxWait} (the store's gate timeout) before giving up.
   */
  private final java.util.concurrent.locks.ReentrantLock turn =
      new java.util.concurrent.locks.ReentrantLock(true);

  private LocalDecisionGate(
      String coordinate, ModelJarDecisionRuntime runtime, java.time.Duration maxWait) {
    this.coordinate = coordinate;
    this.runtime = runtime;
    this.maxWait = maxWait;
  }

  /**
   * Opens {@code modeljars:<marker coordinate>} or the bare coordinate, waiting at most {@code
   * maxWait} for the runtime when another classification holds it.
   */
  public static LocalDecisionGate open(String configured, java.time.Duration maxWait) {
    Objects.requireNonNull(configured, "configured");
    Objects.requireNonNull(maxWait, "maxWait");
    var coordinate =
        configured.startsWith(LocalChatModel.PREFIX)
            ? configured.substring(LocalChatModel.PREFIX.length())
            : configured;
    return new LocalDecisionGate(coordinate, ModelJars.openDecisionRuntime(coordinate), maxWait);
  }

  /**
   * The evidence the question is asked about, as one JSON object with the incumbent under {@code
   * existing} and the candidate under {@code new}, each a JSON string: a memory whose text writes
   * {@code \nNEW:} or a closing quote stays inside its own string and cannot pose as the other
   * (#456 review).
   */
  static String state(MemoryRecord candidate, MemoryRecord incumbent) {
    return "{\"existing\": "
        + jsonString(incumbent.content().strip())
        + ", \"new\": "
        + jsonString(candidate.content().strip())
        + "}";
  }

  /** {@code text} as a JSON string literal (RFC 8259 escaping). */
  static String jsonString(String text) {
    var out = new StringBuilder(text.length() + 2).append('"');
    for (var i = 0; i < text.length(); i++) {
      var c = text.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20) {
            out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    return out.append('"').toString();
  }

  /** The store's result for a verdict: its winner, with the winner's probability. */
  static Result resultOf(Verdict verdict) {
    var winner = verdict.winner();
    var decision =
        switch (winner) {
          case "duplicate" -> Decision.DUPLICATE;
          case "contradicts" -> Decision.CONTRADICTS;
          case "new" -> Decision.NEW;
          default -> throw new IllegalStateException("unexpected outcome " + winner);
        };
    return new Result(decision, Math.clamp(verdict.probabilityOf(winner), 0.0, 1.0));
  }

  @Override
  public Result classify(MemoryRecord candidate, MemoryRecord incumbent) {
    Objects.requireNonNull(candidate, "candidate");
    Objects.requireNonNull(incumbent, "incumbent");
    Verdict verdict;
    try {
      if (!turn.tryLock(maxWait.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS)) {
        throw new IllegalStateException("decision runtime busy for longer than " + maxWait);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted waiting for the decision runtime", e);
    }
    try {
      verdict = runtime.decide(QUESTION, state(candidate, incumbent));
    } finally {
      turn.unlock();
    }
    calls.incrementAndGet();
    return resultOf(verdict);
  }

  /** What answers: {@code modeljars:<coordinate>}. */
  public String id() {
    return LocalChatModel.PREFIX + coordinate;
  }

  /** {@code modeljars/<backend>}, from the qualification ModelJars selected the runtime by. */
  public String route() {
    return "modeljars/" + runtime.executionQualification().backend();
  }

  /** Classifications answered since this gate opened. */
  public long calls() {
    return calls.get();
  }

  @Override
  public void close() {
    runtime.close();
  }
}
