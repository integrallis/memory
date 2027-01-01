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
package com.integrallis.memory.server.realweights.fixtures;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.Tag;

/**
 * Shapes a real-weights tag can take, each a fixture that opens no weights: the split between
 * {@code test} and {@code realWeightsTest} is checked against them by {@code
 * verifyRealWeightsSplit}, which reads both tasks' results and requires each fixture to have run in
 * exactly the task {@code real-weights-fixtures.properties} names.
 */
public final class RealWeightsFixtures {

  /** The tag, as a constant a test might name it by. */
  public static final String REAL_WEIGHTS = "real-weights";

  private RealWeightsFixtures() {}

  /** A meta-annotation carrying the tag. */
  @Target({ElementType.TYPE, ElementType.METHOD})
  @Retention(RetentionPolicy.RUNTIME)
  @Tag("real-weights")
  public @interface RealWeights {}
}
