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

import java.io.Serial;

/**
 * A forget's apply that the segment's write policy (#22) refuses for the authority it carries
 * (#85). A forget closes memories, which the policy grants as supersession, so the authority must
 * be one that may supersede in the segment; with no authority, only a permissive policy lets it
 * through. The refusal is journalled REFUSED before this is thrown, and nothing is retired.
 */
public final class ForgetRefusedException extends RuntimeException {

  @Serial private static final long serialVersionUID = 1L;

  public ForgetRefusedException(String message) {
    super(message);
  }
}
