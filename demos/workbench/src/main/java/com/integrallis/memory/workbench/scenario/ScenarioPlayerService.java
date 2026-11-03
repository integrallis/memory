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
package com.integrallis.memory.workbench.scenario;

import com.integrallis.memory.workbench.compat.MemoryRecord;
import com.integrallis.memory.workbench.compat.MemoryRetrieverService;
import com.integrallis.memory.workbench.compat.MemoryTypeRegistry;
import com.integrallis.memory.workbench.compat.SearchRequest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Service for executing demo scenarios.
 *
 * <p>Executes predefined scenario steps, storing memories and performing searches while tracking
 * results for UI display.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ScenarioPlayerService {

  private final PredefinedScenarios predefinedScenarios;
  private final MemoryTypeRegistry memoryRegistry;
  private final MemoryRetrieverService retrieverService;
  private final ChatModel chatModel;
  private final com.integrallis.memory.workbench.MemoryRig memoryRig;

  /** System prompt for synthesizing answers from retrieved memories. */
  private static final String SYNTHESIS_PROMPT =
      """
      You are an AI assistant helping answer questions based on organizational knowledge.

      The user has asked: "%s"

      Here are the relevant memories retrieved from the knowledge base:
      ---
      %s
      ---

      Instructions:
      1. Answer the user's question based on the retrieved memories
      2. IMPORTANT: If the memories contain conflicting or contradictory guidance, you MUST:
         - Clearly inform the user that there is conflicting information
         - Present BOTH perspectives, citing who said what (include their role/authority if known)
         - Note which source has higher authority if that information is available
         - Do NOT silently pick one answer - let the user see the conflict
      3. If no relevant memories were found, say so

      Provide a helpful, concise response.
      """;

  // Track created memories for cleanup
  private final List<String> createdMemoryIds = new CopyOnWriteArrayList<>();

  /**
   * Executes a scenario by ID and returns a stream of results.
   *
   * @param scenarioId the scenario to execute
   * @return flux of execution results, one per step
   */
  public Flux<ScenarioExecutionResult> executeScenario(String scenarioId) {
    return executeScenarioWithActorFilter(scenarioId, null);
  }

  /**
   * Executes a scenario by ID with filtering of search results to specific actor IDs.
   *
   * @param scenarioId the scenario to execute
   * @param actorIds list of actor IDs (emails) to filter search results, or null for no filtering
   * @return flux of execution results, one per step
   */
  public Flux<ScenarioExecutionResult> executeScenarioWithActorFilter(
      String scenarioId, List<String> actorIds) {
    ScenarioDefinition scenario = predefinedScenarios.getScenario(scenarioId);
    if (scenario == null) {
      return Flux.error(new IllegalArgumentException("Unknown scenario: " + scenarioId));
    }

    log.info(
        "Starting scenario execution: {} with actor filter: {}",
        scenario.getName(),
        actorIds != null ? actorIds : "none");

    // Capture actorIds in final variable for use in reactive chain
    final List<String> scenarioActorIds = actorIds;

    return Flux.fromIterable(scenario.getSteps())
        .concatMap(step -> executeStep(step, scenarioActorIds))
        .doOnComplete(() -> log.info("Scenario completed: {}", scenario.getName()));
  }

  /**
   * Executes a single scenario step.
   *
   * @param step the step to execute
   * @param actorIds list of actor IDs to filter search results, or null for no filtering
   * @return the execution result
   */
  private Mono<ScenarioExecutionResult> executeStep(ScenarioStep step, List<String> actorIds) {
    long startTime = System.currentTimeMillis();

    return switch (step.getAction()) {
      case STORE -> executeStoreStep(step, startTime);
      case SEARCH -> executeSearchStep(step, startTime, actorIds);
      case QUERY -> executeQueryStep(step, startTime);
      case DELETE -> executeDeleteStep(step, startTime);
      case NARRATE -> executeNarrateStep(step, startTime);
      case ASK -> executeAskStep(step, startTime, actorIds);
      case EVENT -> executeEventStep(step, startTime);
    };
  }

  /**
   * An EVENT step (#26): a merge or deploy closes the actor's claims of the step's subject whose
   * predicate matches its pattern, through the secured store, and the step reports the ids closed
   * and the journal lines written, so the closure and its cause are on screen, not inferred.
   */
  private Mono<ScenarioExecutionResult> executeEventStep(ScenarioStep step, long startTime) {
    return Mono.delay(java.time.Duration.ofMillis(step.getDelayMs()))
        .then(
            Mono.fromCallable(
                    () ->
                        memoryRig.applyEvent(
                            step.getActorId(),
                            step.getEventSource(),
                            step.getSubject(),
                            step.getPredicate(),
                            step.getReason(),
                            step.getReference()))
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
        .map(
            outcome ->
                ScenarioExecutionResult.builder()
                    .step(step)
                    .success(true)
                    .status(ScenarioExecutionResult.Status.COMPLETED)
                    .closedIds(outcome.closedIds())
                    .journalLines(outcome.journalLines())
                    .executedAt(Instant.now())
                    .durationMs(System.currentTimeMillis() - startTime)
                    .build())
        .onErrorResume(
            e -> {
              log.error("EVENT step failed: {}", e.getMessage(), e);
              return Mono.just(
                  ScenarioExecutionResult.builder()
                      .step(step)
                      .success(false)
                      .status(ScenarioExecutionResult.Status.FAILED)
                      .errorMessage(e.getMessage())
                      .executedAt(Instant.now())
                      .durationMs(System.currentTimeMillis() - startTime)
                      .build());
            });
  }

  private Mono<ScenarioExecutionResult> executeStoreStep(ScenarioStep step, long startTime) {
    // Build metadata with authority information for conflict surfacing
    Map<String, Object> metadata = new java.util.HashMap<>();
    metadata.put("actorName", step.getActor());
    if (step.getActorRole() != null) {
      metadata.put("actorRole", step.getActorRole());
    }
    metadata.put("authorityLevel", step.getAuthorityLevel());
    // A step with a subject and predicate stores a claim an EVENT step can close (#26).
    if (step.getSubject() != null && step.getPredicate() != null) {
      metadata.put("subject", step.getSubject());
      metadata.put("predicate", step.getPredicate());
    }

    MemoryRecord memory =
        MemoryRecord.builder()
            .text(step.getContent())
            .memoryType(step.getMemoryType())
            .userId(step.getActorId())
            .topics(step.getTopics() != null ? step.getTopics() : List.of())
            .entities(step.getEntities() != null ? step.getEntities() : List.of())
            .pinned(step.isPinned())
            .metadata(metadata)
            .build();

    return Mono.defer(
            () -> {
              var module = memoryRegistry.getRequired(step.getMemoryType());
              return module.store(memory);
            })
        .map(
            saved -> {
              createdMemoryIds.add(saved.getId());
              return ScenarioExecutionResult.builder()
                  .step(step)
                  .success(true)
                  .status(ScenarioExecutionResult.Status.COMPLETED)
                  .memory(saved)
                  .executedAt(Instant.now())
                  .durationMs(System.currentTimeMillis() - startTime)
                  .build();
            })
        .onErrorResume(
            e -> {
              log.error("Failed to store memory: {}", e.getMessage(), e);
              return Mono.just(
                  ScenarioExecutionResult.builder()
                      .step(step)
                      .success(false)
                      .status(ScenarioExecutionResult.Status.FAILED)
                      .errorMessage(e.getMessage())
                      .executedAt(Instant.now())
                      .durationMs(System.currentTimeMillis() - startTime)
                      .build());
            })
        .delayElement(java.time.Duration.ofMillis(step.getDelayMs()));
  }

  private Mono<ScenarioExecutionResult> executeSearchStep(
      ScenarioStep step, long startTime, List<String> actorIds) {
    SearchRequest searchRequest =
        SearchRequest.builder()
            .semanticQuery(step.getContent())
            .textQuery(step.getContent())
            .limit(10)
            .mode(SearchRequest.SearchMode.HYBRID)
            .build();

    // Use boundedElastic scheduler for search since OpenAI embedding calls use blocking I/O
    return Mono.delay(java.time.Duration.ofMillis(step.getDelayMs()))
        .then(
            Mono.fromCallable(
                    () -> {
                      List<MemoryRecord> allResults =
                          retrieverService.search(searchRequest).collectList().block();
                      // Filter results to only include memories from scenario actors
                      return filterByActorIds(allResults, actorIds);
                    })
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
        .map(
            results ->
                ScenarioExecutionResult.builder()
                    .step(step)
                    .success(true)
                    .status(ScenarioExecutionResult.Status.COMPLETED)
                    .searchResults(results)
                    .executedAt(Instant.now())
                    .durationMs(System.currentTimeMillis() - startTime)
                    .build())
        .onErrorResume(
            e -> {
              log.error("Search failed: {}", e.getMessage(), e);
              return Mono.just(
                  ScenarioExecutionResult.builder()
                      .step(step)
                      .success(false)
                      .status(ScenarioExecutionResult.Status.FAILED)
                      .errorMessage(e.getMessage())
                      .executedAt(Instant.now())
                      .durationMs(System.currentTimeMillis() - startTime)
                      .build());
            });
  }

  private Mono<ScenarioExecutionResult> executeQueryStep(ScenarioStep step, long startTime) {
    // Query step would look up a specific memory by ID
    // For now, return a placeholder
    return Mono.just(
            ScenarioExecutionResult.builder()
                .step(step)
                .success(true)
                .status(ScenarioExecutionResult.Status.COMPLETED)
                .executedAt(Instant.now())
                .durationMs(System.currentTimeMillis() - startTime)
                .build())
        .delayElement(java.time.Duration.ofMillis(step.getDelayMs()));
  }

  private Mono<ScenarioExecutionResult> executeDeleteStep(ScenarioStep step, long startTime) {
    // Delete step would remove a memory
    return Mono.just(
            ScenarioExecutionResult.builder()
                .step(step)
                .success(true)
                .status(ScenarioExecutionResult.Status.COMPLETED)
                .executedAt(Instant.now())
                .durationMs(System.currentTimeMillis() - startTime)
                .build())
        .delayElement(java.time.Duration.ofMillis(step.getDelayMs()));
  }

  private Mono<ScenarioExecutionResult> executeNarrateStep(ScenarioStep step, long startTime) {
    // Narrate steps just provide commentary - no actual action
    return Mono.just(
            ScenarioExecutionResult.builder()
                .step(step)
                .success(true)
                .status(ScenarioExecutionResult.Status.COMPLETED)
                .executedAt(Instant.now())
                .durationMs(System.currentTimeMillis() - startTime)
                .build())
        .delayElement(java.time.Duration.ofMillis(step.getDelayMs()));
  }

  /**
   * Executes an ASK step: searches for relevant memories and uses the LLM to synthesize an answer,
   * surfacing any conflicts found in the retrieved memories.
   */
  private Mono<ScenarioExecutionResult> executeAskStep(
      ScenarioStep step, long startTime, List<String> actorIds) {
    String question = step.getContent();

    // First, search for relevant memories
    SearchRequest searchRequest =
        SearchRequest.builder()
            .semanticQuery(question)
            .textQuery(question)
            .limit(10)
            .mode(SearchRequest.SearchMode.HYBRID)
            .build();

    return Mono.delay(java.time.Duration.ofMillis(step.getDelayMs()))
        .then(
            Mono.fromCallable(
                    () -> {
                      // Search for memories
                      List<MemoryRecord> allResults =
                          retrieverService.search(searchRequest).collectList().block();

                      // Filter results to only include memories from scenario actors
                      List<MemoryRecord> results = filterByActorIds(allResults, actorIds);

                      // Format memories for the LLM
                      String memoriesText = formatMemoriesForLlm(results);

                      // Build the prompt
                      String prompt = String.format(SYNTHESIS_PROMPT, question, memoriesText);

                      // Call the LLM
                      ChatClient chatClient = ChatClient.builder(chatModel).build();
                      String answer = chatClient.prompt().user(prompt).call().content();

                      return Map.entry(results, answer);
                    })
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
        .map(
            entry ->
                ScenarioExecutionResult.builder()
                    .step(step)
                    .success(true)
                    .status(ScenarioExecutionResult.Status.COMPLETED)
                    .searchResults(entry.getKey())
                    .synthesizedAnswer(entry.getValue())
                    .executedAt(Instant.now())
                    .durationMs(System.currentTimeMillis() - startTime)
                    .build())
        .onErrorResume(
            e -> {
              log.error("ASK step failed: {}", e.getMessage(), e);
              return Mono.just(
                  ScenarioExecutionResult.builder()
                      .step(step)
                      .success(false)
                      .status(ScenarioExecutionResult.Status.FAILED)
                      .errorMessage(e.getMessage())
                      .executedAt(Instant.now())
                      .durationMs(System.currentTimeMillis() - startTime)
                      .build());
            });
  }

  /**
   * Filters memory records to only include those created by the specified actor IDs.
   *
   * @param memories the list of memories to filter
   * @param actorIds the list of actor IDs (user IDs/emails) to include, or null for no filtering
   * @return filtered list of memories
   */
  private List<MemoryRecord> filterByActorIds(List<MemoryRecord> memories, List<String> actorIds) {
    if (actorIds == null || actorIds.isEmpty() || memories == null) {
      return memories;
    }
    return memories.stream()
        .filter(memory -> memory.getUserId() != null && actorIds.contains(memory.getUserId()))
        .collect(java.util.stream.Collectors.toList());
  }

  /** Formats retrieved memories into a text block for the LLM, including authority metadata. */
  private String formatMemoriesForLlm(List<MemoryRecord> memories) {
    if (memories == null || memories.isEmpty()) {
      return "(No relevant memories found)";
    }

    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < memories.size(); i++) {
      MemoryRecord memory = memories.get(i);
      sb.append(String.format("Memory %d:\n", i + 1));

      // Include authority metadata if available
      if (memory.getMetadata() != null) {
        Object actorName = memory.getMetadata().get("actorName");
        Object actorRole = memory.getMetadata().get("actorRole");
        Object authorityLevel = memory.getMetadata().get("authorityLevel");

        if (actorName != null || actorRole != null) {
          sb.append("  Source: ");
          if (actorName != null) {
            sb.append(actorName);
          }
          if (actorRole != null) {
            sb.append(" (").append(actorRole).append(")");
          }
          if (authorityLevel != null) {
            sb.append(" [Authority Level: L").append(authorityLevel).append("]");
          }
          sb.append("\n");
        }
      }

      // Include userId as fallback source attribution
      if (memory.getUserId() != null) {
        sb.append("  User ID: ").append(memory.getUserId()).append("\n");
      }

      sb.append("  Type: ").append(memory.getMemoryType()).append("\n");
      sb.append("  Content: ").append(memory.getText()).append("\n");

      if (memory.getTopics() != null && !memory.getTopics().isEmpty()) {
        sb.append("  Topics: ").append(String.join(", ", memory.getTopics())).append("\n");
      }

      sb.append("\n");
    }
    return sb.toString();
  }

  /**
   * Cleans up memories created during scenario execution.
   *
   * @return completion signal
   */
  public Mono<Void> cleanup() {
    if (createdMemoryIds.isEmpty()) {
      return Mono.empty();
    }

    log.info("Cleaning up {} memories created during scenarios", createdMemoryIds.size());
    List<String> idsToDelete = new ArrayList<>(createdMemoryIds);
    createdMemoryIds.clear();

    // Delete from all memory modules
    return Flux.fromIterable(idsToDelete)
        .flatMap(
            id ->
                Flux.fromIterable(memoryRegistry.getAll())
                    .flatMap(module -> module.delete(id).onErrorResume(e -> Mono.empty())))
        .then();
  }

  /**
   * Gets a scenario definition by ID.
   *
   * @param scenarioId the scenario ID
   * @return the scenario definition or null
   */
  public ScenarioDefinition getScenario(String scenarioId) {
    return predefinedScenarios.getScenario(scenarioId);
  }

  /**
   * Gets all available scenarios.
   *
   * @return list of all scenarios
   */
  public List<ScenarioDefinition> getAllScenarios() {
    return predefinedScenarios.getAllScenarios();
  }
}
