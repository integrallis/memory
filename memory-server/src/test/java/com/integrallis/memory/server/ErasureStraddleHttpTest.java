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
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.Deliberation;
import com.integrallis.memory.core.dreaming.Dream;
import com.integrallis.memory.core.dreaming.DreamStage;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.core.dreaming.Transcript;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.api.ErasureConflictAdvice;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * #317, #340: a request racing an erasure of its segment. A route whose request is itself a
 * derivation ({@code POST /api/v1/memories/trunks}, {@code /memories/consolidate}, {@code
 * /dreaming/run}) answers 409 with a retry message when the store refuses its write, never 500; a
 * write whose follow-on derivation (the consolidation tier's section) is refused still succeeds.
 * The erasure is made to land mid-derivation by the embedder, the summarizer or the dream stage,
 * armed per test.
 */
@SpringBootTest(
    properties = {
      "memory.server.consolidation.enabled=true",
      "memory.server.consolidation.section-size=2",
      "memory.server.consolidation.arc-size=2",
      "memory.server.facts.enabled=false"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ErasureStraddleHttpTest {

  private static final String MARKER = "Ravenmoor77";

  /** Erases the segment from inside a derivation, when armed. */
  static final class Eraser {
    static volatile Memory memory;
    static volatile String user;
    static volatile int remaining;
    static volatile boolean refill;
    static final AtomicInteger count = new AtomicInteger();

    static void eraseIfArmed() {
      if (remaining > 0 && memory != null) {
        remaining--;
        memory.erase(
            Principal.user(user, "default"),
            MemoryScope.of("default", user),
            "E" + count.incrementAndGet());
        if (refill) {
          // The segment's life after the erasure: something new for the next attempt to read.
          memory.remember(
              Principal.user(user, "default"),
              MemoryRecord.create(
                  "after-" + count.get(),
                  MemoryScope.of("default", user),
                  MemoryType.SEMANTIC.id(),
                  "written after erasure " + count.get(),
                  Map.of("authority", "HUMAN"),
                  Instant.now()));
        }
      }
    }
  }

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          if (text.contains(MARKER)) {
            Eraser.eraseIfArmed();
          }
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };
    }

    @Bean
    Summarizer summarizer() {
      return (texts, instruction) -> {
        Eraser.eraseIfArmed();
        return String.join(" | ", texts);
      };
    }

    @Bean
    Dream dream() {
      var stage =
          new DreamStage() {
            @Override
            public String name() {
              return "erasing";
            }

            @Override
            public List<Change> propose(Generation generation, List<Transcript> transcripts) {
              // Read first, then the erasure lands, as it would mid-run.
              var open =
                  generation.records().stream().filter(r -> r.validity().isOpenValidity()).toList();
              Eraser.eraseIfArmed();
              if (open.isEmpty()) {
                return List.of();
              }
              var target = open.getFirst();
              var why =
                  Deliberation.of(
                      name(),
                      List.of(new Citation.RecordInput(target.id(), target.contentHash())),
                      "noted");
              return List.of(
                  Change.add(
                      MemoryRecord.create(
                          "noted-" + target.id(),
                          generation.scope(),
                          MemoryType.SEMANTIC.id(),
                          "Noted: " + target.content(),
                          Map.of(WriteAuthority.KEY, "CONSOLIDATION"),
                          Instant.now()),
                      why));
            }
          };
      return Dream.staged(Clock.systemUTC(), List.of(stage));
    }
  }

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;
  @Autowired private Memory memory;

  @BeforeEach
  void wire() {
    Eraser.memory = memory;
    Eraser.remaining = 0;
    Eraser.refill = false;
  }

  @AfterEach
  void unwire() {
    Eraser.remaining = 0;
    Eraser.memory = null;
  }

  private void rememberThroughTheApi(String user, String text) throws Exception {
    var body = new LinkedHashMap<String, Object>();
    body.put("memoryType", "semantic");
    body.put("authority", "HUMAN");
    body.put("userId", user);
    body.put("text", text);
    mvc.perform(
            post("/api/v1/memories")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)))
        .andExpect(status().isCreated());
  }

  private void claim(String user, String id, String subject, String object) {
    memory.remember(
        Principal.user(user, "default"),
        MemoryRecord.create(
            id,
            MemoryScope.of("default", user),
            MemoryType.SEMANTIC.id(),
            subject + " relates to " + object,
            Map.of(
                "subject", subject, "predicate", "holds", "object", object, "authority", "HUMAN"),
            Instant.now()));
  }

  @Test
  void trunksRacingAnErasureAnswer409() throws Exception {
    Eraser.user = "trunk-user";
    claim("trunk-user", "c1", MARKER, "vault-key");
    claim("trunk-user", "c2", "vault-key", MARKER + "-safe");
    Eraser.remaining = 1;

    mvc.perform(
            post("/api/v1/memories/trunks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("userId", "trunk-user"))))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error", containsString("Retry")));
    assertThat(Eraser.remaining).as("the erasure landed mid-rebuild").isZero();
  }

  @Test
  void consolidateRacingAnErasureAnswers409() throws Exception {
    Eraser.user = "flush-user";
    rememberThroughTheApi("flush-user", "the first note");
    rememberThroughTheApi("flush-user", "the second note");
    Eraser.remaining = 1;

    mvc.perform(
            post("/api/v1/memories/consolidate")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("userId", "flush-user"))))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error", containsString("Retry")));
  }

  @Test
  void aDreamRunRacingAnErasureEveryAttemptAnswers409() throws Exception {
    Eraser.user = "dream-user";
    rememberThroughTheApi("dream-user", "a note to dream over");
    // An erasure lands during each of the three attempts, each after a new write.
    Eraser.refill = true;
    Eraser.remaining = 3;

    mvc.perform(post("/api/v1/dreaming/run").param("userId", "dream-user"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error", containsString("Retry")));
  }

  @Test
  void aWriteWhoseFollowOnSectionIsRefusedStillSucceeds() throws Exception {
    Eraser.user = "write-user";
    rememberThroughTheApi("write-user", "the first note");
    Eraser.remaining = 1;

    // The second admission completes a section; the erasure lands while it is summarized.
    rememberThroughTheApi("write-user", "the second note");

    assertThat(Eraser.remaining).as("the erasure landed mid-section").isZero();
    // The dropped derivation is counted where an operator can see it (#317).
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                "/api/v1/config"))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath(
                "$.data['erasure.tierDerivationsDropped']",
                org.hamcrest.Matchers.not(org.hamcrest.Matchers.is("0"))))
        .andExpect(jsonPath("$.data['erasure.followOnDerivationsDropped']").exists())
        // Fourth review (#445): restore-guard failures on start are visible to operators.
        .andExpect(jsonPath("$.data['erasure.guardFailures']").value("0"));
  }

  @Test
  void theConflictMessageIsTheAdvicesOwn() {
    assertThat(ErasureConflictAdvice.MESSAGE).contains("Retry").contains("nothing derived");
  }
}
