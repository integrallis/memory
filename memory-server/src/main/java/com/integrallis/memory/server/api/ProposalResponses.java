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

import com.integrallis.memory.facade.ProposalReview;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One wire shape for changes completed by either proposal acceptance route. */
final class ProposalResponses {
  private ProposalResponses() {}

  static List<Map<String, Object>> applied(List<ProposalReview.Applied> changes) {
    var applied = new ArrayList<Map<String, Object>>();
    for (var each : changes) {
      var line = new LinkedHashMap<String, Object>();
      line.put("index", each.index());
      line.put("op", each.operation().name());
      each.target().ifPresent(t -> line.put("target", t));
      each.recordId().ifPresent(r -> line.put("record", r));
      line.put("outcome", each.outcome());
      applied.add(line);
    }
    return applied;
  }

  static ApiResponse<Map<String, Object>> incomplete(
      ProposalReview.AcceptanceIncompleteException failure) {
    return new ApiResponse<>(
        false,
        Map.of("status", "incomplete", "applied", applied(failure.applied())),
        null,
        failure.getMessage(),
        Instant.now());
  }
}
