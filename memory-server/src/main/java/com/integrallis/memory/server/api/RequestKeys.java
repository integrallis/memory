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
package com.integrallis.memory.server.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The keys a {@code @RequestBody Map} takes (#471), enforced by {@link BodyFieldsAdvice}: a key not
 * listed is a 400 naming it. A map body has no record components to check against, so it declares
 * its keys here; {@code UnknownRequestFieldsHttpTest} fails when a route binds a map without this
 * annotation, so a new route cannot quietly accept anything.
 *
 * <p>A route whose keys depend on something only the handler knows (a tool's declared parameters, a
 * document contract) names that check in {@link #checkedBy()} instead, and the handler refuses an
 * unknown key itself, naming it.
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface RequestKeys {

  /** The keys the body may carry. */
  String[] value() default {};

  /** Where the handler checks the keys itself, when {@link #value()} cannot list them. */
  String checkedBy() default "";

  /**
   * Whether the keys the {@link #checkedBy()} handler takes include {@code userId}, the partition
   * (#457). Such a route also takes {@code scope} and {@code actingFor}, read for it by {@link
   * BodyFieldsAdvice} as on every route whose {@link #value()} lists {@code userId}.
   */
  boolean partition() default false;
}
