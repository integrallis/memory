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
 * Fields a request-body record binds but its route does not apply (#244), reported in the {@value
 * BodyFieldsAdvice#HEADER} response header and in the response message when a body names them. For
 * search, which the reference harnesses call with fields of their own.
 *
 * <p>A field the record has no component for is refused with a 400 naming it on every route, with
 * or without this annotation (#471); this annotation only lists the components that are bound and
 * not applied.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface BodyFields {

  /** Components the record binds but the route does not apply, reported when a body names them. */
  String[] ignored() default {};
}
