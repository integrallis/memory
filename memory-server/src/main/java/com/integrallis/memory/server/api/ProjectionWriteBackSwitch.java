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

  private final boolean enabled;

  public ProjectionWriteBackSwitch(
      @Value("${memory.server.projection.write-back:false}") boolean enabled) {
    this.enabled = enabled;
  }

  /** Whether a sync admits the files' edits on this server. */
  public boolean enabled() {
    return enabled;
  }
}
