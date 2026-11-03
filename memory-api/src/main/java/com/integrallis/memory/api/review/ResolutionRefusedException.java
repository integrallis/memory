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
package com.integrallis.memory.api.review;

import java.io.Serial;

/**
 * A review resolution (#84), or an inferred record offered for review, that the scope's write
 * policy (#22) refuses for the authority it carries. The refusal is journalled REFUSED before this
 * is thrown, and nothing is written: an open item stays open.
 */
public final class ResolutionRefusedException extends IllegalStateException {

  @Serial private static final long serialVersionUID = 1L;

  public ResolutionRefusedException(String message) {
    super(message);
  }
}
