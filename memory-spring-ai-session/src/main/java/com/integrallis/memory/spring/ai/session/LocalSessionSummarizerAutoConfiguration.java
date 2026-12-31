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

import org.springframework.ai.session.compaction.CompactionSummarizer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Opt-in local session summarization. An explicit marker coordinate is required until the dialogue
 * qualification selects a default. Applications' own summarizers always take precedence.
 */
@AutoConfiguration(after = MemorySessionAutoConfiguration.class)
@ConditionalOnClass(CompactionSummarizer.class)
@ConditionalOnProperty(
    name = "integrallis.memory.enabled",
    havingValue = "true",
    matchIfMissing = true)
@ConditionalOnProperty(name = "integrallis.memory.session.enabled", havingValue = "true")
@ConditionalOnProperty(name = "integrallis.memory.session.summarizer.enabled", havingValue = "true")
public class LocalSessionSummarizerAutoConfiguration {
  @Bean(destroyMethod = "close")
  @ConditionalOnMissingBean(CompactionSummarizer.class)
  public LocalSessionSummarizer localSessionSummarizer(Environment environment) {
    var prefix = "integrallis.memory.session.summarizer.";
    var model = environment.getRequiredProperty(prefix + "model");
    var maxTokens =
        environment.getProperty(
            prefix + "max-tokens", Integer.class, LocalSessionSummarizer.DEFAULT_MAX_TOKENS);
    return LocalSessionSummarizer.builder(model).maxTokens(maxTokens).build();
  }
}
