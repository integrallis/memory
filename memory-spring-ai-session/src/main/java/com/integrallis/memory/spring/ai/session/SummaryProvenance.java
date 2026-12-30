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

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.compaction.CompactionBoundary;

/** Copies summary producer labels to the corresponding boundary; labels never grant authority. */
final class SummaryProvenance {
  private SummaryProvenance() {}

  static List<SessionEvent> annotate(List<SessionEvent> events) {
    var byId = new HashMap<String, SessionEvent>();
    events.forEach(event -> byId.put(event.getId(), event));
    return events.stream().map(event -> boundary(event, byId)).toList();
  }

  private static SessionEvent boundary(SessionEvent event, Map<String, SessionEvent> byId) {
    if (!event.getType().equals(EventType.COMPACTION)) return event;
    var ids = event.getPayload().get(CompactionBoundary.PAYLOAD_SUMMARY);
    if (!(ids instanceof List<?> summaryIds)) return event;
    Map<String, Object> producer = null;
    for (var id : summaryIds) {
      if (!(id instanceof String key)) return event;
      var summary = byId.get(key);
      if (summary == null
          || !summary.isSynthetic()
          || !summary.getSessionId().equals(event.getSessionId())
          || !event
              .getId()
              .equals(summary.getMetadata().get(SessionEvent.METADATA_COMPACTION_ID))) {
        return event;
      }
      if (!summary.hasMessage() || summary.getMessageType() != MessageType.ASSISTANT) continue;
      var metadata = summary.getMessage().getMetadata();
      if (!(metadata.get(LocalSessionSummarizer.MODEL) instanceof String model)
          || !model.startsWith("modeljars:")
          || !(metadata.get(LocalSessionSummarizer.ROUTE) instanceof String route)) return event;
      var found =
          Map.<String, Object>of(
              LocalSessionSummarizer.MODEL, model, LocalSessionSummarizer.ROUTE, route);
      if (producer != null && !producer.equals(found)) return event;
      producer = found;
    }
    if (producer == null) return event;
    var metadata = new LinkedHashMap<>(event.getMetadata());
    metadata.putAll(producer);
    return SessionEvent.builder()
        .id(event.getId())
        .sessionId(event.getSessionId())
        .timestamp(event.getTimestamp())
        .type(event.getType())
        .payload(event.getPayload())
        .metadata(metadata)
        .build();
  }
}
