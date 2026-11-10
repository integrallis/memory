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
package com.integrallis.memory.spring.ai;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Wires this memory system into a Spring Boot application.
 *
 * <p>The one thing an application must supply is an {@link Embedder} bean — the same argument the
 * facade cannot default. Given that, adding the dependency yields a {@link Memory} facade, an
 * advisor that captures each exchange into working memory, and (on request) an advisor that grounds
 * answers in recalled memories. Conversation history is not taken over: the application's own
 * chat-memory or session mechanism keeps that job, and this library adds the long-term layer beside
 * it.
 *
 * <p>Two deliberate restraints. Everything that costs tokens or changes prompts is <b>opt-in</b>:
 * the recall advisor does not register unless asked, because an advisor silently rewriting every
 * prompt is a surprise an application should have to accept. And every bean is
 * {@code @ConditionalOnMissingBean}, so an application that builds its own {@code Memory} — with
 * its own stores, security evaluator or PII policy — keeps it, and this configuration steps aside.
 */
@AutoConfiguration
@ConditionalOnClass({
  Memory.class,
  org.springframework.ai.chat.client.advisor.api.BaseAdvisor.class
})
@ConditionalOnProperty(
    name = "integrallis.memory.enabled",
    havingValue = "true",
    matchIfMissing = true)
@EnableConfigurationProperties(MemoryProperties.class)
public class MemoryAutoConfiguration {

  /**
   * The memory system, persisting under {@code integrallis.memory.data-dir} when one is set.
   * Restored memories are re-indexed at startup, because a store that answers {@code get} but not
   * {@code recall} looks like a retrieval bug rather than a missing step.
   */
  @Bean(destroyMethod = "close")
  @ConditionalOnBean(Embedder.class)
  @ConditionalOnMissingBean
  public Memory memory(Embedder embedder, MemoryProperties properties) {
    var builder = Memory.builder().embedder(embedder);
    if (!properties.getDataDir().isBlank()) {
      builder.persistentIn(java.nio.file.Path.of(properties.getDataDir()));
      // No admission journal in this starter, declared (#317): a persistent memory's purge
      // otherwise waits for one to be attached before it certifies an erasure.
      builder.admissionJournal(com.integrallis.memory.api.admission.AdmissionJournal.none());
    }
    var memory = builder.build();
    if (!properties.getDataDir().isBlank()) {
      memory.reindexAll();
    }
    return memory;
  }

  /**
   * The advisor that feeds each exchange into working memory. A bean, not an installed advisor: an
   * application adds it to its {@code ChatClient} beside whatever keeps its history, and names
   * conversations with the same context key its chat-memory advisor already uses.
   */
  @Bean
  @ConditionalOnBean(Memory.class)
  @ConditionalOnMissingBean
  public ConversationCaptureAdvisor conversationCaptureAdvisor(
      Memory memory, MemoryProperties properties) {
    return ConversationCaptureAdvisor.builder()
        .sessions(memory.sessions())
        .conversationScoped(properties.getTenant(), properties.getSubject())
        .build();
  }

  /**
   * The advisor that grounds answers in recalled memories. Off unless asked, and bound to the
   * configured tenant and subject — an application with real principals should register its own
   * with a principal mapping rather than relying on these defaults.
   */
  @Bean
  @ConditionalOnBean(Memory.class)
  @ConditionalOnProperty(name = "integrallis.memory.recall.enabled", havingValue = "true")
  @ConditionalOnMissingBean
  public MemoryRecallAdvisor memoryRecallAdvisor(
      Memory memory, Embedder embedder, MemoryProperties properties) {
    return MemoryRecallAdvisor.builder()
        .store(memory.secured())
        .actingAs(
            Principal.user(properties.getSubject(), properties.getTenant()),
            MemoryScope.of(properties.getTenant(), properties.getSubject()))
        .embedder(embedder)
        .limit(properties.getRecall().getLimit())
        .build();
  }
}
