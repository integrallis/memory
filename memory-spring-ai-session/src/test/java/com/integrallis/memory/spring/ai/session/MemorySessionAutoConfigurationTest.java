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

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.MemoryAutoConfiguration;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * What adding the module does in a Spring Boot application, through Spring AI 2.1's own {@link
 * SessionServiceAutoConfiguration}: the {@link SessionService} it builds runs on memory's store,
 * with the time to live {@code spring.ai.session.time-to-live} names (#444).
 */
class MemorySessionAutoConfigurationTest {

  @Configuration
  static class WithEmbedder {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  @Configuration
  static class WithOwnRepository {
    @Bean
    SessionRepository sessionRepository() {
      return InMemorySessionRepository.builder().build();
    }
  }

  /** The module as an application that has not opted in has it: on the classpath, nothing set. */
  private final ApplicationContextRunner notOptedIn =
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  MemoryAutoConfiguration.class,
                  MemorySessionAutoConfiguration.class,
                  SessionServiceAutoConfiguration.class))
          .withUserConfiguration(WithEmbedder.class);

  /** The module opted into (owner decision 2026-12-06: opt-in only). */
  private final ApplicationContextRunner runner =
      notOptedIn.withPropertyValues("integrallis.memory.session.enabled=true");

  @Test
  void theSessionServiceRunsOnMemorysStoreInTheDataDirectoryAndHonorsTheTimeToLive(
      @TempDir Path dataDir) {
    var created = new AtomicReference<Session>();
    var properties =
        new String[] {
          "integrallis.memory.data-dir=" + dataDir,
          "integrallis.memory.tenant=acme",
          "spring.ai.session.time-to-live=PT2H"
        };
    runner
        .withPropertyValues(properties)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(Memory.class);
              assertThat(context.getBean(SessionRepository.class))
                  .isInstanceOf(MemorySessionRepository.class);
              assertThat(context.getBean(MemorySessionRepository.class).tenant()).isEqualTo("acme");
              var service = context.getBean(SessionService.class);
              var session =
                  service.create(
                      CreateSessionRequest.builder()
                          .id("chat-1")
                          .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
                          .build());
              assertThat(session.expiresAt())
                  .isEqualTo(session.createdAt().plus(Duration.ofHours(2)));
              service.appendMessage(
                  "chat-1", new org.springframework.ai.chat.messages.UserMessage("hello"));
              created.set(session);
            });

    // A restart of the application finds the session, its expiry and its log in the data
    // directory, and the service's sweep removes it only once that expiry has passed.
    runner
        .withPropertyValues(properties)
        .run(
            context -> {
              var service = context.getBean(SessionService.class);
              var session = service.findById("chat-1");
              assertThat(session).isNotNull();
              assertThat(session.expiresAt()).isEqualTo(created.get().expiresAt());
              assertThat(service.getMessages("chat-1"))
                  .extracting(org.springframework.ai.chat.messages.Message::getText)
                  .containsExactly("hello");

              Instant createdAt = created.get().createdAt();
              assertThat(service.deleteExpiredSessions(createdAt.plus(Duration.ofHours(1))))
                  .isZero();
              assertThat(service.findById("chat-1")).isNotNull();
              assertThat(service.deleteExpiredSessions(createdAt.plus(Duration.ofHours(3))))
                  .isEqualTo(1);
              assertThat(service.findById("chat-1")).isNull();
            });
  }

  @Test
  void addingTheModuleRegistersTheAutoConfiguration() {
    var registered =
        org.springframework.boot.context.annotation.ImportCandidates.load(
            org.springframework.boot.autoconfigure.AutoConfiguration.class,
            getClass().getClassLoader());
    assertThat(registered).contains(MemorySessionAutoConfiguration.class.getName());
  }

  @Test
  void withoutADataDirectoryTheRepositoryIsInMemory() {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          var service = context.getBean(SessionService.class);
          service.create(CreateSessionRequest.builder().id("chat-1").build());
          assertThat(context.getBean(MemorySessionRepository.class).findById("chat-1")).isNotNull();
          assertThat(context.getBean(MemorySessionRepository.class).tenant()).isEqualTo("default");
        });
  }

  @Test
  void anApplicationsOwnRepositoryIsKept() {
    runner
        .withUserConfiguration(WithOwnRepository.class)
        .run(
            context -> {
              assertThat(context).hasSingleBean(SessionRepository.class);
              assertThat(context).doesNotHaveBean(MemorySessionRepository.class);
              assertThat(context.getBean(SessionRepository.class))
                  .isInstanceOf(InMemorySessionRepository.class);
            });
  }

  @Test
  void withoutOptingInNothingIsRegisteredAndAnApplicationsRepositoryIsUntouched() {
    notOptedIn.run(
        context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(MemorySessionRepository.class);
          assertThat(context).doesNotHaveBean(SessionRepository.class);
        });
    notOptedIn
        .withUserConfiguration(WithOwnRepository.class)
        .run(
            context -> {
              assertThat(context).doesNotHaveBean(MemorySessionRepository.class);
              assertThat(context.getBean(SessionRepository.class))
                  .isInstanceOf(InMemorySessionRepository.class);
              assertThat(context.getBean(SessionService.class)).isNotNull();
            });
  }

  @Test
  void theRepositoryCanBeSwitchedOff() {
    notOptedIn
        .withPropertyValues("integrallis.memory.session.enabled=false")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).doesNotHaveBean(SessionRepository.class);
              assertThat(context).doesNotHaveBean(SessionService.class);
            });
    runner
        .withPropertyValues("integrallis.memory.enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean(SessionRepository.class));
  }

  @Configuration
  static class WithOwnMemory {
    @Bean(destroyMethod = "close")
    Memory memory() {
      return Memory.builder().embedder(new WithEmbedder().embedder()).build();
    }
  }

  @Configuration
  static class WithOwnMemoryThatRegistersSessionErasure {
    @Bean(destroyMethod = "close")
    Memory memory(MemorySessionRepository repository) {
      var builder = Memory.builder().embedder(new WithEmbedder().embedder());
      SessionErasure.register(builder, repository, "default");
      return builder.build();
    }
  }

  @Test
  void j7bAnApplicationsOwnMemoryWithoutSessionErasureStopsTheContext() {
    // Third review: its erasures would silently leave the Spring AI session log untouched.
    runner
        .withUserConfiguration(WithOwnMemory.class)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .hasStackTraceContaining("SessionErasure.register");
            });
  }

  @Test
  void anApplicationsOwnMemoryThatRegistersSessionErasureStarts() {
    runner
        .withUserConfiguration(WithOwnMemoryThatRegistersSessionErasure.class)
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Configuration
  static class WithTwoMemoriesOneRegistered {
    @Bean(destroyMethod = "close")
    @org.springframework.context.annotation.Primary
    Memory memory(MemorySessionRepository repository) {
      var builder = Memory.builder().embedder(new WithEmbedder().embedder());
      SessionErasure.register(builder, repository, "default");
      return builder.build();
    }

    @Bean(destroyMethod = "close")
    Memory otherMemory() {
      return Memory.builder().embedder(new WithEmbedder().embedder()).build();
    }
  }

  @Test
  void theErasureCheckIsPerMemoryBean() {
    // Fourth review: registering one Memory must not vouch for another whose erasures would skip
    // the session log.
    runner
        .withUserConfiguration(WithTwoMemoriesOneRegistered.class)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .hasStackTraceContaining("SessionErasure.register")
                  .hasStackTraceContaining("otherMemory");
            });
  }

  @Configuration
  static class WithTwoMemoriesBothRegistered {
    @Bean(destroyMethod = "close")
    @org.springframework.context.annotation.Primary
    Memory memory(MemorySessionRepository repository) {
      var builder = Memory.builder().embedder(new WithEmbedder().embedder());
      SessionErasure.register(builder, repository, "default");
      return builder.build();
    }

    @Bean(destroyMethod = "close")
    Memory otherMemory(MemorySessionRepository repository) {
      var builder = Memory.builder().embedder(new WithEmbedder().embedder());
      SessionErasure.register(builder, repository, "default");
      return builder.build();
    }
  }

  @Test
  void twoMemoryBeansOnOneRepositoryStopTheContextNamingBoth() {
    // Fifth review (K6): one repository serves one Memory.
    runner
        .withUserConfiguration(WithTwoMemoriesBothRegistered.class)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .hasStackTraceContaining("'memory'")
                  .hasStackTraceContaining("'otherMemory'")
                  .hasStackTraceContaining("one repository serves one Memory");
            });
  }
}
