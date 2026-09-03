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
package com.integrallis.memory.api.inference;

import java.util.List;

/**
 * Condenses several texts into one, under an instruction.
 *
 * <p>The consolidation tier is model-agnostic on purpose: a local model, a hosted model, or a
 * deliberating pipeline all fit behind this one method, and which of them earns the default is a
 * benchmark's decision, not an assumption.
 */
public interface Summarizer {

  /**
   * @param texts the source texts, in order
   * @param instruction what kind of condensation is wanted (e.g. "plot and characters, ~300 words")
   * @return the summary text
   */
  String summarize(List<String> texts, String instruction);
}
