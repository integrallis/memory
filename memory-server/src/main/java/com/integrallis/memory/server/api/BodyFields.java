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
 * How a request-body record treats a field it does not apply (#244, option C), enforced by {@link
 * BodyFieldsAdvice}. A field is unknown when the record has no component of that name.
 *
 * <ul>
 *   <li>{@code strict}: an unknown field is a 400 naming it. For the destructive and admin routes,
 *       which must never guess.
 *   <li>Otherwise the request proceeds, and every unknown field, plus every field in {@link
 *       #ignored()} the body names, is reported in the {@value BodyFieldsAdvice#HEADER} response
 *       header and in the response message. For search and store, which the reference harnesses
 *       call with fields of their own.
 * </ul>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface BodyFields {

  /** Refuse an unknown field rather than report it. */
  boolean strict();

  /** Components the record binds but the route does not apply, reported when a body names them. */
  String[] ignored() default {};
}
