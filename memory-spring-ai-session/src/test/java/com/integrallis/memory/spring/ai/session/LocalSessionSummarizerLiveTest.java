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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.compaction.TurnCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;

/** Live adapter correctness only: this fixture cannot select a model or establish faithfulness. */
class LocalSessionSummarizerLiveTest {
  private static final String COORDINATE =
      "modeljars:org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1";

  @Test
  @Timeout(300)
  void aCachedLocalRuntimeCompactsThroughTheFramework() throws Exception {
    assumeTrue(
        Boolean.getBoolean("memory.sessionSummary.live"), "opt in with -PsessionSummary.live=true");
    var sha = "da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4";
    var weights =
        Path.of(
            System.getProperty("user.home"),
            ".modeljars",
            "cache",
            "sha256",
            sha.substring(0, 2),
            sha,
            "model.gguf");
    assumeTrue(
        Files.isRegularFile(weights),
        "pre-cache the exact Qwen3 0.6B Q4_0 weights; no download in this test");
    // Refuse a corrupt cache before the installer could try to repair it with a download.
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    try (var input = new java.security.DigestInputStream(Files.newInputStream(weights), digest)) {
      input.transferTo(java.io.OutputStream.nullOutputStream());
    }
    assertThat(java.util.HexFormat.of().formatHex(digest.digest())).isEqualTo(sha);
    try (var repository =
            MemorySessionRepository.builder()
                .tenant("live-fixture")
                .documents(new com.integrallis.memory.store.embedded.InMemoryDocumentStore())
                .build();
        // Qwen3 0.6B's native context is 40,960 tokens; the builder bounds this load to 4096 on
        // its own (models#392) rather than through a JVM-global property.
        var summarizer =
            LocalSessionSummarizer.builder(COORDINATE)
                .maxTokens(128)
                .maxContextLength(4096)
                .build()) {
      assertThat(summarizer.maxContextLength()).isEqualTo(4096);
      var service = DefaultSessionService.builder().sessionRepository(repository).build();
      service.create(CreateSessionRequest.builder().id("s").build());
      service.appendEvent(
          SessionEvent.builder()
              .sessionId("s")
              .message(new UserMessage("Our office is in Leeds."))
              .build());
      service.appendEvent(
          SessionEvent.builder().sessionId("s").message(new AssistantMessage("Noted.")).build());
      service.appendEvent(
          SessionEvent.builder().sessionId("s").message(new UserMessage("What next?")).build());
      var result =
          service.compact(
              "s",
              new TurnCountTrigger(1),
              WindowCompactionStrategy.builder().lastTurns(1).summarizer(summarizer).build());
      assertThat(result.isUnchanged()).isFalse();
      var events = service.getEvents("s", EventFilter.all());
      var boundary =
          events.stream()
              .filter(e -> e.getType().equals(EventType.COMPACTION))
              .findFirst()
              .orElseThrow();
      assertThat(boundary.getMetadata()).containsEntry(LocalSessionSummarizer.MODEL, COORDINATE);
      assertThat(boundary.getMetadata().get(LocalSessionSummarizer.ROUTE).toString())
          .startsWith("modeljars/")
          .contains("template=");
      assertThat(
              events.stream()
                  .filter(
                      e ->
                          e.isSynthetic()
                              && e.hasMessage()
                              && e.getMessage() instanceof AssistantMessage)
                  .toList())
          .isNotEmpty()
          .allSatisfy(e -> assertThat(e.getMessage().getText()).isNotBlank());
    }
  }
}
