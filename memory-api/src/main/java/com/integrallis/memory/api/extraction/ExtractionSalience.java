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
 * Whether the extractor keeps every factual claim or only salient ones (#269).
 *
 * <ul>
 *   <li>{@code ALL} — every factual claim in the text (the document-path default).
 *   <li>{@code WORTH_REMEMBERING} — only what is worth remembering later (the session-path rule,
 *       added to the document path as a comparison arm).
 * </ul>
 */
public enum ExtractionSalience {
  ALL,
  WORTH_REMEMBERING
}
