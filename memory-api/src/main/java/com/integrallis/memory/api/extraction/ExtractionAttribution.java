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
package com.integrallis.memory.api.extraction;

/**
 * Whether extracted records carry speaker attribution and trust discounting (#269).
 *
 * <ul>
 *   <li>{@code OFF} — no attribution metadata; the default.
 *   <li>{@code RECORD} — {@code assertedBy} metadata on every extracted record (document or session
 *       origin), with no behaviour change.
 *   <li>{@code DISCOUNT} — assistant-originated claims are stored at {@code REPORTED} trust, so
 *       they cannot supersede a user's claim through the existing trust gate.
 * </ul>
 */
public enum ExtractionAttribution {
  OFF,
  RECORD,
  DISCOUNT
}
