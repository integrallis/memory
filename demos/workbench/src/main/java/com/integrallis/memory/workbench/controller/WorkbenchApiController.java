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
package com.integrallis.memory.workbench.controller;

import com.integrallis.memory.workbench.compat.MaintenanceStats;
import com.integrallis.memory.workbench.compat.MemoryCompactionService;
import com.integrallis.memory.workbench.compat.MemoryCompactionService.CompactionStats;
import com.integrallis.memory.workbench.compat.MemoryMaintenanceService;
import com.integrallis.memory.workbench.compat.MemoryRecord;
import com.integrallis.memory.workbench.compat.MemoryRetrieverService;
import com.integrallis.memory.workbench.compat.SearchRequest;
import com.integrallis.memory.workbench.compat.SearchRequest.SearchMode;
import com.integrallis.memory.workbench.scenario.ScenarioDefinition;
import com.integrallis.memory.workbench.scenario.ScenarioExecutionResult;
import com.integrallis.memory.workbench.scenario.ScenarioPlayerService;
import com.integrallis.memory.workbench.scenario.ScenarioStep;
import com.integrallis.memory.workbench.service.MemoryEnrichmentService;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

/**
 * REST API Controller for workbench-specific operations.
 *
 * <p>Provides endpoints for:
 *
 * <ul>
 *   <li>Dashboard statistics
 *   <li>Health checks
 *   <li>Database reset
 *   <li>Scenario execution
 *   <li>Memory exploration (search and browse)
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/workbench")
@RequiredArgsConstructor
public class WorkbenchApiController {

  private final ScenarioPlayerService scenarioPlayerService;
  private final MemoryRetrieverService memoryRetrieverService;
  private final com.integrallis.memory.workbench.MemoryRig rig;
  private final MemoryEnrichmentService memoryEnrichmentService;
  private final MemoryCompactionService memoryCompactionService;
  private final MemoryMaintenanceService memoryMaintenanceService;

  @Value("${memory.namespace:default}")
  private String namespace;

  private static final DateTimeFormatter DATE_FORMATTER =
      DateTimeFormatter.ofPattern("MMM d, yyyy h:mm a").withZone(ZoneId.systemDefault());

  // Track scenarios run in this session
  private final AtomicInteger scenariosRun = new AtomicInteger(0);

  /** Returns HTML fragment with current statistics for HTMX. */
  @GetMapping(value = "/stats", produces = "text/html")
  public String getStats() {
    int totalMemories = countTotalMemories();
    int activeUsers = getActiveUsersCount();

    return String.format(
        """
        <div class="stat-card">
            <div class="stat-value">%d</div>
            <div class="stat-label">Total Memories</div>
        </div>
        <div class="stat-card">
            <div class="stat-value">6</div>
            <div class="stat-label">Memory Types</div>
        </div>
        <div class="stat-card">
            <div class="stat-value">%d</div>
            <div class="stat-label">Active Users</div>
        </div>
        <div class="stat-card">
            <div class="stat-value">%d</div>
            <div class="stat-label">Scenarios Run</div>
        </div>
        """,
        totalMemories, activeUsers, scenariosRun.get());
  }

  /** Count total memories in the store. */
  private int countTotalMemories() {
    return (int) rig.countAll();
  }

  /** Health check endpoint for HTMX status indicator. */
  @GetMapping(value = "/health", produces = "text/html")
  public String healthCheck() {
    return """
        <span class="status status-connected">
            <span class="status-dot"></span>
            Connected
        </span>
        """;
  }

  /** Health check for footer. */
  @GetMapping(value = "/api/health", produces = "text/html")
  public String apiHealth() {
    return healthCheck();
  }

  /** Reset the database (clear all memories). Returns HTML for HTMX. */
  @PostMapping(value = "/reset", produces = "text/html")
  public String resetDatabase() {
    try {
      // Clear scenario tracking
      scenarioPlayerService.cleanup().block();

      // The reference deleted store keys by pattern; here the engine erases the namespace.
      long deletedCount = rig.reset();

      log.info(
          "Reset database: deleted {} keys matching patterns for namespace {}",
          deletedCount,
          namespace);

      return String.format(
          """
          <div class="reset-notification success">
              Cleared %d memories from the database.
          </div>
          """,
          deletedCount);
    } catch (Exception e) {
      log.error("Failed to reset database: {}", e.getMessage(), e);
      return String.format(
          """
          <div class="reset-notification error">
              Error: %s
          </div>
          """,
          escapeHtml(e.getMessage()));
    }
  }

  // ==========================================================================
  // Background Operations (for demo purposes)
  // ==========================================================================

  /**
   * Trigger memory enrichment (topic and entity extraction).
   *
   * <p>This demonstrates how background enrichment works - extracting topics and entities from
   * memories that don't have them yet.
   */
  @PostMapping(value = "/operations/enrich", produces = "text/html")
  public String runEnrichment() {
    try {
      log.info("Manually triggering memory enrichment for namespace: {}", namespace);
      var stats = memoryEnrichmentService.enrichAllMemories(namespace).block();
      log.info("Enrichment completed: {}", stats);
      return stats.toHtml();
    } catch (Exception e) {
      log.error("Failed to run enrichment: {}", e.getMessage(), e);
      return String.format(
          """
          <div class="operation-result error">
              <div class="operation-icon">&#10060;</div>
              <div class="operation-details">
                  <strong>Enrichment Failed</strong>
                  <p>%s</p>
              </div>
          </div>
          """,
          escapeHtml(e.getMessage()));
    }
  }

  /**
   * Trigger memory compaction (deduplication and merging).
   *
   * <p>This demonstrates how memory compaction works - finding semantically similar memories and
   * merging them to reduce redundancy.
   */
  @PostMapping(value = "/operations/compact", produces = "text/html")
  public String runCompaction(@RequestParam(defaultValue = "demo-user") String userId) {
    try {
      log.info(
          "Manually triggering memory compaction for user: {}, namespace: {}", userId, namespace);
      CompactionStats stats =
          memoryCompactionService.compactUserMemories(userId, namespace).block();
      log.info("Compaction completed: {}", stats);
      return String.format(
          """
          <div class="operation-result success">
              <div class="operation-icon">&#128230;</div>
              <div class="operation-details">
                  <strong>Compaction Complete</strong>
                  <ul>
                      <li>Memories before: %d</li>
                      <li>Memories after: %d</li>
                      <li>Duplicates removed: %d</li>
                      <li>Memories merged: %d</li>
                      <li>Duration: %dms</li>
                  </ul>
              </div>
          </div>
          """,
          stats.getMemoriesBefore(),
          stats.getMemoriesAfter(),
          stats.getDuplicatesRemoved(),
          stats.getMemoriesMerged(),
          stats.getDurationMillis());
    } catch (Exception e) {
      log.error("Failed to run compaction: {}", e.getMessage(), e);
      return String.format(
          """
          <div class="operation-result error">
              <div class="operation-icon">&#10060;</div>
              <div class="operation-details">
                  <strong>Compaction Failed</strong>
                  <p>%s</p>
              </div>
          </div>
          """,
          escapeHtml(e.getMessage()));
    }
  }

  /**
   * Trigger memory maintenance (forgetting/eviction).
   *
   * <p>This demonstrates how memory forgetting works - removing low-importance or old memories
   * based on configured policies.
   */
  @PostMapping(value = "/operations/maintenance", produces = "text/html")
  public String runMaintenance() {
    try {
      log.info("Manually triggering memory maintenance");
      var statsList = memoryMaintenanceService.runFullMaintenance().collectList().block();
      log.info("Maintenance completed for {} memory types", statsList.size());

      int totalEvicted = statsList.stream().mapToInt(MaintenanceStats::getMemoriesEvicted).sum();
      int totalBelowThreshold =
          statsList.stream().mapToInt(MaintenanceStats::getMemoriesBelowThreshold).sum();
      int totalProcessed =
          statsList.stream().mapToInt(MaintenanceStats::getMemoriesProcessed).sum();

      StringBuilder typeDetails = new StringBuilder();
      for (MaintenanceStats stats : statsList) {
        if (stats.getMemoriesEvicted() > 0 || stats.getMemoriesBelowThreshold() > 0) {
          typeDetails.append(
              String.format(
                  "<li>%s: %d evicted, %d below threshold</li>",
                  stats.getMemoryType(),
                  stats.getMemoriesEvicted(),
                  stats.getMemoriesBelowThreshold()));
        }
      }

      String details =
          typeDetails.length() > 0
              ? "<ul>" + typeDetails + "</ul>"
              : "<p>No memories needed maintenance.</p>";

      return String.format(
          """
          <div class="operation-result success">
              <div class="operation-icon">&#128465;</div>
              <div class="operation-details">
                  <strong>Maintenance Complete</strong>
                  <ul>
                      <li>Total processed: %d</li>
                      <li>Total evicted: %d</li>
                      <li>Below threshold: %d</li>
                  </ul>
                  %s
              </div>
          </div>
          """,
          totalProcessed, totalEvicted, totalBelowThreshold, details);
    } catch (Exception e) {
      log.error("Failed to run maintenance: {}", e.getMessage(), e);
      return String.format(
          """
          <div class="operation-result error">
              <div class="operation-icon">&#10060;</div>
              <div class="operation-details">
                  <strong>Maintenance Failed</strong>
                  <p>%s</p>
              </div>
          </div>
          """,
          escapeHtml(e.getMessage()));
    }
  }

  /** Increment the scenarios run counter. */
  public void incrementScenariosRun() {
    scenariosRun.incrementAndGet();
  }

  private int getActiveUsersCount() {
    return 4;
  }

  /** Returns recent memories as HTML fragment. */
  @GetMapping(value = "/memories/recent", produces = "text/html")
  public String getRecentMemories() {
    try {
      // Query recent memories using FILTER_ONLY mode (no search query needed)
      SearchRequest request =
          SearchRequest.builder().mode(SearchMode.FILTER_ONLY).limit(20).build();

      List<MemoryRecord> memories = memoryRetrieverService.search(request).collectList().block();

      if (memories == null || memories.isEmpty()) {
        return """
            <div style="color: var(--text-muted); text-align: center; padding: 2rem;">
                No memories stored yet. Use the Chat interface to create memories.
            </div>
            """;
      }

      return renderMemoryList(memories);
    } catch (Exception e) {
      log.error("Failed to fetch recent memories: {}", e.getMessage(), e);
      return String.format(
          """
          <div style="color: var(--error); text-align: center; padding: 2rem;">
              Error loading memories: %s
          </div>
          """,
          e.getMessage());
    }
  }

  /** Search memories and return HTML fragment for HTMX. */
  @PostMapping(value = "/memories/search", produces = "text/html")
  public String searchMemories(
      @RequestParam(required = false) String query,
      @RequestParam(required = false, defaultValue = "HYBRID") String mode,
      @RequestParam(required = false) String memoryType,
      @RequestParam(required = false) String userId,
      @RequestParam(required = false, defaultValue = "20") int limit) {
    try {
      if (query == null || query.isBlank()) {
        return """
            <p style="color: var(--text-muted); text-align: center; padding: 3rem;">
                Enter a search query to find relevant memories
            </p>
            """;
      }

      SearchRequest.SearchRequestBuilder builder =
          SearchRequest.builder()
              .textQuery(query)
              .semanticQuery(query)
              .limit(limit)
              .recencyBoost(true);

      // Set search mode
      switch (mode.toUpperCase()) {
        case "TEXT" -> builder.mode(SearchMode.TEXT);
        case "VECTOR" -> builder.mode(SearchMode.VECTOR);
        default -> builder.mode(SearchMode.HYBRID);
      }

      // Apply filters if provided
      if (memoryType != null && !memoryType.isBlank()) {
        builder.memoryTypes(List.of(memoryType));
      }
      if (userId != null && !userId.isBlank()) {
        builder.userId(userId);
      }

      List<MemoryRecord> results =
          memoryRetrieverService.search(builder.build()).collectList().block();

      if (results == null || results.isEmpty()) {
        return String.format(
            """
            <p style="color: var(--text-muted); text-align: center; padding: 3rem;">
                No memories found for: "%s"
            </p>
            """,
            escapeHtml(query));
      }

      return renderMemoryList(results);
    } catch (Exception e) {
      log.error("Search failed: {}", e.getMessage(), e);
      return String.format(
          """
          <div style="color: var(--error); text-align: center; padding: 2rem;">
              Search error: %s
          </div>
          """,
          escapeHtml(e.getMessage()));
    }
  }

  /** Render a list of memories as HTML cards. */
  private String renderMemoryList(List<MemoryRecord> memories) {
    StringBuilder html = new StringBuilder();
    for (MemoryRecord memory : memories) {
      html.append(renderMemoryCard(memory));
    }
    return html.toString();
  }

  /** Render a single memory as an HTML card. */
  private String renderMemoryCard(MemoryRecord memory) {
    String dateStr =
        memory.getCreatedAt() != null ? DATE_FORMATTER.format(memory.getCreatedAt()) : "Unknown";

    String topics = "";
    if (memory.getTopics() != null && !memory.getTopics().isEmpty()) {
      topics =
          memory.getTopics().stream()
              .map(t -> String.format("<span class=\"tag\">%s</span>", escapeHtml(t)))
              .reduce((a, b) -> a + " " + b)
              .orElse("");
    }

    String entities = "";
    if (memory.getEntities() != null && !memory.getEntities().isEmpty()) {
      entities =
          memory.getEntities().stream()
              .map(e -> String.format("<span class=\"tag tag-entity\">%s</span>", escapeHtml(e)))
              .reduce((a, b) -> a + " " + b)
              .orElse("");
    }

    // Show relevance score if available (from search results)
    String scoreHtml = "";
    if (memory.getRelevanceScore() > 0) {
      int percentage = (int) (memory.getRelevanceScore() * 100);
      scoreHtml =
          String.format(
              "<span class=\"relevance-score\" title=\"Relevance: %.2f\">%d%% match</span>",
              memory.getRelevanceScore(), percentage);
    }

    return String.format(
        """
        <div class="memory-card">
            <div class="memory-header">
                <span class="badge badge-%s">%s</span>
                %s
                <span class="memory-date">%s</span>
            </div>
            <div class="memory-text">%s</div>
            <div class="memory-footer">
                <div class="memory-tags">%s %s</div>
                <div class="memory-id" title="%s">ID: %s</div>
            </div>
        </div>
        """,
        memory.getMemoryType(),
        memory.getMemoryType(),
        scoreHtml,
        dateStr,
        escapeHtml(memory.getText()),
        topics,
        entities,
        memory.getId(),
        truncate(memory.getId(), 20));
  }

  /** Returns scenario-specific memories as HTML fragment. */
  @GetMapping(value = "/scenarios/memories", produces = "text/html")
  public String getScenarioMemories() {
    return """
        <div style="color: var(--text-muted); text-align: center; padding: 2rem;">
            Run a scenario to see created memories
        </div>
        """;
  }

  /**
   * Execute a scenario and stream results as Server-Sent Events for progressive display.
   *
   * <p>Each step is sent as an SSE event with HTML content that the browser can append to the DOM.
   */
  @GetMapping(value = "/scenarios/{scenarioId}/stream", produces = "text/event-stream")
  public Flux<ServerSentEvent<String>> streamScenario(@PathVariable String scenarioId) {
    incrementScenariosRun();

    ScenarioDefinition scenario = scenarioPlayerService.getScenario(scenarioId);
    if (scenario == null) {
      return Flux.just(
          ServerSentEvent.<String>builder()
              .event("step")
              .data(
                  String.format(
                      "<div class=\"scenario-step error\"><div class=\"step-error\">Unknown scenario: %s</div></div>",
                      escapeHtml(scenarioId)))
              .build());
    }

    // Get actor IDs from the scenario for filtering search results
    List<String> actorIds =
        scenario.getActors().stream()
            .map(ScenarioDefinition.Actor::getEmail)
            .collect(java.util.stream.Collectors.toList());

    return scenarioPlayerService
        .executeScenarioWithActorFilter(scenarioId, actorIds)
        .map(
            result ->
                ServerSentEvent.<String>builder()
                    .event("step")
                    .data(renderConversationStep(result))
                    .build())
        .concatWith(
            Flux.just(
                ServerSentEvent.<String>builder()
                    .event("complete")
                    .data(
                        "<div class=\"scenario-step system-step\"><div class=\"step-content\"><strong>Scenario Complete</strong></div></div>")
                    .build()))
        .onErrorResume(
            e -> {
              log.error("Scenario execution failed: {}", e.getMessage(), e);
              return Flux.just(
                  ServerSentEvent.<String>builder()
                      .event("error")
                      .data(
                          String.format(
                              "<div class=\"scenario-step error\"><div class=\"step-error\">Error: %s</div></div>",
                              escapeHtml(e.getMessage())))
                      .build());
            });
  }

  /** Execute a scenario and return results as HTML (non-streaming fallback). */
  @PostMapping(value = "/scenarios/{scenarioId}/run", produces = "text/html")
  public String runScenario(@PathVariable String scenarioId) {
    incrementScenariosRun();

    ScenarioDefinition scenario = scenarioPlayerService.getScenario(scenarioId);
    if (scenario == null) {
      return String.format(
          """
          <div class="scenario-step error">
              <div class="step-error">Unknown scenario: %s</div>
          </div>
          """,
          escapeHtml(scenarioId));
    }

    // Get actor IDs from the scenario for filtering search results
    List<String> actorIds =
        scenario.getActors().stream()
            .map(ScenarioDefinition.Actor::getEmail)
            .collect(java.util.stream.Collectors.toList());

    try {
      List<ScenarioExecutionResult> results =
          scenarioPlayerService
              .executeScenarioWithActorFilter(scenarioId, actorIds)
              .collectList()
              .block();

      StringBuilder html = new StringBuilder();

      // Add each step result as a conversation message
      if (results != null) {
        for (ScenarioExecutionResult result : results) {
          html.append(renderConversationStep(result));
        }
      }

      // Add completion message
      html.append(
          """
          <div class="scenario-step system-step">
              <div class="step-content">
                  <strong>Scenario Complete</strong> - All steps executed successfully.
              </div>
          </div>
          """);

      return html.toString();
    } catch (Exception e) {
      log.error("Scenario execution failed: {}", e.getMessage(), e);
      return String.format(
          """
          <div class="scenario-step error">
              <div class="step-error">Scenario execution failed: %s</div>
          </div>
          """,
          escapeHtml(e.getMessage()));
    }
  }

  /** Render a scenario step as a conversation-style message with data for memory log. */
  private String renderConversationStep(ScenarioExecutionResult result) {
    ScenarioStep step = result.getStep();
    String action = step.getAction().name();
    String content =
        step.getAction() == ScenarioStep.ActionType.EVENT
            ? eventLabel(step)
            : step.getContent() != null ? step.getContent() : "";
    String memoryType = step.getMemoryType() != null ? step.getMemoryType() : "";
    long duration = result.getDurationMs();

    StringBuilder html = new StringBuilder();

    // Data attributes for the memory operations log
    String dataAttrs =
        String.format(
            "data-operation=\"%s\" data-memory-type=\"%s\" data-content=\"%s\" data-duration=\"%d\"",
            action, memoryType, escapeHtml(content).replace("\"", "&quot;"), duration);

    switch (step.getAction()) {
      case NARRATE -> {
        // Narrative step - just shows description
        html.append(
            String.format(
                """
                <div class="scenario-step narrate-step">
                    <div class="step-actor">
                        <span class="actor-badge">%s</span>
                    </div>
                    <div class="step-content">
                        <div class="step-description">%s</div>
                    </div>
                </div>
                """,
                escapeHtml(step.getActor()), escapeHtml(step.getDescription())));
      }

      case STORE -> {
        // Store step - shows actual content being stored
        String memoryId = result.getMemory() != null ? result.getMemory().getId() : "pending";
        html.append(
            String.format(
                """
                <div class="scenario-step store-step" %s data-result="Stored as %s">
                    <div class="step-actor">
                        <span class="actor-badge">%s</span>
                    </div>
                    <div class="step-content">
                        <div class="step-action">
                            <span class="action-icon">&#128190;</span>
                            <span class="action-label">Storing memory</span>
                            <span class="badge badge-%s">%s</span>
                        </div>
                        <div class="step-message">"%s"</div>
                        <div class="step-result">
                            <span class="result-icon">&#10003;</span>
                            Stored as <code>%s</code>
                        </div>
                    </div>
                </div>
                """,
                dataAttrs,
                truncate(memoryId, 20),
                escapeHtml(step.getActor()),
                memoryType,
                memoryType,
                escapeHtml(content),
                truncate(memoryId, 24)));
      }

      case SEARCH -> {
        // Search step - shows query and results
        StringBuilder resultsHtml = new StringBuilder();
        if (result.getSearchResults() != null && !result.getSearchResults().isEmpty()) {
          resultsHtml.append(
              String.format(
                  "<div class=\"search-results\"><div class=\"results-header\">Found %d results:</div>",
                  result.getSearchResults().size()));
          for (MemoryRecord memory :
              result.getSearchResults().subList(0, Math.min(3, result.getSearchResults().size()))) {
            resultsHtml.append(
                String.format(
                    """
                    <div class="search-result-item">
                        <span class="badge badge-%s">%s</span>
                        <span class="result-text">%s</span>
                    </div>
                    """,
                    memory.getMemoryType(),
                    memory.getMemoryType(),
                    escapeHtml(truncate(memory.getText(), 80))));
          }
          resultsHtml.append("</div>");
        } else {
          resultsHtml.append(
              "<div class=\"search-results empty\">No matching memories found</div>");
        }

        html.append(
            String.format(
                """
                <div class="scenario-step search-step" %s data-result="Found %d results">
                    <div class="step-actor">
                        <span class="actor-badge">%s</span>
                    </div>
                    <div class="step-content">
                        <div class="step-action">
                            <span class="action-icon">&#128269;</span>
                            <span class="action-label">Searching memories</span>
                        </div>
                        <div class="step-message">"%s"</div>
                        %s
                    </div>
                </div>
                """,
                dataAttrs,
                result.getSearchResults() != null ? result.getSearchResults().size() : 0,
                escapeHtml(step.getActor()),
                escapeHtml(content),
                resultsHtml.toString()));
      }

      case ASK -> {
        // ASK step - shows question, retrieved memories, and LLM-synthesized answer
        StringBuilder askHtml = new StringBuilder();

        // Show retrieved memories
        if (result.getSearchResults() != null && !result.getSearchResults().isEmpty()) {
          askHtml.append(
              String.format(
                  "<div class=\"retrieved-memories\"><div class=\"results-header\">Retrieved %d memories:</div>",
                  result.getSearchResults().size()));
          for (MemoryRecord memory : result.getSearchResults()) {
            String source = getMemorySource(memory);
            askHtml.append(
                String.format(
                    """
                    <div class="memory-item">
                        <div class="memory-source">%s</div>
                        <span class="badge badge-%s">%s</span>
                        <span class="memory-text">%s</span>
                    </div>
                    """,
                    escapeHtml(source),
                    memory.getMemoryType(),
                    memory.getMemoryType(),
                    escapeHtml(truncate(memory.getText(), 120))));
          }
          askHtml.append("</div>");
        }

        // Show LLM-synthesized answer
        if (result.getSynthesizedAnswer() != null) {
          askHtml.append(
              String.format(
                  """
                  <div class="synthesized-answer">
                      <div class="answer-header">
                          <span class="answer-icon">&#129302;</span>
                          <span>AI Response:</span>
                      </div>
                      <div class="answer-content">%s</div>
                  </div>
                  """,
                  escapeHtml(result.getSynthesizedAnswer()).replace("\n", "<br>")));
        }

        html.append(
            String.format(
                """
                <div class="scenario-step ask-step" %s>
                    <div class="step-actor">
                        <span class="actor-badge">%s</span>
                    </div>
                    <div class="step-content">
                        <div class="step-action">
                            <span class="action-icon">&#128172;</span>
                            <span class="action-label">Asking a question</span>
                        </div>
                        <div class="step-message">"%s"</div>
                        %s
                    </div>
                </div>
                """,
                dataAttrs, escapeHtml(step.getActor()), escapeHtml(content), askHtml.toString()));
      }

      case EVENT -> {
        // An invalidation event (#26): what it named, what it closed, and what the journal says.
        var closed = result.getClosedIds() == null ? List.<String>of() : result.getClosedIds();
        var eventHtml = new StringBuilder();
        if (!result.isSuccess()) {
          eventHtml.append(
              String.format(
                  "<div class=\"step-error\">Refused: %s</div>",
                  escapeHtml(result.getErrorMessage())));
        } else if (closed.isEmpty()) {
          eventHtml.append("<div class=\"search-results empty\">No open claim matched</div>");
        } else {
          eventHtml.append(
              String.format(
                  "<div class=\"step-result\"><span class=\"result-icon\">&#10003;</span>"
                      + " Closed %d claims: <code>%s</code></div>",
                  closed.size(), escapeHtml(String.join(", ", closed))));
        }
        if (result.getJournalLines() != null && !result.getJournalLines().isEmpty()) {
          eventHtml.append(
              "<div class=\"search-results\"><div class=\"results-header\">Journal:</div>");
          for (var line : result.getJournalLines()) {
            eventHtml.append(
                String.format(
                    "<div class=\"search-result-item\"><span class=\"result-text\">%s</span></div>",
                    escapeHtml(line)));
          }
          eventHtml.append("</div>");
        }
        var eventLabel = eventLabel(step);
        html.append(
            String.format(
                """
                <div class="scenario-step store-step" %s data-result="%s">
                    <div class="step-actor">
                        <span class="actor-badge">%s</span>
                    </div>
                    <div class="step-content">
                        <div class="step-action">
                            <span class="action-icon">&#9889;</span>
                            <span class="action-label">Invalidation event</span>
                        </div>
                        <div class="step-description">%s</div>
                        <div class="step-message">%s &mdash; %s</div>
                        %s
                    </div>
                </div>
                """,
                dataAttrs,
                closed.isEmpty() ? "No open claim matched" : "Closed " + closed.size() + " claims",
                escapeHtml(step.getActor()),
                escapeHtml(step.getDescription()),
                escapeHtml(eventLabel),
                escapeHtml(step.getReference()),
                eventHtml.toString()));
      }

      default -> {
        // Other action types
        html.append(
            String.format(
                """
                <div class="scenario-step" %s>
                    <div class="step-actor">
                        <span class="actor-badge">%s</span>
                    </div>
                    <div class="step-content">
                        <div class="step-description">%s</div>
                    </div>
                </div>
                """,
                dataAttrs, escapeHtml(step.getActor()), escapeHtml(step.getDescription())));
      }
    }

    return html.toString();
  }

  /** An EVENT step in one line: source, subject, predicate pattern, reason (#26). */
  private static String eventLabel(ScenarioStep step) {
    return String.format(
        "%s event: %s %s (%s)",
        step.getEventSource(), step.getSubject(), step.getPredicate(), step.getReason());
  }

  private String truncate(String text, int maxLength) {
    if (text == null) return "";
    if (text.length() <= maxLength) return text;
    return text.substring(0, maxLength) + "...";
  }

  /** Extract source attribution from memory metadata. */
  private String getMemorySource(MemoryRecord memory) {
    if (memory.getMetadata() != null) {
      Object actorName = memory.getMetadata().get("actorName");
      Object actorRole = memory.getMetadata().get("actorRole");
      Object authorityLevel = memory.getMetadata().get("authorityLevel");

      StringBuilder source = new StringBuilder();
      if (actorName != null) {
        source.append(actorName);
      }
      if (actorRole != null) {
        source.append(" (").append(actorRole).append(")");
      }
      if (authorityLevel != null) {
        source.append(" [L").append(authorityLevel).append("]");
      }
      if (source.length() > 0) {
        return source.toString();
      }
    }
    // Fallback to userId
    return memory.getUserId() != null ? memory.getUserId() : "Unknown";
  }

  /** Escape HTML special characters to prevent XSS. */
  private String escapeHtml(String text) {
    if (text == null) return "";
    return text.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;");
  }

  /** Reset a scenario. */
  @PostMapping(value = "/scenarios/{scenarioId}/reset", produces = "text/html")
  public String resetScenario(@PathVariable String scenarioId) {
    try {
      scenarioPlayerService.cleanup().block();
    } catch (Exception e) {
      log.warn("Cleanup failed: {}", e.getMessage());
    }
    return """
        <p style="color: var(--text-muted); text-align: center; padding: 2rem;">
            Scenario reset. Click "Run Scenario" to start.
        </p>
        """;
  }

  /** Run the full demo suite. */
  @PostMapping(value = "/scenarios/full-demo/run", produces = "text/html")
  public String runFullDemo() {
    StringBuilder html = new StringBuilder();
    html.append(
        """
        <div class="execution-step running">
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 0.5rem;">
                <strong>Full Demo Suite</strong>
            </div>
            <div>Running all scenarios...</div>
        </div>
        """);

    List<ScenarioDefinition> scenarios = scenarioPlayerService.getAllScenarios();
    for (ScenarioDefinition scenario : scenarios) {
      html.append(runScenario(scenario.getId()));
    }

    return html.toString();
  }
}
