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
  public Memory memory(
      Embedder embedder,
      MemoryProperties properties,
      org.springframework.beans.factory.ObjectProvider<
              com.integrallis.memory.api.inference.Reranker>
          rerankers,
      org.springframework.beans.factory.ObjectProvider<MemoryBuilderCustomizer> customizers) {
    var builder = Memory.builder().embedder(embedder);
    retrieval(builder, properties, rerankers);
    // Stores beside the facade register their erasure and purge steps here, before the build
    // resumes erasures (memory-spring-ai-session, #445 review).
    customizers.orderedStream().forEach(customizer -> customizer.customize(builder));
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
   * The retrieval switches and the rerank stage, from {@code integrallis.memory.retrieval.*} and
   * {@code integrallis.memory.rerank.*}. A switch with nothing to act on stops the context rather
   * than being accepted and doing nothing: a gate without the reranker, the intent gate's {@code
   * model} value (no model-backed classifier exists), an unknown value.
   */
  static void retrieval(
      Memory.Builder builder,
      MemoryProperties properties,
      org.springframework.beans.factory.ObjectProvider<
              com.integrallis.memory.api.inference.Reranker>
          rerankers) {
    var retrieval = properties.getRetrieval();
    var rerank = properties.getRerank().isEnabled();
    var fusion =
        switch (retrieval.getFusion().strip().toLowerCase(java.util.Locale.ROOT)) {
          case "rrf" -> com.integrallis.memory.api.query.FusionType.RRF;
          case "additive" -> com.integrallis.memory.api.query.FusionType.ADDITIVE;
          case "adaptive" -> com.integrallis.memory.api.query.FusionType.ADAPTIVE;
          default ->
              throw new IllegalArgumentException(
                  "unknown integrallis.memory.retrieval.fusion '"
                      + retrieval.getFusion()
                      + "' — expected rrf, additive or adaptive");
        };
    var gate = retrieval.getDifficultyGate();
    if (!(gate >= 0.0f && gate <= 1.0f)) {
      throw new IllegalArgumentException(
          "integrallis.memory.retrieval.difficulty-gate must be in [0, 1] (0 is off): " + gate);
    }
    if (gate > 0.0f && !rerank) {
      throw new IllegalArgumentException(
          "integrallis.memory.retrieval.difficulty-gate needs integrallis.memory.rerank.enabled=true:"
              + " the gate only decides when to skip the reranker");
    }
    com.integrallis.memory.api.inference.IntentClassifier intent =
        switch (retrieval.getIntentGate().strip().toLowerCase(java.util.Locale.ROOT)) {
          case "off" -> null;
          case "heuristic" -> {
            if (!rerank) {
              throw new IllegalArgumentException(
                  "integrallis.memory.retrieval.intent-gate=heuristic needs"
                      + " integrallis.memory.rerank.enabled=true: the gate only decides when to"
                      + " skip the reranker");
            }
            yield new com.integrallis.memory.core.inference.HeuristicIntentClassifier();
          }
          case "model" ->
              throw new IllegalArgumentException(
                  "integrallis.memory.retrieval.intent-gate=model: no model-backed intent"
                      + " classifier exists yet (#391); use heuristic or off");
          default ->
              throw new IllegalArgumentException(
                  "unknown integrallis.memory.retrieval.intent-gate '"
                      + retrieval.getIntentGate()
                      + "' — expected off or heuristic");
        };
    builder.retrieval(
        com.integrallis.memory.api.query.RetrievalSettings.defaults()
            .withFusionType(fusion)
            .withDifficultyGateThreshold(gate));
    builder.intentClassifier(intent);
    if (rerank) {
      var reranker = rerankers.getIfAvailable();
      if (reranker == null) {
        throw new IllegalArgumentException(
            "integrallis.memory.rerank.enabled=true needs a"
                + " com.integrallis.memory.api.inference.Reranker bean");
      }
      builder.reranker(reranker, properties.getRerank().getOverFetch());
    }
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
      Memory memory,
      MemoryProperties properties,
      org.springframework.beans.factory.ObjectProvider<ConversationCaptureAdvisor.CapturedElsewhere>
          elsewhere) {
    var builder =
        ConversationCaptureAdvisor.builder()
            .sessions(memory.sessions())
            .conversationScoped(properties.getTenant(), properties.getSubject())
            .writerTrust(captureWriterTrust(properties.getCapture().getWriterTrust()));
    // Another path that captures some calls itself (memory-spring-ai-session, #446): those calls
    // are left to it, so a turn is captured once.
    var others = elsewhere.orderedStream().toList();
    if (others.size() == 1) {
      builder.capturedElsewhere(others.getFirst());
    } else if (others.size() > 1) {
      throw new IllegalStateException(
          "more than one ConversationCaptureAdvisor.CapturedElsewhere bean: " + others);
    }
    return builder.build();
  }

  /**
   * {@code integrallis.memory.capture.writer-trust} (#658): {@code reported} or {@code untrusted}.
   * Anything else stops the context, a level above REPORTED included: the advisor records only a
   * hold, so a raise would silently do nothing.
   */
  static com.integrallis.memory.api.provenance.Trust captureWriterTrust(String configured) {
    var level = configured == null ? "" : configured.strip().toLowerCase(java.util.Locale.ROOT);
    return switch (level) {
      case "reported" -> com.integrallis.memory.api.provenance.Trust.REPORTED;
      case "untrusted" -> com.integrallis.memory.api.provenance.Trust.UNTRUSTED;
      default ->
          throw new IllegalArgumentException(
              "unknown integrallis.memory.capture.writer-trust '"
                  + configured
                  + "' — expected reported or untrusted (capture records a hold, never a raise)");
    };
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
      Memory memory,
      Embedder embedder,
      MemoryProperties properties,
      org.springframework.beans.factory.ObjectProvider<MemoryRecallAdvisor.RecallListener>
          listeners) {
    var builder =
        MemoryRecallAdvisor.builder()
            .store(memory.secured())
            .actingAs(
                Principal.user(properties.getSubject(), properties.getTenant()),
                MemoryScope.of(properties.getTenant(), properties.getSubject()))
            .embedder(embedder)
            .limit(properties.getRecall().getLimit())
            // #73: the injected context's ceiling and packing, enforced by the library.
            .budgetTokens(properties.getRecall().getBudgetTokens())
            .packing(
                com.integrallis.memory.api.packing.PackingStrategy.parse(
                    properties.getRecall().getPacking()));
    // Told what each call recalled (memory-spring-ai-session logs it in the session, #446).
    var all = listeners.orderedStream().toList();
    if (!all.isEmpty()) {
      builder.listener(
          (context, scope, query, injected) ->
              all.forEach(listener -> listener.recalled(context, scope, query, injected)));
    }
    return builder.build();
  }
}
