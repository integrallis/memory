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
package com.integrallis.memory.spring.ai.session;

import com.integrallis.memory.facade.Memory;
import java.util.Objects;

/**
 * Makes every erasure of a memory reach its Spring AI session log (#445 review): installed, an
 * erasure of a segment, through any surface, deletes the sessions of this repository that belong to
 * it ({@link MemorySessionRepository#eraseSegment}) and compacts the store, so their words leave
 * the disk, inside the same erasure ({@link Memory#addErasureStep}). The auto-configuration
 * installs it; an application assembling the pieces itself calls {@link #install}.
 */
public final class SessionErasure {

  private final MemorySessionRepository repository;
  private final String defaultSubject;

  private SessionErasure(MemorySessionRepository repository, String defaultSubject) {
    this.repository = repository;
    this.defaultSubject = defaultSubject;
  }

  /**
   * Adds the step to {@code memory}'s erasures.
   *
   * @param defaultSubject the subject a session that names no principal belongs to
   */
  public static SessionErasure install(
      Memory memory, MemorySessionRepository repository, String defaultSubject) {
    Objects.requireNonNull(memory, "memory");
    var erasure =
        new SessionErasure(
            Objects.requireNonNull(repository, "repository"),
            Objects.requireNonNull(defaultSubject, "defaultSubject"));
    memory.addErasureStep(
        certificate -> erasure.repository.eraseSegment(certificate.segment(), defaultSubject));
    return erasure;
  }

  /** The subject a session that names no principal is erased with. */
  public String defaultSubject() {
    return defaultSubject;
  }
}
