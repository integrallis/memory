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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.inference.ChatModel;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.compaction.SummaryRequest;
import org.springframework.ai.session.compaction.TurnCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;

class LocalSessionSummarizerTest {
  @Test
  void theFrameworkBuildsThePromptAndTheRuntimeIsLazyAndOwned() {
    var opened = new AtomicInteger();
    var model = new Model();
    var summarizer =
        new LocalSessionSummarizer(
            () -> {
              opened.incrementAndGet();
              return model;
            },
            128);
    assertThat(opened).hasValue(0);
    var messages = summarizer.summarize(request());
    assertThat(opened).hasValue(1);
    assertThat(model.system).isNotBlank();
    assertThat(model.user).contains("Leeds", "office");
    assertThat(model.cap).isEqualTo(128);
    var summary =
        messages.stream()
            .filter(m -> m.getMessageType() == MessageType.ASSISTANT)
            .findFirst()
            .orElseThrow();
    assertThat(summary.getText()).isEqualTo("The office is in Leeds.");
    assertThat(summary.getMetadata()).containsEntry(LocalSessionSummarizer.MODEL, model.id());
    summarizer.summarize(request());
    assertThat(opened).hasValue(1);
    summarizer.close();
    summarizer.close();
    assertThat(model.closed).isEqualTo(1);
    assertThatThrownBy(() -> summarizer.summarize(request()))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void aFailedModelLeavesTheViewUncompactedAndNeverFallsBackToHostedInference() {
    var model = new Model();
    model.fail = true;
    try (var summarizer = new LocalSessionSummarizer(() -> model, 128)) {
      assertThat(summarizer.summarize(request())).isEmpty();
      assertThat(model.calls).isEqualTo(1);
    }
  }

  @Test
  void compactionPersistsTheActualModelOnItsBoundaryAndSurvivesReopening(@TempDir Path dir) {
    try (var repository =
            MemorySessionRepository.builder().tenant("acme").persistentIn(dir).build();
        var summarizer = new LocalSessionSummarizer(Model::new, 128)) {
      var service = DefaultSessionService.builder().sessionRepository(repository).build();
      service.create(CreateSessionRequest.builder().id("s").build());
      for (var event : request().covered()) service.appendEvent(event);
      service.appendEvent(
          SessionEvent.builder().sessionId("s").message(new UserMessage("What next?")).build());
      var result =
          service.compact(
              "s",
              new TurnCountTrigger(1),
              WindowCompactionStrategy.builder().lastTurns(1).summarizer(summarizer).build());
      assertThat(result.isUnchanged()).isFalse();
      var boundary =
          service.getEvents("s", EventFilter.all()).stream()
              .filter(e -> e.getType().equals(EventType.COMPACTION))
              .findFirst()
              .orElseThrow();
      assertThat(boundary.getMetadata())
          .containsEntry(LocalSessionSummarizer.MODEL, new Model().id());
    }
    try (var repository =
        MemorySessionRepository.builder().tenant("acme").persistentIn(dir).build()) {
      var boundary =
          repository.findEvents("s", EventFilter.all()).stream()
              .filter(e -> e.getType().equals(EventType.COMPACTION))
              .findFirst()
              .orElseThrow();
      assertThat(boundary.getMetadata())
          .containsEntry(LocalSessionSummarizer.MODEL, new Model().id());
    }
  }

  @Test
  void aModelFailureDoesNotAdvanceTheRealCompactionBoundary() {
    var model = new Model();
    model.fail = true;
    try (var repository =
            MemorySessionRepository.builder()
                .tenant("acme")
                .documents(new com.integrallis.memory.store.embedded.InMemoryDocumentStore())
                .build();
        var summarizer = new LocalSessionSummarizer(() -> model, 128)) {
      var service = DefaultSessionService.builder().sessionRepository(repository).build();
      service.create(CreateSessionRequest.builder().id("s").build());
      for (var event : request().covered()) service.appendEvent(event);
      service.appendEvent(
          SessionEvent.builder().sessionId("s").message(new UserMessage("What next?")).build());
      var before = service.getEvents("s", EventFilter.all());
      var version = service.getEventVersion("s");
      var result =
          service.compact(
              "s",
              new TurnCountTrigger(1),
              WindowCompactionStrategy.builder().lastTurns(1).summarizer(summarizer).build());
      assertThat(result.isUnchanged()).isTrue();
      assertThat(service.getEventVersion("s")).isEqualTo(version);
      assertThat(service.getEvents("s", EventFilter.all())).isEqualTo(before);
    }
  }

  @Test
  void theLocalModelsContextBoundIsABuilderOptionDefaulting8192() {
    var coordinate = "modeljars:org.example:summary:1.0.0";
    // models#392: the bound goes with this summarizer's own load, never a JVM-global property.
    try (var defaulted = LocalSessionSummarizer.builder(coordinate).build();
        var constructed = new LocalSessionSummarizer(coordinate, 128);
        var bounded = LocalSessionSummarizer.builder(coordinate).maxContextLength(2048).build()) {
      assertThat(defaulted.maxContextLength())
          .isEqualTo(LocalSessionSummarizer.DEFAULT_MAX_CONTEXT_LENGTH)
          .isEqualTo(8192);
      assertThat(constructed.maxContextLength()).isEqualTo(8192);
      assertThat(bounded.maxContextLength()).isEqualTo(2048);
    }
    assertThatThrownBy(() -> LocalSessionSummarizer.builder(coordinate).maxContextLength(0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("maxContextLength");
    assertThatThrownBy(() -> LocalSessionSummarizer.builder("org.example:summary:1").build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> LocalSessionSummarizer.builder(coordinate).maxTokens(0).build())
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theLoadItselfReceivesTheBuildersBoundNotOnlyTheGetter() {
    var coordinate = "modeljars:org.example:summary:1.0.0";
    var loads = new java.util.ArrayList<String>();
    LocalSessionSummarizer.LocalLoad recording =
        (c, batch, bound) -> {
          loads.add(c + " batch=" + batch + " bound=" + bound);
          return new Model();
        };
    // models#392: what reaches the load is the bound, for the default and an explicit value.
    try (var bounded =
            LocalSessionSummarizer.builder(coordinate)
                .maxContextLength(3072)
                .load(recording)
                .build();
        var defaulted = LocalSessionSummarizer.builder(coordinate).load(recording).build()) {
      assertThat(loads).as("the model opens on the first summary, not before").isEmpty();
      bounded.summarize(request());
      defaulted.summarize(request());
    }
    assertThat(loads)
        .containsExactly(
            coordinate + " batch=1 bound=3072",
            coordinate + " batch=1 bound=" + LocalSessionSummarizer.DEFAULT_MAX_CONTEXT_LENGTH);
  }

  @Test
  void closingBeforeTheFirstSummaryDoesNotOpenTheRuntime() {
    var opened = new AtomicInteger();
    var summarizer =
        new LocalSessionSummarizer(
            () -> {
              opened.incrementAndGet();
              return new Model();
            },
            128);
    summarizer.close();
    assertThat(opened).hasValue(0);
    assertThatThrownBy(() -> summarizer.summarize(request()))
        .isInstanceOf(IllegalStateException.class);
  }

  private static SummaryRequest request() {
    return new SummaryRequest(
        Session.builder().id("s").build(),
        List.of(),
        List.of(
            SessionEvent.builder()
                .sessionId("s")
                .message(new UserMessage("Our office is in Leeds."))
                .build(),
            SessionEvent.builder().sessionId("s").message(new AssistantMessage("Noted.")).build()),
        List.of());
  }

  private static final class Model implements ChatModel, AutoCloseable {
    String system;
    String user;
    int cap;
    int calls;
    int closed;
    boolean fail;

    public String id() {
      return "modeljars:fixture:local-summary:1";
    }

    public String route() {
      return "fixture";
    }

    public String complete(String system, String user, int maxTokens) {
      this.system = system;
      this.user = user;
      this.cap = maxTokens;
      calls++;
      if (fail) throw new IllegalStateException("fixture model unavailable");
      return "The office is in Leeds.";
    }

    public void close() {
      closed++;
    }
  }
}
