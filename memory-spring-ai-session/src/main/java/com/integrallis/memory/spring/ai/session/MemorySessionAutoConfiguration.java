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

import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.MemoryAutoConfiguration;
import com.integrallis.memory.spring.ai.MemoryProperties;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Path;
import org.springframework.ai.session.SessionRepository;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Registers a {@link MemorySessionRepository} as the application's Spring AI {@link
 * SessionRepository} (#444), so that Spring AI 2.1's own {@code SessionServiceAutoConfiguration}
 * builds its {@code SessionService}, with the time to live {@code spring.ai.session.time-to-live}
 * names, on memory's store.
 *
 * <p>With {@code integrallis.memory.data-dir} set, the sessions are kept in the {@value #DIRECTORY}
 * directory inside it, in memory-store-embedded's append-only log, beside the memories the {@code
 * Memory} facade keeps there; without it they are kept in memory for the life of the application,
 * as the facade's are. The repository serves {@code integrallis.memory.tenant}.
 *
 * <p><b>Opt-in</b> (owner decision 2026-12-06): nothing is registered unless {@code
 * integrallis.memory.session.enabled=true}, so an application's JDBC or other repository is
 * untouched by the module being on the classpath. Enabled, it is ordered before Spring AI's session
 * service and its JDBC repository and backs off when the application declares a {@code
 * SessionRepository} of its own; {@code integrallis.memory.enabled=false} turns off the whole
 * memory configuration, this included. Spring AI deletes expired sessions only when {@code
 * SessionService.deleteExpiredSessions} is called; this module does not schedule it.
 */
@AutoConfiguration(
    after = MemoryAutoConfiguration.class,
    beforeName = {
      "org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration",
      "org.springframework.ai.model.session.jdbc.autoconfigure.JdbcSessionRepositoryAutoConfiguration"
    })
@ConditionalOnClass(SessionRepository.class)
@ConditionalOnProperty(
    name = "integrallis.memory.enabled",
    havingValue = "true",
    matchIfMissing = true)
@ConditionalOnProperty(name = "integrallis.memory.session.enabled", havingValue = "true")
@EnableConfigurationProperties(MemoryProperties.class)
public class MemorySessionAutoConfiguration {

  /** The directory, inside {@code integrallis.memory.data-dir}, that holds the sessions. */
  public static final String DIRECTORY = "spring-ai-session";

  /** The repository, persistent under the memory data directory when one is set. */
  @Bean(destroyMethod = "close")
  @ConditionalOnMissingBean(SessionRepository.class)
  public MemorySessionRepository memorySessionRepository(MemoryProperties properties) {
    var builder = MemorySessionRepository.builder().tenant(properties.getTenant());
    if (properties.getDataDir().isBlank()) {
      builder.documents(new InMemoryDocumentStore());
    } else {
      builder.persistentIn(Path.of(properties.getDataDir()).resolve(DIRECTORY));
    }
    return builder.build();
  }

  /**
   * Wraps the application's compaction strategies so that what they drop is forwarded into the
   * {@code Memory} bean's working memory (#445), under the session's principal, or {@code
   * integrallis.memory.subject} when it names none. A bean, not an installed wrapper: the
   * application wraps the strategy where it configures compaction.
   */
  @Bean
  @ConditionalOnBean({Memory.class, MemorySessionRepository.class})
  @ConditionalOnMissingBean
  public CompactionForwarding compactionForwarding(
      Memory memory, MemorySessionRepository repository, MemoryProperties properties) {
    return new CompactionForwarding(memory, repository, properties.getSubject());
  }

  /**
   * Registers {@link SessionErasure} on the {@code Memory} bean's builder (#445 review), so every
   * erasure deletes the erased principal's sessions from this repository and compacts them off the
   * disk, and the erasure is certified only once the session store's compaction has succeeded.
   * Registered through the builder, so an erasure resumed when the memory is built reaches the
   * session log too.
   */
  @Bean
  @ConditionalOnBean(MemorySessionRepository.class)
  public com.integrallis.memory.spring.ai.MemoryBuilderCustomizer sessionErasure(
      MemorySessionRepository repository, MemoryProperties properties) {
    return builder -> SessionErasure.register(builder, repository, properties.getSubject());
  }

  /**
   * Refuses to start when a {@code Memory} bean exists whose erasures do not reach the session log
   * (third review): an application that defines its own {@code Memory} bypasses the builder
   * customizer, and its erasures would silently leave the principal's Spring AI sessions behind.
   * Such an application calls {@code SessionErasure.register} on its builder.
   */
  @Bean
  @ConditionalOnBean(MemorySessionRepository.class)
  public org.springframework.beans.factory.SmartInitializingSingleton sessionErasureCheck(
      MemorySessionRepository repository,
      org.springframework.beans.factory.ListableBeanFactory beans) {
    return () -> {
      // Every Memory bean, by name: one registered Memory does not vouch for another (fourth
      // review), and two Memory beans give this message, not an ambiguous-bean error.
      for (var entry : beans.getBeansOfType(Memory.class).entrySet()) {
        var built = entry.getValue();
        if (built.erasurePurge().guardFailures() > 0) {
          System.getLogger(MemorySessionAutoConfiguration.class.getName())
              .log(
                  System.Logger.Level.WARNING,
                  "{0} restore-guard failures when Memory bean {1} resumed its erasures; those"
                      + " erasures stay uncertified until a purge pass succeeds",
                  built.erasurePurge().guardFailures(),
                  entry.getKey());
        }
        if (repository.refused(built)) {
          var servedBy =
              beans.getBeansOfType(Memory.class).entrySet().stream()
                  .filter(other -> repository.erasedBy(other.getValue()))
                  .map(java.util.Map.Entry::getKey)
                  .findFirst()
                  .orElse("another Memory");
          throw new IllegalStateException(
              "Memory beans '"
                  + servedBy
                  + "' and '"
                  + entry.getKey()
                  + "' are both registered on one MemorySessionRepository; one repository serves"
                  + " one Memory: give each its own repository");
        }
        if (!repository.erasedBy(built)) {
          throw new IllegalStateException(
              "integrallis.memory.session.enabled=true, but the erasures of Memory bean '"
                  + entry.getKey()
                  + "' do not reach the Spring AI session log: call"
                  + " SessionErasure.register(builder, memorySessionRepository, subject) on the"
                  + " builder of that Memory bean");
        }
      }
    };
  }

  /**
   * Answers {@code searchEvents}, and Spring AI's {@code conversation_search}, with keyword matches
   * and then semantic hits (#443), over the memory repository. Off unless {@code
   * integrallis.memory.session.semantic-search.enabled=true}. The published evaluation found no
   * consistent improvement in its primary ANY mode; see {@link SemanticSearchSessionRepository}.
   * Enabled, it needs an {@code Embedder} bean and the application-chosen {@code
   * integrallis.memory.session.semantic-search.min-similarity}, which has no general default.
   * Primary, so Spring AI's session service is built on it.
   */
  @Bean
  @org.springframework.context.annotation.Primary
  @ConditionalOnBean(MemorySessionRepository.class)
  @ConditionalOnProperty(
      name = "integrallis.memory.session.semantic-search.enabled",
      havingValue = "true")
  public SemanticSearchSessionRepository semanticSearchSessionRepository(
      MemorySessionRepository repository,
      org.springframework.beans.factory.ObjectProvider<
              com.integrallis.memory.api.inference.Embedder>
          embedders,
      org.springframework.core.env.Environment environment) {
    var embedder = embedders.getIfAvailable();
    if (embedder == null) {
      throw new IllegalStateException(
          "integrallis.memory.session.semantic-search.enabled=true needs a"
              + " com.integrallis.memory.api.inference.Embedder bean");
    }
    var floor =
        environment.getProperty(
            "integrallis.memory.session.semantic-search.min-similarity", Double.class);
    if (floor == null) {
      throw new IllegalStateException(
          "integrallis.memory.session.semantic-search.enabled=true needs"
              + " integrallis.memory.session.semantic-search.min-similarity: the floor a semantic"
              + " hit must reach is application-specific, so it has no default");
    }
    return SemanticSearchSessionRepository.builder()
        .delegate(repository)
        .embedder(embedder)
        .minSimilarity(floor)
        .build();
  }

  /**
   * Writes what the recall advisor put in front of the model for a session call into the session's
   * log, as a {@code MEMORY.RECALL} event (#446). Installed on the auto-configured recall advisor.
   */
  @Bean
  @ConditionalOnMissingBean
  public SessionRecallEvents sessionRecallEvents(
      org.springframework.beans.factory.ObjectProvider<
              org.springframework.ai.session.SessionService>
          service) {
    return new SessionRecallEvents(service::getIfAvailable);
  }

  /**
   * Promotes a session's working memory and logs the admission in the session as a {@code
   * MEMORY.ADMIT} event (#446).
   */
  @Bean
  @ConditionalOnBean({Memory.class, MemorySessionRepository.class})
  @ConditionalOnMissingBean
  public SessionPromotion sessionPromotion(
      Memory memory,
      MemorySessionRepository repository,
      MemoryProperties properties,
      org.springframework.beans.factory.ObjectProvider<
              org.springframework.ai.session.SessionService>
          service) {
    return new SessionPromotion(
        memory, repository, properties.getSubject(), service::getIfAvailable);
  }
}
