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
package com.integrallis.memory.api.admission;

/**
 * Observes admission decisions.
 *
 * <p>This is the library's only seam for external memory-governance machinery: whatever watches
 * admissions — metrics, audit, curation pipelines, review queues — implements this and learns what
 * was decided, in order. The library never learns what is on the other side, and with no governor
 * installed behaviour is identical to having none.
 */
@FunctionalInterface
public interface MemoryGovernor {

  void onAdmission(AdmissionDecision decision);

  /** The default: observe nothing. */
  static MemoryGovernor none() {
    return decision -> {};
  }
}
