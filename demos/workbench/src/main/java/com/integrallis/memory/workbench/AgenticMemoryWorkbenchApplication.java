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
package com.integrallis.memory.workbench;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Agentic Memory Workbench - interactive demonstration of the Integrallis memory library.
 *
 * <p>This application showcases:
 *
 * <ul>
 *   <li>All 6 memory types (episodic, semantic, procedural, entity, workflow, toolbox)
 *   <li>Multi-user security with corporate hierarchy
 *   <li>Entity extraction and relationship tracking
 *   <li>Cross-hierarchy conflict detection and resolution
 *   <li>MCP tools and OpenAI function calling
 *   <li>Real-time memory operations visualization
 * </ul>
 */
@SpringBootApplication(
    scanBasePackages = {"com.integrallis.memory.workbench", "com.integrallis.memory.workbench"})
@EnableScheduling
public class AgenticMemoryWorkbenchApplication {

  public static void main(String[] args) {
    SpringApplication.run(AgenticMemoryWorkbenchApplication.class, args);
  }
}
