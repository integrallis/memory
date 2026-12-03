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

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Repository of predefined demo scenarios.
 *
 * <p>Provides ready-to-run scenarios demonstrating various Memory Server features including
 * knowledge sharing, conflict resolution, entity extraction, and hierarchy access control.
 */
@Component
public class PredefinedScenarios {

  private final Map<String, ScenarioDefinition> scenarios = new ConcurrentHashMap<>();

  public PredefinedScenarios() {
    registerScenario(createKnowledgeSharingScenario());
    registerScenario(createTddPolicyCascadeScenario());
    registerScenario(createEntityExtractionScenario());
    registerScenario(createCorporateHierarchyScenario());
    registerScenario(createFixLandsScenario());
  }

  private static final String DEV = "Jordan Kim";
  private static final String DEV_ROLE = "Senior Developer";
  private static final String DEV_ID = "jordan@techcorp.com";
  private static final String PIPELINE = "Deploy pipeline";
  private static final String PIPELINE_ROLE = "Deploy hook on Jordan's segment";
  private static final String CHECKOUT_QUERY =
      "checkout-service connection pool timeout restart workaround owner";

  private static ScenarioStep.ScenarioStepBuilder dev() {
    return ScenarioStep.builder().actor(DEV).actorRole(DEV_ROLE).actorId(DEV_ID).authorityLevel(4);
  }

  private static ScenarioStep.ScenarioStepBuilder pipeline() {
    // The hook acts for the segment it was registered on, so it carries Jordan's id: the event
    // goes through the same secured path as Jordan's own invalidations, never around it.
    return ScenarioStep.builder()
        .actor(PIPELINE)
        .actorRole(PIPELINE_ROLE)
        .actorId(DEV_ID)
        .authorityLevel(4);
  }

  private static ScenarioStep claim(String subject, String predicate, String text, String what) {
    return dev()
        .action(ScenarioStep.ActionType.STORE)
        .memoryType("semantic")
        .subject(subject)
        .predicate(predicate)
        .content(text)
        .topics(List.of(subject))
        .description(what)
        .build();
  }

  private static ScenarioStep deploy(String what) {
    return pipeline()
        .action(ScenarioStep.ActionType.EVENT)
        .eventSource("deploy")
        .subject("checkout-service")
        .predicate("issue.*")
        .reason("CORRECTED")
        .reference("PR #4821 merged; deploy 2026.11.03-1 to production")
        .description(what)
        .build();
  }

  /**
   * #26 end to end: a deploy closes the incident's claims and nothing else, the closure is
   * journalled with the deploy as cause, and a replayed event that matches nothing says so.
   */
  private ScenarioDefinition createFixLandsScenario() {
    return ScenarioDefinition.builder()
        .id("fix-lands")
        .name("The Fix Lands: Events Close Claims")
        .description(
            "A merge-and-deploy event closes the validity of the incident's claims with a "
                + "reason, without a clock and without deleting anything. Claims about other "
                + "predicates and other subjects stay current.")
        .category("lifecycle")
        .icon("check")
        .actors(
            List.of(
                ScenarioDefinition.Actor.builder()
                    .name(DEV)
                    .role(DEV_ROLE)
                    .email(DEV_ID)
                    .authorityLevel(4)
                    .build()))
        .concepts(
            List.of(
                "Expiry on the fix, not a clock",
                "Subject and predicate-pattern matching",
                "Closure journalled with the event as cause",
                "Never deleted"))
        .steps(
            List.of(
                dev()
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("An incident is open on checkout-service; Jordan records it")
                    .build(),
                claim(
                    "checkout-service",
                    "issue.pool-exhaustion",
                    "checkout-service times out under load: the database connection pool is "
                        + "exhausted (INC-2291).",
                    "The incident, as a claim about checkout-service"),
                claim(
                    "checkout-service",
                    "issue.workaround",
                    "Workaround for INC-2291: restart the checkout-service pods every six hours.",
                    "The workaround, a second claim of the same incident"),
                claim(
                    "checkout-service",
                    "owner",
                    "The payments team owns checkout-service.",
                    "A claim about checkout-service that the fix does not end"),
                claim(
                    "search-service",
                    "issue.latency",
                    "search-service p99 latency is above two seconds (INC-2302).",
                    "An open incident on a different service"),
                dev()
                    .action(ScenarioStep.ActionType.SEARCH)
                    .content(CHECKOUT_QUERY)
                    .description("Before the fix: the incident and its workaround surface")
                    .build(),
                pipeline()
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description(
                        "PR #4821 (fix the connection leak, raise the pool size) merges and "
                            + "deploys to production")
                    .build(),
                // Closes the pool-exhaustion and workaround claims; the owner claim and
                // search-service's incident stay current.
                deploy("The deploy event closes checkout-service's issue.* claims"),
                dev()
                    .action(ScenarioStep.ActionType.SEARCH)
                    .content(CHECKOUT_QUERY)
                    .description("After the fix: only the owner claim is current")
                    .build(),
                // Journalled as EVENT_NO_MATCH, so a replay is told apart from a miss.
                deploy("The deploy webhook fires again: nothing is left to close"),
                dev()
                    .action(ScenarioStep.ActionType.SEARCH)
                    .content("search-service p99 latency incident")
                    .description("Another subject's incident is untouched")
                    .build()))
        .build();
  }

  private void registerScenario(ScenarioDefinition scenario) {
    scenarios.put(scenario.getId(), scenario);
  }

  public ScenarioDefinition getScenario(String id) {
    return scenarios.get(id);
  }

  public List<ScenarioDefinition> getAllScenarios() {
    return List.copyOf(scenarios.values());
  }

  /** Creates the Knowledge Sharing scenario. */
  private ScenarioDefinition createKnowledgeSharingScenario() {
    return ScenarioDefinition.builder()
        .id("knowledge-sharing")
        .name("Knowledge Sharing Across Teams")
        .description(
            "Demonstrates how technical decisions propagate across organizational "
                + "boundaries with appropriate access control.")
        .category("lifecycle")
        .icon("book")
        .actors(
            List.of(
                ScenarioDefinition.Actor.builder()
                    .name("Marcus Johnson")
                    .role("VP Engineering")
                    .email("marcus@techcorp.com")
                    .authorityLevel(2)
                    .build(),
                ScenarioDefinition.Actor.builder()
                    .name("Alex Rivera")
                    .role("Tech Lead")
                    .email("alex@techcorp.com")
                    .authorityLevel(3)
                    .build(),
                ScenarioDefinition.Actor.builder()
                    .name("Jordan Kim")
                    .role("Senior Developer")
                    .email("jordan@techcorp.com")
                    .authorityLevel(4)
                    .build()))
        .concepts(
            List.of("Cross-team visibility", "Authority-based propagation", "Project scoping"))
        .steps(
            List.of(
                ScenarioStep.builder()
                    .actor("Marcus Johnson")
                    .actorRole("VP Engineering")
                    .actorId("marcus@techcorp.com")
                    .authorityLevel(2)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("VP Engineering makes a company-wide technical decision")
                    .build(),
                ScenarioStep.builder()
                    .actor("Marcus Johnson")
                    .actorRole("VP Engineering")
                    .actorId("marcus@techcorp.com")
                    .authorityLevel(2)
                    .action(ScenarioStep.ActionType.STORE)
                    .memoryType("semantic")
                    .content(
                        "Engineering Decision: All new services must use a distributed cache "
                            + "to ensure consistency and performance across our microservices architecture.")
                    .topics(List.of("engineering", "caching", "architecture"))
                    .description("Storing company-wide caching policy")
                    .build(),
                ScenarioStep.builder()
                    .actor("Alex Rivera")
                    .actorRole("Tech Lead")
                    .actorId("alex@techcorp.com")
                    .authorityLevel(3)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("Tech Lead implements the decision for Project Phoenix")
                    .build(),
                ScenarioStep.builder()
                    .actor("Alex Rivera")
                    .actorRole("Tech Lead")
                    .actorId("alex@techcorp.com")
                    .authorityLevel(3)
                    .action(ScenarioStep.ActionType.STORE)
                    .memoryType("semantic")
                    .content(
                        "Project Phoenix will use a three-node cache cluster for high availability. "
                            + "Cache TTL set to 15 minutes for user session data.")
                    .topics(List.of("phoenix", "caching", "cluster"))
                    .entities(List.of("Project Phoenix"))
                    .description("Storing Phoenix-specific implementation details")
                    .build(),
                ScenarioStep.builder()
                    .actor("Jordan Kim")
                    .actorRole("Senior Developer")
                    .actorId("jordan@techcorp.com")
                    .authorityLevel(4)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("Developer asks for caching guidance")
                    .build(),
                ScenarioStep.builder()
                    .actor("Jordan Kim")
                    .actorRole("Senior Developer")
                    .actorId("jordan@techcorp.com")
                    .authorityLevel(4)
                    .action(ScenarioStep.ActionType.ASK)
                    .content("What caching solution should I use for the new service?")
                    .description(
                        "Asking AI for caching guidance (retrieves memories and synthesizes answer)")
                    // The answer this step is meant to show (generated by the model; nothing
                    // asserts it): AI should present information from both VP and Tech Lead.
                    .build()))
        .mermaidDiagram(
            """
            sequenceDiagram
                participant VP as Marcus (VP Eng)
                participant TL as Alex (Tech Lead)
                participant Dev as Jordan (Developer)
                participant Mem as Memory System

                VP->>Mem: Store: "Use the memory store for caching"
                Note right of Mem: Semantic memory<br/>Authority: L2
                TL->>Mem: Store: "Phoenix uses a cache cluster"
                Note right of Mem: Semantic memory<br/>Authority: L3
                Dev->>Mem: Search: "caching solution"
                Mem-->>Dev: Returns both memories
            """)
        .build();
  }

  /** Creates the TDD Policy Cascade scenario demonstrating conflict resolution. */
  private ScenarioDefinition createTddPolicyCascadeScenario() {
    return ScenarioDefinition.builder()
        .id("tdd-policy")
        .name("TDD Policy Cascade")
        .description(
            "Demonstrates authority-based conflict resolution when a lower-authority user "
                + "creates guidance that conflicts with higher-authority policy.")
        .category("conflict")
        .icon("warning")
        .actors(
            List.of(
                ScenarioDefinition.Actor.builder()
                    .name("Sarah Chen")
                    .role("CEO")
                    .email("sarah@techcorp.com")
                    .authorityLevel(1)
                    .build(),
                ScenarioDefinition.Actor.builder()
                    .name("David Park")
                    .role("Chief Architect")
                    .email("david@techcorp.com")
                    .authorityLevel(2)
                    .build(),
                ScenarioDefinition.Actor.builder()
                    .name("Emily Rodriguez")
                    .role("Engineering Manager")
                    .email("emily@techcorp.com")
                    .authorityLevel(3)
                    .build()))
        .concepts(
            List.of(
                "Authority hierarchy",
                "Conflict detection",
                "Policy cascade",
                "Resolution strategies"))
        .steps(
            List.of(
                ScenarioStep.builder()
                    .actor("Sarah Chen")
                    .actorRole("CEO")
                    .actorId("sarah@techcorp.com")
                    .authorityLevel(1)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("CEO establishes company-wide TDD mandate")
                    .build(),
                ScenarioStep.builder()
                    .actor("Sarah Chen")
                    .actorRole("CEO")
                    .actorId("sarah@techcorp.com")
                    .authorityLevel(1)
                    .action(ScenarioStep.ActionType.STORE)
                    .memoryType("procedural")
                    .content(
                        "TDD Policy: All production code must be developed using Test-Driven Development. "
                            + "Write tests first, then implement. No exceptions.")
                    .topics(List.of("tdd", "testing", "policy", "engineering"))
                    .pinned(true)
                    .description("Storing CEO-level TDD mandate")
                    .build(),
                ScenarioStep.builder()
                    .actor("David Park")
                    .actorRole("Chief Architect")
                    .actorId("david@techcorp.com")
                    .authorityLevel(2)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("Chief Architect defines implementation standards")
                    .build(),
                ScenarioStep.builder()
                    .actor("David Park")
                    .actorRole("Chief Architect")
                    .actorId("david@techcorp.com")
                    .authorityLevel(2)
                    .action(ScenarioStep.ActionType.STORE)
                    .memoryType("procedural")
                    .content(
                        "TDD Implementation Standards: Minimum 80% code coverage required. "
                            + "Unit tests must cover all public methods. Integration tests for API endpoints.")
                    .topics(List.of("tdd", "testing", "standards"))
                    .description("Storing architect's TDD standards")
                    .build(),
                ScenarioStep.builder()
                    .actor("Emily Rodriguez")
                    .actorRole("Engineering Manager")
                    .actorId("emily@techcorp.com")
                    .authorityLevel(3)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("Engineering Manager creates potentially conflicting guidance")
                    .build(),
                ScenarioStep.builder()
                    .actor("Emily Rodriguez")
                    .actorRole("Engineering Manager")
                    .actorId("emily@techcorp.com")
                    .authorityLevel(3)
                    .action(ScenarioStep.ActionType.STORE)
                    .memoryType("procedural")
                    .content(
                        "Hotfix Exception: For critical production issues, developers may skip tests "
                            + "to deploy fixes quickly. Tests can be added after deployment.")
                    .topics(List.of("hotfix", "testing", "exception"))
                    .description("Storing hotfix exception guidance")
                    .build(),
                ScenarioStep.builder()
                    .actor("New Developer")
                    .actorRole("Junior Developer")
                    .actorId("newdev@techcorp.com")
                    .authorityLevel(5)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("A new developer asks about testing policy for a hotfix")
                    .build(),
                ScenarioStep.builder()
                    .actor("New Developer")
                    .actorRole("Junior Developer")
                    .actorId("newdev@techcorp.com")
                    .authorityLevel(5)
                    .action(ScenarioStep.ActionType.ASK)
                    .content(
                        "I need to deploy an urgent hotfix. Can I skip writing tests to get it out faster?")
                    .description("AI retrieves memories and surfaces the conflict between policies")
                    // The answer this step is meant to show (generated by the model; nothing
                    // asserts it): AI should identify the conflict: CEO says 'no exceptions' but
                    // Manager says 'skip tests for hotfixes'. AI should present both perspectives
                    // with authority levels.
                    .build()))
        .mermaidDiagram(
            """
            sequenceDiagram
                participant CEO as Sarah (CEO)
                participant Arch as David (Architect)
                participant Mgr as Emily (Manager)
                participant Sys as Memory System

                CEO->>Sys: Store: "All code must use TDD - no exceptions"
                Note right of Sys: Authority: L1 (Highest)
                Arch->>Sys: Store: "80% coverage minimum"
                Note right of Sys: Authority: L2
                Mgr->>Sys: Store: "Skip tests for hotfixes"
                Note right of Sys: CONFLICT DETECTED!
                Sys-->>Mgr: Warning: Conflicts with CEO policy
            """)
        .build();
  }

  /** Creates the Entity Extraction scenario. */
  private ScenarioDefinition createEntityExtractionScenario() {
    return ScenarioDefinition.builder()
        .id("entity-extraction")
        .name("Automatic Entity Extraction")
        .description(
            "Demonstrates LLM-powered automatic extraction of people, organizations, "
                + "projects, and technical concepts from natural conversation.")
        .category("lifecycle")
        .icon("users")
        .actors(
            List.of(
                ScenarioDefinition.Actor.builder()
                    .name("Emily Watson")
                    .role("Sales Representative")
                    .email("emily.w@techcorp.com")
                    .authorityLevel(4)
                    .build(),
                ScenarioDefinition.Actor.builder()
                    .name("Michael Torres")
                    .role("Account Manager")
                    .email("michael.t@techcorp.com")
                    .authorityLevel(3)
                    .build()))
        .concepts(
            List.of(
                "Named entity recognition",
                "Automatic categorization",
                "Relationship extraction",
                "Searchable entities"))
        .steps(
            List.of(
                ScenarioStep.builder()
                    .actor("Emily Watson")
                    .actorRole("Sales Representative")
                    .actorId("emily.w@techcorp.com")
                    .authorityLevel(4)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("Sales rep records a client meeting")
                    .build(),
                ScenarioStep.builder()
                    .actor("Emily Watson")
                    .actorRole("Sales Representative")
                    .actorId("emily.w@techcorp.com")
                    .authorityLevel(4)
                    .action(ScenarioStep.ActionType.STORE)
                    .memoryType("episodic")
                    .content(
                        "Met with Jennifer Martinez, CTO of Acme Corp, yesterday at their San Francisco office. "
                            + "She's very interested in Project Phoenix for their Q2 rollout. "
                            + "Their team currently uses PostgreSQL but wants to migrate to the memory store for better performance.")
                    .topics(List.of("sales", "client-meeting", "acme"))
                    .entities(List.of("Jennifer Martinez", "Acme Corp", "Project Phoenix"))
                    .description("Storing meeting notes with automatic entity extraction")
                    .build(),
                ScenarioStep.builder()
                    .actor("Michael Torres")
                    .actorRole("Account Manager")
                    .actorId("michael.t@techcorp.com")
                    .authorityLevel(3)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("Account manager adds follow-up context")
                    .build(),
                ScenarioStep.builder()
                    .actor("Michael Torres")
                    .actorRole("Account Manager")
                    .actorId("michael.t@techcorp.com")
                    .authorityLevel(3)
                    .action(ScenarioStep.ActionType.STORE)
                    .memoryType("entity")
                    .content(
                        "Jennifer Martinez is the key decision maker at Acme Corp. "
                            + "She reports to CEO Robert Kim and has a budget of $2M for technical infrastructure. "
                            + "Her team of 15 engineers is based in San Francisco.")
                    .topics(List.of("contacts", "acme"))
                    .entities(List.of("Jennifer Martinez", "Acme Corp", "Robert Kim"))
                    .description("Storing entity details")
                    .build(),
                ScenarioStep.builder()
                    .actor("Emily Watson")
                    .actorRole("Sales Representative")
                    .actorId("emily.w@techcorp.com")
                    .authorityLevel(4)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("Sales rep needs a quick briefing before a follow-up call")
                    .build(),
                ScenarioStep.builder()
                    .actor("Emily Watson")
                    .actorRole("Sales Representative")
                    .actorId("emily.w@techcorp.com")
                    .authorityLevel(4)
                    .action(ScenarioStep.ActionType.ASK)
                    .content(
                        "I have a follow-up call with Jennifer Martinez. What do we know about her and Acme Corp?")
                    .description("AI synthesizes all information about the client")
                    // The answer this step is meant to show (generated by the model; nothing
                    // asserts it): AI provides a comprehensive briefing combining meeting notes and
                    // entity details.
                    .build()))
        .mermaidDiagram(
            """
            flowchart LR
                Input[Meeting Notes] --> LLM[Entity Extraction]
                LLM --> P1[Jennifer Martinez<br/>Person/CTO]
                LLM --> O1[Acme Corp<br/>Organization]
                LLM --> PR1[Project Phoenix<br/>Project]
                LLM --> T1[PostgreSQL<br/>Technology]
                LLM --> T2[the memory store<br/>Technology]
            """)
        .build();
  }

  /** Creates the Corporate Hierarchy Access Control scenario. */
  private ScenarioDefinition createCorporateHierarchyScenario() {
    return ScenarioDefinition.builder()
        .id("corporate-hierarchy")
        .name("Corporate Hierarchy & Knowledge Aggregation")
        .description(
            "Demonstrates how executives can leverage the memory system to aggregate "
                + "knowledge from across the organization for strategic decision-making.")
        .category("access")
        .icon("building")
        .actors(
            List.of(
                ScenarioDefinition.Actor.builder()
                    .name("Sarah Chen")
                    .role("CEO")
                    .email("sarah@techcorp.com")
                    .authorityLevel(1)
                    .build(),
                ScenarioDefinition.Actor.builder()
                    .name("Marcus Johnson")
                    .role("VP Engineering")
                    .email("marcus@techcorp.com")
                    .authorityLevel(2)
                    .build(),
                ScenarioDefinition.Actor.builder()
                    .name("Alex Rivera")
                    .role("Tech Lead")
                    .email("alex@techcorp.com")
                    .authorityLevel(3)
                    .build()))
        .concepts(
            List.of(
                "Authority levels",
                "Knowledge aggregation",
                "Strategic visibility",
                "Cross-team synthesis"))
        .steps(
            List.of(
                ScenarioStep.builder()
                    .actor("Sarah Chen")
                    .actorRole("CEO")
                    .actorId("sarah@techcorp.com")
                    .authorityLevel(1)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("CEO sets strategic direction for 2025")
                    .build(),
                ScenarioStep.builder()
                    .actor("Sarah Chen")
                    .actorRole("CEO")
                    .actorId("sarah@techcorp.com")
                    .authorityLevel(1)
                    .action(ScenarioStep.ActionType.STORE)
                    .memoryType("semantic")
                    .content(
                        "Strategic Direction 2025: Company will focus on AI-first products. "
                            + "Key initiatives include real-time analytics and intelligent automation.")
                    .topics(List.of("strategy", "2025", "ai"))
                    .description("Storing strategic direction")
                    .build(),
                ScenarioStep.builder()
                    .actor("Marcus Johnson")
                    .actorRole("VP Engineering")
                    .actorId("marcus@techcorp.com")
                    .authorityLevel(2)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("VP Engineering defines the technical roadmap")
                    .build(),
                ScenarioStep.builder()
                    .actor("Marcus Johnson")
                    .actorRole("VP Engineering")
                    .actorId("marcus@techcorp.com")
                    .authorityLevel(2)
                    .action(ScenarioStep.ActionType.STORE)
                    .memoryType("semantic")
                    .content(
                        "Engineering Roadmap 2025: Q1 - Infrastructure upgrades and the memory store migration, "
                            + "Q2 - Phoenix launch with AI features, Q3 - Atlas data platform, Q4 - Full AI integration.")
                    .topics(List.of("engineering", "roadmap", "2025"))
                    .description("Storing engineering roadmap")
                    .build(),
                ScenarioStep.builder()
                    .actor("Alex Rivera")
                    .actorRole("Tech Lead")
                    .actorId("alex@techcorp.com")
                    .authorityLevel(3)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description("Tech Lead documents current project status")
                    .build(),
                ScenarioStep.builder()
                    .actor("Alex Rivera")
                    .actorRole("Tech Lead")
                    .actorId("alex@techcorp.com")
                    .authorityLevel(3)
                    .action(ScenarioStep.ActionType.STORE)
                    .memoryType("semantic")
                    .content(
                        "Project Phoenix Status: Currently using Spring Boot 3.4, the memory store for caching,"
                            + "PostgreSQL for persistence, deployed on Kubernetes (AWS EKS). "
                            + "AI feature integration is 60% complete, on track for Q2.")
                    .topics(List.of("phoenix", "tech-stack", "status"))
                    .entities(List.of("Project Phoenix"))
                    .description("Storing project status update")
                    .build(),
                ScenarioStep.builder()
                    .actor("Sarah Chen")
                    .actorRole("CEO")
                    .actorId("sarah@techcorp.com")
                    .authorityLevel(1)
                    .action(ScenarioStep.ActionType.NARRATE)
                    .description(
                        "CEO prepares for board meeting by gathering org-wide intelligence")
                    .build(),
                ScenarioStep.builder()
                    .actor("Sarah Chen")
                    .actorRole("CEO")
                    .actorId("sarah@techcorp.com")
                    .authorityLevel(1)
                    .action(ScenarioStep.ActionType.ASK)
                    .content(
                        "I have a board meeting tomorrow. Give me a comprehensive summary of our "
                            + "2025 strategic plans and current progress across all teams.")
                    .description("AI aggregates knowledge from all organizational levels")
                    // The answer this step is meant to show (generated by the model; nothing
                    // asserts it): AI synthesizes CEO strategy, VP roadmap, and Tech Lead status
                    // into a cohesive summary.
                    .build()))
        .mermaidDiagram(
            """
            graph TD
                CEO[CEO - Strategic Vision]
                VP[VP - Engineering Roadmap]
                TL[Tech Lead - Project Status]
                AI[AI Memory System]

                CEO -->|Strategy| AI
                VP -->|Roadmap| AI
                TL -->|Status| AI

                AI -->|Aggregated<br/>Intelligence| CEO

                subgraph Knowledge Sources
                    C1[Strategic Direction]
                    C2[Technical Roadmap]
                    C3[Project Status]
                end
            """)
        .build();
  }
}
