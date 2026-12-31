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
package com.integrallis.memory.server.consolidation;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.consolidation.Consolidation;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The server's consolidation tiers, one per segment, built lazily on first store.
 *
 * <p>Off by default ({@code memory.server.consolidation.enabled}) — the tier costs summarizer
 * tokens per section, and whether it earns those tokens is the benchmark ladder's question. When
 * on, every stored source memory is offered to its segment's tier; derived summaries flow through
 * the same admission path as everything else, as a consolidation agent principal. Summary and
 * governance types are never re-consolidated — a tier that summarized its own summaries would
 * recurse into mush.
 *
 * <p><b>One feed (#561).</b> This service is the engine's admission governor ({@link #governor()},
 * installed on the facade by {@code MemoryServerConfig}), so every record the engine admits reaches
 * the tiers whichever route admitted it: a {@code POST} or {@code PUT}, a session promotion, a
 * compaction summary ({@code Memory.consolidate} reports it), an accepted dream proposal, a task
 * commit. No controller hands a decision over itself. Removals reach the tiers the facade
 * registered ({@code Memory.forgetTurn}, {@code invalidate}, {@code forgetApply}, {@code
 * deduplicate}, {@code maintain}), which are these, and the facade has this service build a
 * segment's tier before a removal reaches it ({@link #buildTier}, #566), so a removal after a
 * restart reaches a tier no write has built yet.
 *
 * <p><b>Never inside an engine write.</b> The governor hears a decision after the store's lock is
 * released, but a promotion still holds its session's lock between admissions, and a tier may call
 * the summarizer. On a request thread ({@link #deferring}) the tier's work is therefore queued and
 * run when the handler has returned, before the response is written ({@link #drain}), so the
 * request still answers with the tier up to date and no admission waits for a summary. Off a
 * request thread it runs at once. Either way a failure is contained ({@link #failures()}).
 */
@Component
public class ConsolidationService {

  private final boolean enabled;
  private final int sectionSize;
  private final int arcSize;
  private final com.integrallis.memory.core.consolidation.Consolidation.Order order;
  private final ObjectProvider<Memory> memory;
  private final Summarizer summarizer;

  /**
   * Which tier: a segment, and under agent privacy the writing agent. A record, not a joined
   * string: a user id may contain any separator a string key would use, and user {@code
   * xk#agent:bob} once shared a tier with user {@code xk} writing as agent {@code bob} (review of
   * #477).
   */
  private record TierKey(String segmentKey, Optional<String> agent) {}

  private final Map<TierKey, Consolidation> tiers = new ConcurrentHashMap<>();

  /**
   * A tier whose build threw (#633): when it may be tried again, and how many times it has failed
   * in a row. Building a tier reads the segment and sweeps summaries from before #630; nothing is
   * cached when that throws, so every later write rebuilt and re-swept from where the last attempt
   * stopped. A failed build is now logged and not tried again until its back-off has passed.
   */
  private record BuildFailure(Instant retryAt, int attempts, String cause) {}

  private final Map<TierKey, BuildFailure> buildFailures = new ConcurrentHashMap<>();

  /** The first back-off after a failed build; each further failure in a row doubles it. */
  public static final java.time.Duration FIRST_BUILD_BACKOFF = java.time.Duration.ofSeconds(30);

  /** The longest back-off between two attempts to build one tier. */
  public static final java.time.Duration MAX_BUILD_BACKOFF = java.time.Duration.ofMinutes(30);

  private final java.util.concurrent.atomic.AtomicLong buildAttemptsFailed =
      new java.util.concurrent.atomic.AtomicLong();

  private static final System.Logger LOG = System.getLogger(ConsolidationService.class.getName());
  private final java.util.concurrent.atomic.AtomicLong failures =
      new java.util.concurrent.atomic.AtomicLong();

  public ConsolidationService(
      ObjectProvider<Memory> memory,
      ObjectProvider<Summarizer> summarizer,
      @Value("${memory.server.consolidation.enabled:false}") boolean enabled,
      @Value("${memory.server.consolidation.section-size:8}") int sectionSize,
      @Value("${memory.server.consolidation.arc-size:6}") int arcSize,
      @Value("${memory.server.consolidation.order:arrival}") String order,
      @Value("${memory.server.consolidation.model:}") String removedModelSetting,
      com.integrallis.memory.server.StageModels models,
      com.integrallis.memory.server.LocalContextBounds bounds,
      com.integrallis.memory.server.LocalModels localModels,
      com.integrallis.memory.server.HostedModels hostedModels) {
    // This setting used to build a hosted summarizer, by alias, whenever consolidation ran without
    // one (#201). Refused rather than ignored: a setting that silently stopped working reads as
    // configured while the server does something else.
    if (removedModelSetting != null && !removedModelSetting.isBlank()) {
      throw new IllegalArgumentException(
          "memory.server.consolidation.model was removed (#201); consolidation uses"
              + " memory.server.summarizer.model, whose default is a local model. Name a hosted"
              + " one there with its provider prefix, e.g. openai:gpt-4o-mini-2024-07-18.");
    }
    this.memory = memory;
    this.enabled = enabled;
    this.sectionSize = sectionSize;
    this.arcSize = arcSize;
    // #282: how the tier cuts sections; an unknown name stops the server rather than reading as
    // arrival.
    try {
      this.order = com.integrallis.memory.core.consolidation.Consolidation.Order.parse(order);
    } catch (IllegalArgumentException unknown) {
      throw new IllegalArgumentException(
          "memory.server.consolidation.order: " + unknown.getMessage(), unknown);
    }
    var provided = summarizer.getIfAvailable();
    this.summarizer =
        provided != null
            ? provided
            : (enabled
                ? com.integrallis.memory.server.MemoryServerConfig.summarizerFor(
                    models.summarizer(), bounds, localModels, hostedModels)
                : null);
    if (enabled) {
      System.out.println(
          "[memory-server] consolidation: ON section="
              + sectionSize
              + " arc="
              + arcSize
              + " order="
              + this.order.configName());
    }
  }

  public boolean enabled() {
    return enabled;
  }

  /** How the tiers cut sections (#282), reported on {@code /config} as consolidationOrder. */
  public com.integrallis.memory.core.consolidation.Consolidation.Order order() {
    return order;
  }

  /**
   * The summarizer consolidation calls: the server's when one is configured, otherwise the one
   * built here from {@code memory.server.summarizer.model} while consolidation is on, else null.
   * Exposed so {@code /config} can say where it runs (#241).
   */
  public Summarizer summarizer() {
    return summarizer;
  }

  /**
   * The tier work queued on this request thread, or null when the thread is not deferring. Work
   * queued while the queue drains (a tier's own derivations reach the governor too) runs in the
   * same drain.
   */
  private final ThreadLocal<java.util.ArrayDeque<Runnable>> deferred = new ThreadLocal<>();

  /**
   * The engine's admission governor: every decision the engine reports, from every route, goes to
   * {@link #onAdmission(MemoryScope, AdmissionDecision, Instant)} in the candidate's scope (#561).
   */
  public com.integrallis.memory.api.admission.MemoryGovernor governor() {
    return decision -> onAdmission(decision.candidate().scope(), decision, Instant.now());
  }

  /**
   * Builds the tier a removal in {@code scope} must reach, if it is not built yet (#566): installed
   * on the facade as its tier builder ({@code Memory.Builder#tierBuilder}), which calls it before a
   * deletion, a forget, a compaction fold, a deduplication or a maintenance retirement reaches the
   * tiers. Tiers are otherwise built by a segment's first admission, so after a restart a removal
   * arriving before any write found no tier, and the section that condensed what it removed kept
   * serving it. A no-op while consolidation is off.
   */
  public void buildTier(MemoryScope scope) {
    if (enabled) {
      tier(scope);
    }
  }

  /**
   * Hands an admission decision to its segment's tier, which decides what it offers ({@link
   * Consolidation#onAdmission}). Summary and governance types are skipped. On a deferring thread
   * the tier's work waits for {@link #drain}.
   */
  public void onAdmission(MemoryScope scope, AdmissionDecision decision, Instant now) {
    if (!enabled || !consolidates(decision.candidate().typeId())) {
      return;
    }
    // A Contradicts retired every reading it closed (the incumbent, and under speaker-precedence
    // the readings beside it, #269): on a failure, no summary may keep restating any of them.
    var retiring =
        decision instanceof AdmissionDecision.Contradicts contradicts
            ? contradicts.closedIds()
            : List.<String>of();
    Runnable step =
        () -> contained(() -> tier(scope, now).onAdmission(decision, now), scope, retiring, now);
    var queue = deferred.get();
    if (queue != null) {
      queue.add(step);
    } else {
      step.run();
    }
  }

  /**
   * Starts deferring this thread's tier work until {@link #drain}: called as a request begins, so
   * no tier call runs inside an engine write the request makes. Work left from an earlier request
   * on the thread is run first, never dropped.
   */
  public void deferring() {
    drain();
    deferred.set(new java.util.ArrayDeque<>());
  }

  /**
   * Runs the tier work this thread queued, in the order it was queued, including work queued while
   * it runs. Each step is contained, so one failure stops neither the rest nor the response.
   */
  public void drain() {
    var queue = deferred.get();
    if (queue == null) {
      return;
    }
    for (var step = queue.poll(); step != null; step = queue.poll()) {
      step.run();
    }
  }

  /** Drains and stops deferring this thread's tier work: called as a request ends. */
  public void stopDeferring() {
    try {
      drain();
    } finally {
      deferred.remove();
    }
  }

  /**
   * Runs a step consolidation takes after a write was admitted. A failure there never becomes the
   * write's answer: the record is stored, so a client told otherwise would retry and duplicate it.
   * It is counted ({@link #failures()}, {@code consolidationFailures} on {@code /config}) and
   * logged instead.
   *
   * <p>When the write retired records ({@code retiring}: the version an update replaced, the
   * reading a contradiction closed), a failure part way through re-deriving may leave a summary
   * current over the retired text, and the tier no longer indexes it under that summary, so no
   * later removal would re-derive it (review of #609). The tier then closes every current summary
   * still restating one of them and rebuilds its state from the store ({@link
   * Consolidation#retireCiting}), as the facade does after a failed removal. That closing calls no
   * summariser; if it fails too, it is counted and logged as well, and the write still stands.
   */
  private void contained(Runnable step, MemoryScope scope, List<String> retiring, Instant now) {
    try {
      step.run();
    } catch (RuntimeException failed) {
      failures.incrementAndGet();
      System.err.println(
          "[memory-server] consolidation failed for "
              + scope.segmentKey()
              + " after an admitted write; the write stands: "
              + failed);
      if (!retiring.isEmpty()) {
        try {
          tier(scope, now).retireCiting(retiring, now);
        } catch (RuntimeException retireFailed) {
          failures.incrementAndGet();
          System.err.println(
              "[memory-server] consolidation could not close the summaries over "
                  + retiring
                  + " in "
                  + scope.segmentKey()
                  + "; they may still restate the retired text: "
                  + retireFailed);
        }
      }
    }
  }

  /**
   * Consolidation steps that failed after the write they followed was admitted, a write offered to
   * a tier whose build is backing off ({@link #tierBuildFailures}) included.
   */
  public long failures() {
    return failures.get();
  }

  /**
   * How many attempts to build a tier threw (#633). An attempt is made at most once per back-off:
   * {@link #FIRST_BUILD_BACKOFF} after the first failure, doubling with each failure in a row up to
   * {@link #MAX_BUILD_BACKOFF}. A write offered in between is counted in {@link #failures()} and
   * does not try the build; its source is found pending when the tier is built.
   */
  public long tierBuildFailures() {
    return buildAttemptsFailed.get();
  }

  /**
   * Tells the segment's tier that a memory it may hold is no longer current, so a summary that
   * condensed it is re-derived without it (#276): the version an update ({@code PUT}) replaced.
   */
  public void onRetired(MemoryScope scope, String typeId, String memoryId, Instant now) {
    if (!enabled || !consolidates(typeId)) {
      return;
    }
    contained(
        () -> tier(scope, now).onSourcesRetired(List.of(memoryId), now),
        scope,
        List.of(memoryId),
        now);
  }

  /**
   * Summaries, governance records and claim trunks are never offered: a trunk restates claims the
   * tier already condenses, and every trunk rebuild would re-derive every section that held one
   * (review of #565). The facade's tier backend leaves them out of a rebuild for the same reason.
   */
  private static boolean consolidates(String typeId) {
    return !typeId.startsWith("summary.")
        && !typeId.startsWith("forge.")
        && !typeId.equals(com.integrallis.memory.core.graph.ClaimTrunk.TRUNK_TYPE);
  }

  /**
   * Flushes a segment's pending tail as the caller asked: refused, as maintenance is, unless {@code
   * who} may curate the segment (part of #473), whether or not consolidation is on.
   */
  public List<String> flush(Principal who, MemoryScope scope, Instant now) {
    memory.getObject().requireMayConsolidate(who, scope);
    return flush(scope, now);
  }

  /**
   * Retires the segment summaries a tier wrote over several agents' records while agent privacy was
   * off and re-derives them in the owners' tiers (#488), as the caller: refused as a flush is
   * unless {@code who} may curate the segment. See {@link Memory#rebuildLegacySummaries}.
   *
   * @throws IllegalStateException when consolidation or agent privacy is off
   */
  public Memory.LegacySummaryRebuild rebuildLegacySummaries(
      Principal who, MemoryScope scope, Instant now) {
    var engine = memory.getObject();
    engine.requireMayConsolidate(who, scope);
    if (!enabled) {
      throw new IllegalStateException("legacy summary rebuild is off: consolidation is off");
    }
    // Agent privacy off is refused by the facade (IllegalStateException), past the same check.
    var segment = scope.segment();
    return engine.rebuildLegacySummaries(
        who, segment, owner -> tier(owner.map(segment::withAgent).orElse(segment)));
  }

  /** Flushes a segment's pending tail so the global summary covers everything stored so far. */
  private List<String> flush(MemoryScope scope, Instant now) {
    if (!enabled) {
      return List.of();
    }
    return tier(scope, now).flush(now);
  }

  /**
   * The tier a write in {@code scope} feeds. One per segment, built over the whole segment, so the
   * first caller's narrowed scope no longer decides what every later write is consolidated under.
   * Under agent privacy, one per writing agent instead: that tier reads as the agent and writes its
   * summaries into the agent's scope, so a summary is exactly as private as its sources, and the
   * {@code consolidation} principal is never refused a record another agent owns. A write naming no
   * agent feeds the segment's tier, which then reads only records no agent owns.
   */
  private Consolidation tier(MemoryScope scope) {
    return tier(scope, Instant.now());
  }

  /**
   * As {@link #tier(MemoryScope)}, at {@code now}: a tier whose last build threw is not built again
   * before its back-off has passed (#633), and the call throws instead, naming the failure.
   */
  private Consolidation tier(MemoryScope scope, Instant now) {
    var engine = memory.getObject();
    var segment = scope.segment();
    var agent =
        engine.secured().isolation().agentPrivate() ? scope.agentId() : Optional.<String>empty();
    var key = new TierKey(segment.segmentKey(), agent);
    var built = tiers.get(key);
    if (built != null) {
      return built;
    }
    var failed = buildFailures.get(key);
    if (failed != null && now.isBefore(failed.retryAt())) {
      throw new IllegalStateException(
          "consolidation tier for "
              + segment.segmentKey()
              + " is not built: its last build failed ("
              + failed.cause()
              + "); next attempt at "
              + failed.retryAt());
    }
    try {
      var tier = build(engine, segment, agent, key);
      buildFailures.remove(key);
      return tier;
    } catch (RuntimeException failure) {
      var next =
          buildFailures.merge(
              key,
              backoff(now, 1, failure),
              (previous, first) -> backoff(now, previous.attempts() + 1, failure));
      buildAttemptsFailed.incrementAndGet();
      LOG.log(
          System.Logger.Level.WARNING,
          "building the consolidation tier for {0} failed (attempt {1} in a row); not tried"
              + " again before {2}: {3}",
          segment.segmentKey(),
          next.attempts(),
          next.retryAt(),
          failure.toString());
      throw failure;
    }
  }

  /** The back-off after the {@code attempts}-th failure in a row. */
  private static BuildFailure backoff(Instant now, int attempts, RuntimeException failure) {
    var wait = FIRST_BUILD_BACKOFF;
    for (var i = 1; i < attempts && wait.compareTo(MAX_BUILD_BACKOFF) < 0; i++) {
      wait = wait.multipliedBy(2);
    }
    if (wait.compareTo(MAX_BUILD_BACKOFF) > 0) {
      wait = MAX_BUILD_BACKOFF;
    }
    return new BuildFailure(now.plus(wait), attempts, failure.toString());
  }

  private Consolidation build(
      Memory engine, MemoryScope segment, Optional<String> agent, TierKey key) {
    return tiers.computeIfAbsent(
        key,
        unused ->
            engine
                .consolidation(
                    agent
                        .map(id -> Principal.agent(id, segment.tenantId(), segment.scopeId()))
                        .orElseGet(
                            () ->
                                Principal.agent(
                                    "consolidation", segment.tenantId(), segment.scopeId()))
                        // The system's view of its owner's records: cleared for every sensitivity
                        // so
                        // a CONFIDENTIAL source is summarised rather than refused, and the summary
                        // inherits that sensitivity (Consolidation.write) so readers are unchanged.
                        .withClearance(com.integrallis.memory.api.security.Sensitivity.RESTRICTED),
                    agent.map(segment::withAgent).orElse(segment),
                    summarizer,
                    sectionSize,
                    arcSize)
                .order(order));
  }
}
