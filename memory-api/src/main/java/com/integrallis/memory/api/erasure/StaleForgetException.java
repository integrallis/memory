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
import java.util.Objects;

/**
 * A forget's apply refused because the segment moved since its dry run (#85): an admission,
 * supersession, retirement, verification, erasure or another forget landed in between, so the
 * preview no longer describes what would be retired. Nothing was changed; the preview is spent, and
 * the caller previews again against the current state.
 */
public final class StaleForgetException extends IllegalStateException {

  @Serial private static final long serialVersionUID = 1L;

  private final String previewId;
  private final String expectedState;
  private final String currentState;

  public StaleForgetException(String previewId, String expectedState, String currentState) {
    super(
        "segment moved since dry run "
            + Objects.requireNonNull(previewId, "previewId")
            + ": previewed at state "
            + Objects.requireNonNull(expectedState, "expectedState")
            + ", now "
            + Objects.requireNonNull(currentState, "currentState")
            + "; nothing was forgotten, preview the forget again");
    this.previewId = previewId;
    this.expectedState = expectedState;
    this.currentState = currentState;
  }

  /** The dry run whose apply was refused. */
  public String previewId() {
    return previewId;
  }

  /** The segment state hash the dry run was taken at. */
  public String expectedState() {
    return expectedState;
  }

  /** The segment state hash when the apply was refused, which a new dry run would be taken at. */
  public String currentState() {
    return currentState;
  }
}
