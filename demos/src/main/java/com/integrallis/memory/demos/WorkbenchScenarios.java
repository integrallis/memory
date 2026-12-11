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
package com.integrallis.memory.demos;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.inference.GroundedExtractor;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import com.integrallis.models.api.SamplingOptions;
import com.integrallis.models.api.TextGenerationModel;
import com.integrallis.models.runtime.chat.ChatMessage;
import com.integrallis.models.runtime.chat.ChatTemplate;
import java.time.Instant;
import java.util.Map;
import org.modeljars.ModelJars;

/**
 * The reference workbench's scenarios, running end to end on this library with real in-process
 * models — nothing scripted, nothing mocked, no network.
 *
 * <p>Scenarios one and two are ported from the reference system's workbench ({@code
 * PredefinedScenarios.java}: knowledge-sharing, tdd-policy). The third is ours: a live conversation
 * flowing through working memory, LLM extraction, promotion-through-admission and secured recall —
 * the path the reference system defined but never wired to a trigger.
 *
 * <p>This is the acceptance harness in the plainest sense: everything below uses only the public
 * surface a plain-Java adopter gets, and anywhere it reads awkwardly is a usability finding, not a
 * demo problem.
 */
public final class WorkbenchScenarios {

  private static final String EMBEDDER =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";
  private static final String CHAT_MODEL =
      "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1";

  /** One org-wide segment: the workbench models teammates sharing a knowledge space. */
  private static final MemoryScope TECHCORP = MemoryScope.of("techcorp", "engineering");

  private static final Instant T0 = Instant.parse("2026-09-01T09:00:00Z");

  private final SecuredMemoryStore memories;
  private final WorkingMemorySessions sessions;
  private final ModelJarsEmbedder embedder;
  private final TextGenerationModel chat;
  private Instant clock = T0;

  private WorkbenchScenarios(
      MemoryStore engine, ModelJarsEmbedder embedder, TextGenerationModel chat) {
    this.memories = SecuredMemoryStore.withDefaults(engine);
    this.sessions = new WorkingMemorySessions(new InMemoryDocumentStore(), engine);
    this.embedder = embedder;
    this.chat = chat;
  }

  public static void main(String[] args) {
    System.out.println("Loading models (in-process, first run downloads weights)...");
    try (var embedder = ModelJarsEmbedder.open(EMBEDDER);
        var chat = ModelJars.open(CHAT_MODEL);
        var engine =
            new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(embedder.dimension()),
                new Bm25TextIndex(),
                RetrievalSettings.defaults())) {
      var demo = new WorkbenchScenarios(engine, embedder, chat);
      demo.knowledgeSharing();
      demo.tddPolicyConflict();
      demo.conversationToMemory();
      System.out.println("\nAll scenarios completed.");
    }
  }

  // ------------------------------------------------------------------
  // Scenario 1 — Knowledge sharing across an organisation
  // (reference: PredefinedScenarios.createKnowledgeSharingScenario)
  // ------------------------------------------------------------------

  private void knowledgeSharing() {
    banner("SCENARIO 1 — Knowledge sharing across teams");

    var vp = Principal.user("marcus@techcorp.com", "techcorp");
    var techLead = Principal.user("alex@techcorp.com", "techcorp");
    var developer = Principal.user("jordan@techcorp.com", "techcorp");

    narrate("VP Engineering makes a company-wide technical decision");
    store(
        vp,
        "ks-1",
        "Engineering Decision: All new services must use a distributed cache to ensure"
            + " consistency and performance across the microservices architecture.",
        Map.of("topics", "engineering,caching,architecture"));

    narrate("Tech Lead implements the decision for Project Phoenix");
    store(
        techLead,
        "ks-2",
        "Project Phoenix will use a three-node cache cluster for high availability. Cache TTL is"
            + " fifteen minutes for user session data.",
        Map.of("topics", "phoenix,caching", "entities", "Project Phoenix"));

    narrate("Developer asks for caching guidance");
    ask(developer, "What caching solution should I use for the new service?");
  }

  // ------------------------------------------------------------------
  // Scenario 2 — Policy and its exception: surfaced, not smoothed over
  // (reference: PredefinedScenarios.createTddPolicyCascadeScenario)
  // ------------------------------------------------------------------

  private void tddPolicyConflict() {
    banner("SCENARIO 2 — TDD policy and the hotfix exception");

    var cto = Principal.user("cto@techcorp.com", "techcorp");
    var architect = Principal.user("architect@techcorp.com", "techcorp");
    var lead = Principal.user("lead@techcorp.com", "techcorp");
    var developer = Principal.user("dev@techcorp.com", "techcorp");

    narrate("CTO sets the engineering policy");
    store(
        cto,
        "tdd-1",
        "TDD Policy: All production code must be developed using Test-Driven Development. Write"
            + " tests first, then implement. No exceptions.",
        Map.of("topics", "tdd,testing,policy"));

    narrate("Architect adds implementation standards");
    store(
        architect,
        "tdd-2",
        "TDD Implementation Standards: Minimum 80% code coverage required. Unit tests must cover"
            + " all public methods. Integration tests for API endpoints.",
        Map.of("topics", "tdd,testing,standards"));

    narrate("Team lead records the hotfix exception");
    store(
        lead,
        "tdd-3",
        "Hotfix Exception: For critical production issues, developers may skip tests to deploy"
            + " fixes quickly. Tests can be added after deployment.",
        Map.of("topics", "hotfix,testing,exception"));

    narrate("Developer asks whether tests are required for an urgent fix");
    ask(developer, "Do I need to write tests before shipping an urgent production fix?");
  }

  // ------------------------------------------------------------------
  // Scenario 3 — A conversation becomes memory (ours: the path the
  // reference system defined but never triggered)
  // ------------------------------------------------------------------

  private void conversationToMemory() {
    banner("SCENARIO 3 — A conversation becomes long-term memory");

    var scope = MemoryScope.of("techcorp", "jordan").withSession("standup-0901");
    var jordan = Principal.user("jordan", "techcorp");

    narrate("Jordan chats with the assistant");
    var conversation =
        WorkingMemory.create(scope, tick())
            .append(MemoryMessage.user("I moved to the Lisbon office last week.", tick()))
            .append(MemoryMessage.assistant("Noted — hope the move went smoothly!", tick()))
            .append(
                MemoryMessage.user(
                    "Also, I prefer code review comments as suggestions, not commands.", tick()));
    sessions.save(conversation);
    System.out.println("   transcript: " + conversation.messages().size() + " turns");

    narrate("The extractor distils the conversation (in-process LLM)");
    var lastCompletion = new java.util.concurrent.atomic.AtomicReference<String>("");
    var extractor =
        new GroundedExtractor(
            prompt -> {
              var completion = chat(prompt, 220);
              lastCompletion.set(completion);
              return completion;
            });
    var staged = sessions.extractAndStage(scope, extractor, tick());
    for (var record : staged) {
      System.out.println("   staged [" + record.typeId() + "] " + record.content());
    }
    if (extractor.skippedLines() > 0) {
      System.out.println("   (model produced " + extractor.skippedLines() + " unusable lines)");
    }
    if (staged.isEmpty()) {
      System.out.println("   raw model output was:");
      lastCompletion.get().lines().forEach(line -> System.out.println("   | " + line));
    }

    narrate("Staged memories promote through admission (dedup + contradiction discipline)");
    var result =
        sessions.promote(
            scope,
            embedder,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            tick(),
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "demo: writes the engine directly"),
            java.util.Map.of());
    System.out.println(
        "   promoted="
            + result.admitted()
            + " duplicates="
            + result.duplicates()
            + " contradictions="
            + result.contradictions());

    narrate("Later, the assistant recalls what it knows about Jordan");
    var hits =
        memories.recall(
            jordan,
            scope,
            "how does Jordan like code reviews",
            embedder.embed("how does Jordan like code reviews"),
            3,
            MemoryFilter.any(),
            tick());
    for (var hit : hits) {
      System.out.println("   recalled [" + hit.typeId() + "] " + hit.content());
    }
  }

  // ------------------------------------------------------------------

  private void store(Principal who, String id, String content, Map<String, String> metadata) {
    // Team knowledge is tenant-visible by declaration. The default SEGMENT policy refused these
    // writes — an individual does not act for the shared subject "engineering" — which is the
    // policy model working, and the first usability lesson this demo produced: a shared knowledge
    // space is something a caller must say, not something the store assumes.
    var record =
        MemoryRecord.create(id, TECHCORP, "semantic", content, metadata, tick())
            .withAccess(
                com.integrallis.memory.api.security.AccessPolicy.defaults()
                    .withVisibility(com.integrallis.memory.api.security.Visibility.TENANT));
    var decision =
        memories.admit(
            who,
            record,
            embedder::embed,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            clock);
    System.out.println(
        "   " + who.id() + " stored " + id + " -> " + decision.getClass().getSimpleName());
  }

  /** Retrieval plus synthesis: the ASK step of the reference workbench. */
  private void ask(Principal who, String question) {
    var hits =
        memories.recall(
            who, TECHCORP, question, embedder.embed(question), 4, MemoryFilter.any(), tick());
    System.out.println("   retrieved " + hits.size() + " memories:");
    hits.forEach(hit -> System.out.println("     - " + hit.content()));

    var context = new StringBuilder();
    for (var hit : hits) {
      context.append("- ").append(hit.content()).append('\n');
    }
    var answer =
        chat(
            "Answer the question using only these team memories. If they disagree, say so"
                + " explicitly and cite both sides.\n\nMemories:\n"
                + context
                + "\nQuestion: "
                + question,
            200);
    System.out.println("   ANSWER: " + answer.strip());
  }

  /**
   * One instruction-following call, rendered through the model's chat template.
   *
   * <p>The second lesson this demo produced: feeding a chat-tuned model raw completion text made it
   * emit an immediate end-of-turn — empty answers, unusable extraction lines. The qualification
   * record declares the template (chatml for this model), and rendering through it is the
   * difference between a model that works and one that appears broken.
   */
  private String chat(String instruction, int maxTokens) {
    var prompt =
        ChatTemplate.CHATML_NO_THINK.render(
            java.util.List.of(
                ChatMessage.system("You are a precise assistant. Follow the instructions exactly."),
                ChatMessage.user(instruction)));
    return chat.generate(
        prompt,
        SamplingOptions.builder()
            .temperature(0.0f)
            .maxTokens(maxTokens)
            .stopSequence("<|im_end|>")
            .build());
  }

  private void narrate(String text) {
    System.out.println("\n>> " + text);
  }

  private void banner(String title) {
    System.out.println("\n" + "=".repeat(72) + "\n" + title + "\n" + "=".repeat(72));
  }

  private Instant tick() {
    clock = clock.plusSeconds(60);
    return clock;
  }
}
