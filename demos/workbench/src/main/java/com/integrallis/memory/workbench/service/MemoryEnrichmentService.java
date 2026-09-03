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
package com.integrallis.memory.workbench.service;

import com.integrallis.memory.workbench.compat.LLMEntityExtractor;
import com.integrallis.memory.workbench.compat.LLMTopicExtractor;
import com.integrallis.memory.workbench.compat.LongTermMemoryService;
import com.integrallis.memory.workbench.compat.MemoryRecord;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * Service to enrich existing memories with topics and entities.
 *
 * <p>This service can be triggered manually from the workbench to demonstrate background enrichment
 * processes.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryEnrichmentService {

  private final LongTermMemoryService longTermMemoryService;
  private final LLMTopicExtractor topicExtractor;
  private final LLMEntityExtractor entityExtractor;

  /**
   * Enrich all memories that don't have topics or entities extracted yet.
   *
   * @param namespace The namespace to enrich
   * @return Statistics about the enrichment
   */
  public Mono<EnrichmentStats> enrichAllMemories(String namespace) {
    long startTime = System.currentTimeMillis();
    AtomicInteger processed = new AtomicInteger(0);
    AtomicInteger enriched = new AtomicInteger(0);
    AtomicInteger topicsAdded = new AtomicInteger(0);
    AtomicInteger entitiesAdded = new AtomicInteger(0);

    log.info("Starting memory enrichment for namespace: {}", namespace);

    return longTermMemoryService
        .findByNamespace(namespace)
        .flatMap(
            memory -> {
              processed.incrementAndGet();
              return enrichMemory(memory)
                  .doOnNext(
                      enrichedMemory -> {
                        boolean wasEnriched = false;
                        if (!enrichedMemory.getTopics().isEmpty()
                            && (memory.getTopics() == null || memory.getTopics().isEmpty())) {
                          topicsAdded.addAndGet(enrichedMemory.getTopics().size());
                          wasEnriched = true;
                        }
                        if (!enrichedMemory.getEntities().isEmpty()
                            && (memory.getEntities() == null || memory.getEntities().isEmpty())) {
                          entitiesAdded.addAndGet(enrichedMemory.getEntities().size());
                          wasEnriched = true;
                        }
                        if (wasEnriched) {
                          enriched.incrementAndGet();
                        }
                      });
            },
            4) // Process 4 memories concurrently
        .then(
            Mono.fromCallable(
                () -> {
                  long duration = System.currentTimeMillis() - startTime;
                  return EnrichmentStats.builder()
                      .namespace(namespace)
                      .memoriesProcessed(processed.get())
                      .memoriesEnriched(enriched.get())
                      .topicsAdded(topicsAdded.get())
                      .entitiesAdded(entitiesAdded.get())
                      .durationMs(duration)
                      .build();
                }));
  }

  /**
   * Enrich a single memory with topics and entities.
   *
   * @param memory The memory to enrich
   * @return The enriched memory
   */
  public Mono<MemoryRecord> enrichMemory(MemoryRecord memory) {
    boolean needsTopics = memory.getTopics() == null || memory.getTopics().isEmpty();
    boolean needsEntities = memory.getEntities() == null || memory.getEntities().isEmpty();

    if (!needsTopics && !needsEntities) {
      return Mono.just(memory);
    }

    return Mono.fromCallable(
            () -> {
              List<String> newTopics = memory.getTopics();
              List<String> newEntities = memory.getEntities();

              if (needsTopics) {
                try {
                  newTopics = topicExtractor.extractTopics(memory.getText());
                  log.debug(
                      "Extracted {} topics for memory {}: {}",
                      newTopics.size(),
                      memory.getId(),
                      newTopics);
                } catch (Exception e) {
                  log.warn(
                      "Failed to extract topics for memory {}: {}", memory.getId(), e.getMessage());
                  newTopics = List.of();
                }
              }

              if (needsEntities) {
                try {
                  newEntities = entityExtractor.extractEntities(memory.getText());
                  log.debug(
                      "Extracted {} entities for memory {}: {}",
                      newEntities.size(),
                      memory.getId(),
                      newEntities);
                } catch (Exception e) {
                  log.warn(
                      "Failed to extract entities for memory {}: {}",
                      memory.getId(),
                      e.getMessage());
                  newEntities = List.of();
                }
              }

              // Update the memory in place
              memory.setTopics(newTopics);
              memory.setEntities(newEntities);
              return memory;
            })
        .flatMap(
            enrichedMemory ->
                longTermMemoryService.save(enrichedMemory).thenReturn(enrichedMemory));
  }

  /** Statistics about an enrichment run. */
  @Data
  @Builder
  public static class EnrichmentStats {
    private String namespace;
    private int memoriesProcessed;
    private int memoriesEnriched;
    private int topicsAdded;
    private int entitiesAdded;
    private long durationMs;

    public String toHtml() {
      return String.format(
          """
          <div class="operation-result success">
              <div class="operation-icon">&#9889;</div>
              <div class="operation-details">
                  <strong>Enrichment Complete</strong>
                  <ul>
                      <li>Processed: %d memories</li>
                      <li>Enriched: %d memories</li>
                      <li>Topics added: %d</li>
                      <li>Entities added: %d</li>
                      <li>Duration: %dms</li>
                  </ul>
              </div>
          </div>
          """,
          memoriesProcessed, memoriesEnriched, topicsAdded, entitiesAdded, durationMs);
    }
  }
}
