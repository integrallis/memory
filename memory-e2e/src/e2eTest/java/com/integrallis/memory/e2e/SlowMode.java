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

/**
 * Which scenarios marked {@code slow} a run includes, from {@code -Pe2e.slow} ({@link
 * E2eSettings#slowMode()}).
 */
enum SlowMode {
  /** {@code false}, the default: slow scenarios are listed, and reported as skipped. */
  SKIP,
  /** {@code true}: slow scenarios run with the rest. */
  INCLUDE,
  /**
   * {@code only}: slow scenarios are the whole run. The nightly slow workflow passes it, so every
   * scenario it reports is a slow one and a skip in its results is a failure.
   */
  ONLY;

  /** {@code false}, {@code true} or {@code only}; anything else is refused, never read as false. */
  static SlowMode parse(String value) {
    return switch (value) {
      case "false" -> SKIP;
      case "true" -> INCLUDE;
      case "only" -> ONLY;
      default ->
          throw new IllegalArgumentException(
              "-Pe2e.slow takes false, true or only, not '" + value + "'");
    };
  }

  /** Whether the scenario is part of the run at all (listed, run or reported skipped). */
  boolean selects(Scenario scenario) {
    return this != ONLY || scenario.slow().isPresent();
  }

  /** Whether a selected scenario runs rather than being reported as skipped for being slow. */
  boolean runs(Scenario scenario) {
    return this != SKIP || scenario.slow().isEmpty();
  }
}
