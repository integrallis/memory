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
package com.integrallis.memory.api.temporal;

import java.util.List;
import java.util.Map;

/**
 * Opt-in structured temporal evidence, separate from legacy free-form memory admission.
 *
 * <p>The application authenticates source principals and validates metadata before calling this
 * low-level interface. Evidence contains id, source, text, recorded_at and extractable key/value,
 * effective interval, metadata_status and supersedes fields. Invalid extractable fields are kept
 * pending. Maps use immutable JSON-compatible values so malformed proposed metadata remains
 * auditable. This interface performs no extraction, model inference, framework authentication or
 * agent action.
 */
public interface StructuredMemory {
  /** Atomically append evidence; identical event retries return replay receipts. */
  List<Map<String, Object>> ingestEvents(List<Map<String, Object>> events);

  /**
   * Append bounded, explicitly authorized review resolutions; rejected resolutions remain audited.
   */
  List<Map<String, Object>> resolvePending(List<Map<String, Object>> resolutions);

  /** Retrieve with caller-supplied embedding vectors keyed by exact source and question text. */
  Map<String, Object> retrieve(TemporalQuery query, Map<String, double[]> vectors);

  /** An immutable audit snapshot, including pending evidence and resolution operations. */
  Map<String, Object> snapshot();

  /** Accepted evidence only; validity and knowledge filtering occurs during retrieval. */
  List<Map<String, Object>> acceptedEvents();
}
