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

import com.integrallis.memory.workbench.dto.Persona;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

/**
 * MVC Controller for the Agentic Memory Workbench UI.
 *
 * <p>Renders Thymeleaf templates for the workbench dashboard, scenario pages, and memory explorer.
 */
@Controller
public class WorkbenchController {

  /** Predefined personas for the chat interface. */
  private static final List<Persona> PERSONAS =
      List.of(
          Persona.builder()
              .id("alice")
              .name("Alice Chen")
              .description("Software engineer working on the Phoenix project")
              .avatar("AC")
              .color("#e91e63")
              .build(),
          Persona.builder()
              .id("bob")
              .name("Bob Martinez")
              .description("Product manager with upcoming travel plans")
              .avatar("BM")
              .color("#2196f3")
              .build(),
          Persona.builder()
              .id("carol")
              .name("Carol Johnson")
              .description("Data scientist interested in machine learning")
              .avatar("CJ")
              .color("#4caf50")
              .build(),
          Persona.builder()
              .id("david")
              .name("David Kim")
              .description("DevOps engineer managing deployments")
              .avatar("DK")
              .color("#ff9800")
              .build());

  @GetMapping("/")
  public String dashboard(Model model) {
    model.addAttribute("currentPage", "home");
    model.addAttribute("pageTitle", "Dashboard - Agentic Memory Workbench");
    return "index";
  }

  @GetMapping("/scenarios")
  public String scenarios(Model model) {
    model.addAttribute("currentPage", "scenarios");
    model.addAttribute("pageTitle", "Scenarios - Agentic Memory Workbench");
    return "scenarios";
  }

  @GetMapping("/scenarios/{scenarioId}")
  public String scenarioDetail(@PathVariable String scenarioId, Model model) {
    model.addAttribute("currentPage", "scenarios");
    model.addAttribute("scenarioId", scenarioId);
    model.addAttribute(
        "pageTitle", formatScenarioTitle(scenarioId) + " - Agentic Memory Workbench");
    return "scenario-detail";
  }

  @GetMapping("/explorer")
  public String explorer(Model model) {
    model.addAttribute("currentPage", "explorer");
    model.addAttribute("pageTitle", "Memory Explorer - Agentic Memory Workbench");
    return "explorer";
  }

  @GetMapping("/architecture")
  public String architecture(Model model) {
    model.addAttribute("currentPage", "architecture");
    model.addAttribute("pageTitle", "Architecture - Agentic Memory Workbench");
    return "architecture";
  }

  @GetMapping("/chat")
  public String chat(Model model) {
    model.addAttribute("currentPage", "chat");
    model.addAttribute("pageTitle", "Chat - Agentic Memory Workbench");
    model.addAttribute("sessionId", UUID.randomUUID().toString());
    model.addAttribute("personas", PERSONAS);
    model.addAttribute("defaultPersona", PERSONAS.get(0));
    return "chat";
  }

  private String formatScenarioTitle(String scenarioId) {
    return switch (scenarioId) {
      case "knowledge-sharing" -> "Knowledge Sharing";
      case "tdd-policy" -> "TDD Policy Cascade";
      case "entity-extraction" -> "Entity Extraction";
      case "corporate-hierarchy" -> "Corporate Hierarchy";
      default -> "Scenario";
    };
  }
}
