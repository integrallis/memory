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

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * {@code memory.server.projection.write-back} (#15): whether {@code POST /api/v1/projection/sync}
 * admits a projection's edited files. Off by default: with it off the route answers 409 and writes
 * nothing, and the read-only projection routes are unchanged. Turning a directory of files into
 * admissions is a write surface an operator opts into, and its effect on retrieval is unmeasured.
 * The route and {@code /api/v1/config} both read this bean, so they cannot disagree.
 */
@Component
public class ProjectionWriteBackSwitch {

  static final String PROPERTY = "memory.server.projection.write-back";

  static final String MAX_FILES_PROPERTY = "memory.server.projection.max-files";

  private final boolean enabled;
  private final int maxFiles;

  public ProjectionWriteBackSwitch(
      @Value("${memory.server.projection.write-back:false}") boolean enabled,
      @Value("${memory.server.projection.max-files:20000}") int maxFiles) {
    if (maxFiles < 1) {
      throw new IllegalStateException(MAX_FILES_PROPERTY + " must be at least 1, not " + maxFiles);
    }
    this.enabled = enabled;
    this.maxFiles = maxFiles;
  }

  /**
   * The most files one sync may send (review of #606), as {@code okf.max-files} bounds an import:
   * every file is written to a temporary directory and read back, so a larger request is answered
   * 413 before anything is written.
   */
  public int maxFiles() {
    return maxFiles;
  }

  /** Whether a sync admits the files' edits on this server. */
  public boolean enabled() {
    return enabled;
  }
}
