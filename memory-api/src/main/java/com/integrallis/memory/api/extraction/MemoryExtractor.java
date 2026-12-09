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

import com.integrallis.memory.api.model.MemoryMessage;
import java.time.Instant;
import java.util.List;

/**
 * Finds the memories worth keeping in a stretch of conversation.
 *
 * <p>An SPI because what does the finding varies — an in-process model, a routed frontier model, a
 * rule-based extractor in tests — while the pipeline around it (what is consumed, how results are
 * staged, dedup, contradiction handling) never does.
 *
 * <p>An extractor returning nothing is a correct answer: most small talk contains nothing worth
 * remembering, and inventing memories to have something to return is the failure mode.
 *
 * <p>Each memory returned should name the turns it came from ({@link
 * ExtractedMemory#sourceTurnIds()}). One that names none is attributed to every turn the pass was
 * offered, so forgetting any of them reaches it, and it is retired only when all of them are
 * forgotten.
 *
 * <p>An extractor that makes a call per turn and fails part way may throw {@link
 * PartialExtractionException} with what the turns it finished yielded: the pipeline commits those
 * turns (consumed, their memories staged), leaves the rest unconsumed for the next pass, and
 * rethrows the cause. Any other exception fails the pass with nothing committed and every offered
 * turn left unconsumed.
 */
@FunctionalInterface
public interface MemoryExtractor {

  /**
   * @param messages the conversation turns to consider, in order
   * @param now the extraction instant, for resolving relative time expressions
   */
  List<ExtractedMemory> extract(List<MemoryMessage> messages, Instant now);
}
