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
package com.integrallis.memory.security;

/** What a secured store does when admission finds PII in a candidate memory. */
public enum PiiHandling {
  /**
   * Store as-is, record what was found in metadata, and raise the record's sensitivity to
   * CONFIDENTIAL. The default: nothing is lost, and the finding travels with the memory.
   */
  ANNOTATE,
  /** Store with the PII replaced by type markers. Irreversible for this record. */
  REDACT,
  /** Refuse the memory entirely. */
  REJECT
}
