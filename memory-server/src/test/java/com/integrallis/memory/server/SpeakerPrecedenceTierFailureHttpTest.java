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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.inference.ChatModel;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * #269 with #609, over HTTP: under speaker-precedence a user's correction closes the held assistant
 * claim and the user's earlier claim beside it. When the consolidation tier's re-derivation then
 * fails, #609 closes every current section still restating what the contradiction retired, and that
 * is every reading it closed ({@code Contradicts.closedIds()}), not only the incumbent: the held
 * claim was never offered to the tier, so naming only it would leave the user's earlier claim
 * restated in a current section.
 *
 * <p>Through the server's session path with the real local extractor parsing a scripted model's
 * answer; the summariser fails only for a tier section, and only once the test turns it on.
 */
@SpringBootTest(
    properties = {
      "memory.server.facts.enabled=true",
      "memory.server.facts.model=modeljars:org.example:scripted-chat:1.0.0",
      "memory.server.facts.attribution=speaker-precedence",
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=50",
      "memory.server.derived.on-source-retired=flag"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SpeakerPrecedenceTierFailureHttpTest {

  /** Set to make the summariser fail every tier section it is asked for. */
  static volatile boolean failSections;

  @TestConfiguration
  static class Scripted {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[64];
          for (var word : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty()) {
              v[Math.floorMod(word.hashCode(), 64)] += 1;
            }
          }
          return v;
        }

        @Override
        public int dimension() {
          return 64;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> {
        if (failSections && instruction.startsWith("Summarize these passages")) {
          throw new IllegalStateException("summarizer unavailable");
        }
        return "SUMMARY<" + String.join(" | ", texts) + ">";
      };
    }

    /** States Ada's employer as the text says it; nothing for any other text. */
    @Bean
    @Primary
    LocalModels scriptedLocalModels() {
      return new LocalModels() {
        @Override
        public ChatModel chat(String configured, int maxContextLength) {
          return new ChatModel() {
            @Override
            public String id() {
              return configured;
            }

            @Override
            public String complete(String system, String user, int maxTokens) {
              for (var employer : List.of("Hooli", "Globex", "Initech")) {
                if (user.contains(employer)) {
                  return "Ada | employer | one | " + employer + " | Ada works at " + employer + ".";
                }
              }
              return "";
            }
          };
        }

        @Override
        public Reranker reranker(String configured) {
          throw new AssertionError("no reranker is configured in this test");
        }
      };
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private Memory memory;
  private final ObjectMapper json = new ObjectMapper();

  @AfterEach
  void restore() {
    failSections = false;
  }

  private void said(String user, String role, String content) throws Exception {
    var session = "s-" + java.util.UUID.randomUUID();
    mvc.perform(
            post("/api/v1/sessions/" + session + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("userId", user, "role", role, "content", content))))
        .andExpect(status().isCreated());
    mvc.perform(post("/api/v1/sessions/" + session + "/promote").param("userId", user))
        .andExpect(status().isOk());
  }

  private List<String> currentSections(String user) {
    return memory.engine().records(MemoryScope.of("default", user)).stream()
        .filter(r -> r.typeId().equals("summary.section"))
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .map(MemoryRecord::content)
        .toList();
  }

  private boolean holds(String user, String employer) {
    var now = Instant.now();
    return memory.engine().records(MemoryScope.of("default", user)).stream()
        .anyMatch(r -> employer.equals(r.metadata().get("object")) && r.holdsAt(now, now));
  }

  @Test
  void aCorrectionWhoseReDerivationFailsLeavesNoSectionRestatingAnyReadingItClosed()
      throws Exception {
    var user = "tier-fail-precedence";
    said(user, "user", "Ada works at Initech.");
    said(user, "user", "I bought a red bike.");
    assertThat(currentSections(user)).anyMatch(text -> text.contains("Initech"));
    said(user, "assistant", "I think Ada works at Globex.");
    assertThat(holds(user, "Initech")).isTrue();
    assertThat(holds(user, "Globex")).as("held beside the user's claim").isTrue();

    failSections = true;
    said(user, "user", "Ada works at Hooli now.");

    assertThat(holds(user, "Initech")).isFalse();
    assertThat(holds(user, "Globex")).isFalse();
    assertThat(currentSections(user))
        .as("current sections after a correction whose re-derivation failed")
        .noneMatch(text -> text.contains("Initech"));
  }
}
