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
package com.integrallis.memory.server;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Early wiring so every LocalModels bean, including custom model providers, shares one budget. */
@Configuration(proxyBeanMethods = false)
public class InferenceBudgetConfiguration {
  @Bean(destroyMethod = "close")
  static InferenceBudget localInferenceBudget(Environment environment) {
    return new InferenceBudget(
        environment.getProperty(
            "memory.server.inference.local-generation.enabled", Boolean.class, true),
        environment.getProperty(
            "memory.server.inference.local-generation.workers", Integer.class, 2),
        environment.getProperty(
            "memory.server.inference.local-generation.queue-capacity", Integer.class, 32));
  }
}
