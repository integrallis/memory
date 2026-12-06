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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.PromotionResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;

/**
 * Memory's own actions, written into a Spring AI session's log as custom event types (#446). They
 * are not {@link EventType#MESSAGE} events, so they never enter the view a model is sent ({@code
 * EventFilter.active()} selects messages only) and are never searched; {@code getEvents} returns
 * them, in log order, beside the turns they belong to.
 */
public final class SessionMemoryEvents {

  /**
   * What recall put in front of the model for a call, written once the call has returned. Payload:
   * {@code query}, {@code scope} (the segment key recalled from) and {@code items}, each {@code
   * id}, {@code rank} (1-based, in prompt order) and {@code type}. The secured recall the advisor
   * runs answers records, not scores, so no score is carried.
   */
  public static final EventType RECALL = EventType.of("MEMORY.RECALL");

  /**
   * What promoting the session's working memory admitted to long-term memory. Payload: {@code
   * scope} and the promotion's counts, {@code admitted}, {@code duplicates}, {@code
   * contradictions}, {@code nearDuplicates}, {@code refused}, {@code leftStanding}, {@code
   * queuedForReview}, and {@code byType}. Promotion reports counts, not the ids it admitted.
   */
  public static final EventType ADMIT = EventType.of("MEMORY.ADMIT");

  private SessionMemoryEvents() {}

  static SessionEvent recall(
      String sessionId, MemoryScope scope, String query, List<MemoryRecord> injected) {
    var items = new ArrayList<Map<String, Object>>(injected.size());
    for (int i = 0; i < injected.size(); i++) {
      var record = injected.get(i);
      var item = new LinkedHashMap<String, Object>();
      item.put("id", record.id());
      item.put("rank", i + 1);
      item.put("type", record.typeId());
      items.add(item);
    }
    return SessionEvent.builder()
        .sessionId(sessionId)
        .type(RECALL)
        .payload("query", query)
        .payload("scope", scope.segmentKey())
        .payload("items", items)
        .build();
  }

  static SessionEvent admit(String sessionId, MemoryScope scope, PromotionResult result) {
    return SessionEvent.builder()
        .sessionId(sessionId)
        .type(ADMIT)
        .payload("scope", scope.segmentKey())
        .payload("admitted", result.admitted())
        .payload("duplicates", result.duplicates())
        .payload("contradictions", result.contradictions())
        .payload("nearDuplicates", result.nearDuplicates())
        .payload("refused", result.refused())
        .payload("leftStanding", result.leftStanding())
        .payload("queuedForReview", result.queuedForReview())
        .payload("byType", Map.copyOf(result.byTypeId()))
        .build();
  }
}
