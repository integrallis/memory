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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.packing.ContextPacker;
import com.integrallis.memory.api.packing.PackingStrategy;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ProfileLayer;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.text.CharactersPerTokenEstimator;
import com.integrallis.memory.api.text.TokenEstimator;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.AdvisorChain;
import org.springframework.ai.chat.client.advisor.api.BaseAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Puts what the system remembers about this user in front of the model, before it answers.
 *
 * <p>This is the piece that makes long-term memory visible to a Spring AI application: the advisor
 * recalls against the user's latest message and prepends the results as a system message, so an
 * application gets memory-grounded answers without writing retrieval code. Recall runs as a {@link
 * Principal} through the secured store — an advisor is not a way around access control, and a
 * denial ends with the model simply not seeing those memories rather than the call failing.
 *
 * <p>What it deliberately does <em>not</em> do is write. Deciding that something in a conversation
 * is worth remembering is admission's job — extraction, deduplication, contradiction detection —
 * and doing it silently on every turn is how systems fill up with restated noise. Promotion stays
 * an explicit act.
 *
 * <p>Retrieved memories are labelled as recalled context, not asserted as fact, because a model
 * that cannot tell its memory from its instructions is one prompt away from believing whatever a
 * stored memory says. That framing is the cheapest half of a poisoning defence.
 *
 * <p>The block is appended to the first system message, preserving its original text as the prefix
 * and its metadata. Spring AI's session-backed tool loop carries only that system message into
 * subsequent rounds, so a separate recall message would disappear. With no system message, recall
 * supplies one. The same memories render the same way; the request itself is not mutated.
 */
public final class MemoryRecallAdvisor implements BaseAdvisor {

  /** Recalls once per request, inside capture and outside the default session/tool loop. */
  public static final int DEFAULT_ORDER = Ordered.HIGHEST_PRECEDENCE + 150;

  private static final String DEFAULT_HEADER =
      com.integrallis.memory.core.packing.ContextAssembler.DEFAULT_HEADER;

  private final SecuredMemoryStore store;
  private final Function<ChatClientRequest, Principal> principals;
  private final Function<ChatClientRequest, MemoryScope> scopes;
  private final java.util.function.Function<String, float[]> embed;
  private final int limit;
  private final int order;
  private final Clock clock;
  private final ProfileLayer profileLayer;
  private final com.integrallis.memory.core.packing.ContextAssembler assembler;
  private final TokenEstimator tokenEstimator;
  private final int contextCeiling;
  private final RecallListener listener;

  /**
   * Told what a call recalled into its prompt, once the call has returned (#446): the request's
   * context, the segment recalled from, the query, and the memories put in front of the model, in
   * the order they were. memory-spring-ai-session writes it into the Spring AI session's log. A
   * listener's failure is logged and never fails the call.
   */
  @FunctionalInterface
  public interface RecallListener {
    void recalled(
        java.util.Map<String, Object> context,
        MemoryScope scope,
        String query,
        List<MemoryRecord> injected);
  }

  /** What one call recalled, carried in its context from {@code before} to its end. */
  private record Recalled(MemoryScope scope, String query, List<MemoryRecord> injected) {}

  /** The context key a call's recall travels under, from {@code before} to its end. */
  private static final String RECALLED = MemoryRecallAdvisor.class.getName() + ".recalled";

  private static final System.Logger LOG = System.getLogger(MemoryRecallAdvisor.class.getName());

  private MemoryRecallAdvisor(Builder builder) {
    this.store = Objects.requireNonNull(builder.store, "store");
    this.principals = Objects.requireNonNull(builder.principals, "principals");
    this.scopes = Objects.requireNonNull(builder.scopes, "scopes");
    this.embed = Objects.requireNonNull(builder.embed, "embed");
    this.limit = builder.limit;
    this.order = builder.order;
    this.clock = builder.clock;
    this.profileLayer = builder.profileLayer;
    // #73: the budget is enforced in the library, not here; the advisor only configures it.
    this.assembler =
        com.integrallis.memory.core.packing.ContextAssembler.builder()
            .strategy(builder.packing)
            .budgetTokens(builder.budgetTokens)
            .estimator(builder.estimator)
            .packer(builder.packer)
            .slices(builder.slices)
            .header(builder.header)
            .profileHeader(builder.profileHeader)
            .build();
    this.listener = builder.listener;
    this.tokenEstimator = builder.estimator;
    this.contextCeiling = builder.budgetTokens;
  }

  public static Builder builder() {
    return new Builder();
  }

  @Override
  public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
    var query = latestUserText(request);
    if (query.isBlank()) {
      return request;
    }
    List<MemoryRecord> recalled;
    try {
      recalled =
          store.recall(
              principals.apply(request),
              scopes.apply(request),
              query,
              embed.apply(query),
              limit,
              MemoryFilter.any(),
              clock.instant());
    } catch (SecuredMemoryStore.AccessDeniedException denied) {
      // The caller may not read this segment: answer without memories rather than failing the
      // turn. A refusal to recall is not a refusal to converse.
      return request;
    }
    if (recalled.isEmpty()) {
      return request;
    }

    // #270: profile injection. The profile sits after the system prompt and before the hits,
    // counting against the same budget.
    Optional<String> profile = Optional.empty();
    if (profileLayer != null) {
      profile = profileLayer.profileFor(scopes.apply(request));
    }

    // #73: the library packs and enforces the budget (ContextAssembler): the header and profile
    // are paid for first, then memories in ranked order until the next does not fit, and a
    // budgeted context ends with a footer saying what it used. Nothing fit, nothing is injected.
    var packed =
        assembler.slices().isPresent()
            ? assembler.assemble(
                recalled,
                profile.orElse(""),
                new com.integrallis.memory.core.inference.HeuristicIntentClassifier()
                    .classify(query),
                promptText(request.prompt().getInstructions()))
            : assembler.assemble(recalled, profile.orElse(""));
    if (packed.included().isEmpty()) {
      return request;
    }
    var messages = new java.util.ArrayList<>(request.prompt().getInstructions());
    appendRecalledContext(messages, packed.text());
    // Tokenization is not additive, and the system injection may sit between other messages.
    // Check the complete text in its actual order; a refusal leaves every original message intact.
    if (assembler.slices().isPresent()
        && tokenEstimator.estimateTokens(promptText(messages)) > contextCeiling) {
      return request;
    }
    var advised = request.mutate().prompt(new Prompt(messages, request.prompt().getOptions()));
    if (listener != null) {
      advised.context(
          RECALLED, new Recalled(scopes.apply(request), query, List.copyOf(packed.included())));
    }
    return advised.build();
  }

  @Override
  public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
    // Reading is this advisor's whole job: what is worth remembering goes through admission, on
    // purpose, not through a silent write on every turn.
    notifyRecalled(response.context());
    return response;
  }

  /** Tells the listener what the call recalled, if it recalled anything; never throws. */
  private void notifyRecalled(java.util.Map<String, Object> context) {
    if (listener == null || !(context.get(RECALLED) instanceof Recalled recalled)) {
      return;
    }
    try {
      listener.recalled(context, recalled.scope(), recalled.query(), recalled.injected());
    } catch (RuntimeException failure) {
      LOG.log(System.Logger.Level.WARNING, "A recall listener failed", failure);
    }
  }

  /**
   * {@link BaseAdvisor#adviseStream} without its error wrapping. The inherited method turns any
   * error from further down the chain into {@code IllegalStateException("Stream processing
   * failed")} (read in the bytecode of Spring AI 1.1.8, 2.0.2 and 2.1.0-RC1), so a model's own
   * exception never reached the application when this advisor was in the chain (#296). Recall runs
   * on the same scheduler, and {@code after} is skipped because it does nothing here.
   */
  @Override
  public Flux<ChatClientResponse> adviseStream(
      ChatClientRequest request, StreamAdvisorChain chain) {
    return Mono.just(request)
        .publishOn(getScheduler())
        .map(advised -> before(advised, chain))
        .flatMapMany(
            advised ->
                chain.nextStream(advised).doOnComplete(() -> notifyRecalled(advised.context())));
  }

  @Override
  public int getOrder() {
    return order;
  }

  private static String promptText(List<org.springframework.ai.chat.messages.Message> messages) {
    return messages.stream()
        .map(message -> Objects.toString(message.getText(), ""))
        .collect(java.util.stream.Collectors.joining("\n\n"));
  }

  /** Keep recalled context in the system message Spring carries across tool rounds. */
  private static void appendRecalledContext(
      List<org.springframework.ai.chat.messages.Message> messages, String memories) {
    for (var i = 0; i < messages.size(); i++) {
      if (messages.get(i) instanceof SystemMessage system) {
        messages.set(i, system.mutate().text(system.getText() + "\n\n" + memories).build());
        return;
      }
    }
    messages.add(0, new SystemMessage(memories));
  }

  private static String latestUserText(ChatClientRequest request) {
    var instructions = request.prompt().getInstructions();
    for (var i = instructions.size() - 1; i >= 0; i--) {
      var message = instructions.get(i);
      if (message.getMessageType() == org.springframework.ai.chat.messages.MessageType.USER) {
        var text = message.getText();
        return text == null ? "" : text;
      }
    }
    return "";
  }

  /** Assembly; store, principal mapping, scope mapping and an embedder are required. */
  public static final class Builder {
    private SecuredMemoryStore store;
    private Function<ChatClientRequest, Principal> principals;
    private Function<ChatClientRequest, MemoryScope> scopes;
    private java.util.function.Function<String, float[]> embed;
    private int limit = 5;
    private String header = DEFAULT_HEADER;
    private int order = DEFAULT_ORDER;
    private Clock clock = Clock.systemUTC();

    // #73: budgeted packing
    private int budgetTokens = 0;
    private com.integrallis.memory.api.packing.BudgetSlices slices;

    /** Explicit allocation; its budget includes existing prompt text, which is never truncated. */
    public Builder slices(com.integrallis.memory.api.packing.BudgetSlices policy) {
      this.slices = policy;
      return this;
    }

    private ProfileLayer profileLayer;
    private String profileHeader = "Profile:";
    private ContextPacker packer;
    private TokenEstimator estimator = new CharactersPerTokenEstimator();
    private PackingStrategy packing = PackingStrategy.GREEDY;
    private RecallListener listener;

    public Builder store(SecuredMemoryStore store) {
      this.store = store;
      return this;
    }

    /** How to tell who is asking — an application with real authentication supplies this. */
    public Builder principals(Function<ChatClientRequest, Principal> principals) {
      this.principals = principals;
      return this;
    }

    /** Which segment to recall from. */
    public Builder scopes(Function<ChatClientRequest, MemoryScope> scopes) {
      this.scopes = scopes;
      return this;
    }

    /** Fixed caller and segment — for single-user applications and demos. */
    public Builder actingAs(Principal principal, MemoryScope scope) {
      this.principals = request -> principal;
      this.scopes = request -> scope;
      return this;
    }

    public Builder embedder(com.integrallis.memory.api.inference.Embedder embedder) {
      this.embed = embedder::embed;
      return this;
    }

    public Builder limit(int limit) {
      if (limit < 1) {
        throw new IllegalArgumentException("limit must be positive: " + limit);
      }
      this.limit = limit;
      return this;
    }

    /** Overrides the framing of recalled memories. Keep the "not instructions" warning. */
    public Builder header(String header) {
      this.header = Objects.requireNonNull(header, "header");
      return this;
    }

    /**
     * Overrides {@link #DEFAULT_ORDER} for a custom chain. Keep capture outside recall and both
     * outside any advisor that repeats the downstream chain, such as a tool loop or retry.
     */
    public Builder order(int order) {
      this.order = order;
      return this;
    }

    public Builder clock(Clock clock) {
      this.clock = Objects.requireNonNull(clock, "clock");
      return this;
    }

    /**
     * Maximum tokens for the recalled-context injection (#73). Zero means unconstrained — the
     * advisor returns every memory the retrieval limit allows.
     */
    public Builder budgetTokens(int budgetTokens) {
      if (budgetTokens < 0) {
        throw new IllegalArgumentException("budgetTokens must not be negative: " + budgetTokens);
      }
      this.budgetTokens = budgetTokens;
      return this;
    }

    /** #270: a synthesised profile injected before per-turn hits. Null means none. */
    public Builder profileLayer(ProfileLayer profileLayer) {
      this.profileLayer = profileLayer;
      return this;
    }

    /** #270: header framing the injected profile. */
    public Builder profileHeader(String profileHeader) {
      this.profileHeader = Objects.requireNonNull(profileHeader, "profileHeader");
      return this;
    }

    /**
     * Which strategy selects which memories fit inside {@link #budgetTokens}. When none is set but
     * a budget is supplied, the advisor uses {@link
     * com.integrallis.memory.core.packing.GreedyContextPacker}.
     */
    public Builder packer(ContextPacker packer) {
      this.packer = packer;
      return this;
    }

    /**
     * How the packer counts tokens. Defaults to {@link CharactersPerTokenEstimator} (4 chars per
     * token), the same heuristic WorkingMemory uses.
     */
    public Builder estimator(TokenEstimator estimator) {
      this.estimator = Objects.requireNonNull(estimator, "estimator");
      return this;
    }

    /**
     * How recalled memories are packed (#73): {@link PackingStrategy#GREEDY} (the default) injects
     * whole memories; {@link PackingStrategy#INDEX} injects one line per memory (id, type, first
     * line) and leaves the bodies to be opened by id. Which answers better is unmeasured.
     */
    public Builder packing(PackingStrategy packing) {
      this.packing = Objects.requireNonNull(packing, "packing");
      return this;
    }

    /** Told what each call recalled, once it returns (#446); none by default. */
    public Builder listener(RecallListener listener) {
      this.listener = listener;
      return this;
    }

    public MemoryRecallAdvisor build() {
      return new MemoryRecallAdvisor(this);
    }
  }
}
