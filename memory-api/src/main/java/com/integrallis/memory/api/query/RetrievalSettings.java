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
package com.integrallis.memory.api.query;

// noinspection JavadocReference — cross-module javadoc links are forbidden by build policy
/**
 * Every stage of retrieval, expressed as data: which retrievers run, how their results are fused,
 * and which re-ranking stages apply.
 *
 * <p>The reason this exists rather than a set of constants is attribution. A benchmark result for a
 * whole pipeline says only that the pipeline scores what it scores; it cannot say which stage
 * earned it, or whether a stage is carrying its weight at all. Answering that needs each technique
 * turned off independently while everything else is held still — so every stage here can be
 * disabled, not merely tuned, and {@link #describe()} renders the exact configuration for recording
 * alongside a result.
 *
 * <p>The parameter values are starting points pending measurement. Several are already known to be
 * wrong in isolation: the similarity floor cannot prevent an unanswerable query from being answered
 * on its own, because the lexical retriever has no equivalent gate.
 *
 * @param semanticEnabled whether embeddings retrieve
 * @param lexicalEnabled whether keywords retrieve
 * @param similarityFloor the similarity a memory must exceed to be a semantic candidate
 * @param overFetch candidates each retriever contributes per requested result
 * @param fusionSmoothing the rank-fusion smoothing constant; larger flattens the top ranks
 * @param recencyEnabled whether recency re-ranks the fused results
 * @param semanticWeight relevance against recency, in {@code [0, 1]}; 1 disables recency's effect
 * @param diversityEnabled whether results are re-ordered to reduce near-duplicates
 * @param diversityLambda relevance against variety, in {@code [0, 1]}; 1 is pure relevance
 * @param fusionType which fusion algorithm to use: RRF (default) or additive normalised
 * @param sourceChannel whether the source layer is searched as its own ranking (#266)
 * @param temporalWindow whether the question's time window adds a ranking (#68)
 * @param entityBoost whether the entities the query names add a ranking (#71)
 * @param fusedRerankWindow how many fused places hybrid recall re-ranks by fused score when no
 *     blend applies (#844); {@code 0} is off
 */
public record RetrievalSettings(
    boolean semanticEnabled,
    boolean lexicalEnabled,
    float similarityFloor,
    int overFetch,
    int fusionSmoothing,
    boolean recencyEnabled,
    double semanticWeight,
    boolean diversityEnabled,
    double diversityLambda,
    double importanceWeight,
    int graphHops,
    boolean narrateExpansion,
    float difficultyGateThreshold,
    double trustQuota,
    FusionType fusionType,
    int profileCapTokens,
    int profileCadence,
    boolean sourceChannel,
    boolean temporalWindow,
    boolean entityBoost,
    int fusedRerankWindow) {

  /**
   * The default {@link #fusedRerankWindow()} (#844): 9, the reach the re-rank had while it was a
   * side effect of the recency lookahead, measured in #723's record to help MRR on LongMemEval-S
   * and LoCoMo.
   */
  public static final int DEFAULT_FUSED_RERANK_WINDOW = 9;

  /** The settings before #844 named the fused-score re-rank: its window is the default, 9. */
  public RetrievalSettings(
      boolean semanticEnabled,
      boolean lexicalEnabled,
      float similarityFloor,
      int overFetch,
      int fusionSmoothing,
      boolean recencyEnabled,
      double semanticWeight,
      boolean diversityEnabled,
      double diversityLambda,
      double importanceWeight,
      int graphHops,
      boolean narrateExpansion,
      float difficultyGateThreshold,
      double trustQuota,
      FusionType fusionType,
      int profileCapTokens,
      int profileCadence,
      boolean sourceChannel,
      boolean temporalWindow,
      boolean entityBoost) {
    this(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        DEFAULT_FUSED_RERANK_WINDOW);
  }

  /** The eighteen-component form, for callers written before the fusion lists (#68, #71). */
  public RetrievalSettings(
      boolean semanticEnabled,
      boolean lexicalEnabled,
      float similarityFloor,
      int overFetch,
      int fusionSmoothing,
      boolean recencyEnabled,
      double semanticWeight,
      boolean diversityEnabled,
      double diversityLambda,
      double importanceWeight,
      int graphHops,
      boolean narrateExpansion,
      float difficultyGateThreshold,
      double trustQuota,
      FusionType fusionType,
      int profileCapTokens,
      int profileCadence,
      boolean sourceChannel) {
    this(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        false,
        false);
  }

  /** The seventeen-component form, for callers written before the source channel (#266). */
  public RetrievalSettings(
      boolean semanticEnabled,
      boolean lexicalEnabled,
      float similarityFloor,
      int overFetch,
      int fusionSmoothing,
      boolean recencyEnabled,
      double semanticWeight,
      boolean diversityEnabled,
      double diversityLambda,
      double importanceWeight,
      int graphHops,
      boolean narrateExpansion,
      float difficultyGateThreshold,
      double trustQuota,
      FusionType fusionType,
      int profileCapTokens,
      int profileCadence) {
    this(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        false);
  }

  public RetrievalSettings {
    if (importanceWeight < 0.0 || importanceWeight > 1.0) {
      throw new IllegalArgumentException("importanceWeight must be in [0, 1]: " + importanceWeight);
    }
    if (!semanticEnabled && !lexicalEnabled) {
      throw new IllegalArgumentException("at least one retriever must be enabled");
    }
    if (!Float.isFinite(similarityFloor)) {
      throw new IllegalArgumentException("similarityFloor must be finite: " + similarityFloor);
    }
    if (overFetch < 1) {
      throw new IllegalArgumentException("overFetch must be at least 1: " + overFetch);
    }
    if (fusionSmoothing < 1) {
      throw new IllegalArgumentException("fusionSmoothing must be at least 1: " + fusionSmoothing);
    }
    requireUnitInterval(semanticWeight, "semanticWeight");
    requireUnitInterval(diversityLambda, "diversityLambda");
    if (graphHops < 0) {
      throw new IllegalArgumentException("graphHops must not be negative: " + graphHops);
    }
    if (!Float.isFinite(difficultyGateThreshold)) {
      throw new IllegalArgumentException(
          "difficultyGateThreshold must be finite: " + difficultyGateThreshold);
    }
    if (trustQuota < 0.0 || trustQuota > 1.0) {
      throw new IllegalArgumentException("trustQuota must be in [0, 1]: " + trustQuota);
    }
    if (fusionType == null) {
      throw new IllegalArgumentException("fusionType must not be null");
    }
    if (profileCapTokens < 0) {
      throw new IllegalArgumentException(
          "profileCapTokens must not be negative: " + profileCapTokens);
    }
    if (profileCadence < 0) {
      throw new IllegalArgumentException("profileCadence must not be negative: " + profileCadence);
    }
    if (fusedRerankWindow < 0) {
      throw new IllegalArgumentException(
          "fusedRerankWindow must not be negative: " + fusedRerankWindow);
    }
  }

  /**
   * The full pipeline at its current settings.
   *
   * <p>Fusion smoothing is 1, not the 60 of Cormack et al. (2009). That constant was set for fusion
   * over large TREC pools with many contributing systems; two rankings over ten to twenty
   * candidates is a different regime, where a large value flattens the gap between the top ranks
   * until agreement there stops counting for much. Measured 2026-09-02 over 3000 queries of
   * MuSiQue, HotpotQA and 2WikiMultihopQA, k=1 was better than or equal to k=60 on both recall@5
   * and MRR on every dataset, and worse on none.
   *
   * <p>Recency is off (#842, owner decision 2026-12-31). Measured on LongMemEval-S, LoCoMo and BEAM
   * 100K ({@code benchmark-results/2026-12-31-842-recency-weight}), recall with recency off was
   * better than the previous default (on, 0.80 weight on relevance) beyond noise on hybrid
   * recall@10 or MRR@10 on two of the three datasets and worse beyond noise on none; every lower
   * weight was worse on all three. Recency stays available with {@link #withRecency(double)}, whose
   * weight is kept at 0.80 here so that {@code withRecency} on these defaults restores the old
   * blend.
   *
   * <p>The remaining values are starting points that measurement has not yet moved.
   */
  public static RetrievalSettings defaults() {
    return new RetrievalSettings(
        true,
        true,
        0.0f,
        4,
        1,
        false,
        0.8,
        false,
        0.7,
        0.0,
        0,
        true,
        0.0f,
        1.0,
        FusionType.RRF,
        0,
        0);
  }

  // --- ablations ------------------------------------------------------------

  /** Embeddings only — what recall looks like with no keyword matching. */
  public RetrievalSettings semanticOnly() {
    return withRetrievers(true, false);
  }

  /** Keywords only — what recall looks like with no embeddings. */
  public RetrievalSettings lexicalOnly() {
    return withRetrievers(false, true);
  }

  /** Both retrievers, fused. */
  public RetrievalSettings hybrid() {
    return withRetrievers(true, true);
  }

  private RetrievalSettings withRetrievers(boolean semantic, boolean lexical) {
    return new RetrievalSettings(
        semantic,
        lexical,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /**
   * Expand each result along claim edges, up to {@code hops}, adding the memories a walk crosses.
   *
   * <p>Off by default, and off is the honest default: measured here on 2026-09-04, atomising text
   * into claims and retrieving them flat scored <em>worse</em> on multi-hop conflict resolution
   * than leaving the text in chunks (0.000 against 0.067), because ten atomic facts almost never
   * contain both ends of a two-hop chain where a chunk of fifty facts sometimes does by luck.
   * Atomisation narrows retrieval. Expansion is what pays it back — the same sample scored 0.400
   * with a two-hop walk — so the two are one technique, and this switch is the half that makes the
   * other half worth having.
   *
   * @param hops how many claim edges a walk may cross, or 0 to retrieve flat
   */
  public RetrievalSettings withGraphHops(int hops) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        hops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /**
   * Render walked evidence as one narration instead of a list of separate records.
   *
   * <p>Measured 2026-09-06: at equal depth a walk and a trunk retrieve the same claims, so the
   * trunk is not a retrieval strategy — but narrating those claims rather than listing them costs
   * <b>33% fewer tokens</b> for identical content. On by default, and switchable because it changes
   * what a model reads and therefore what any measurement taken through it means.
   */
  public RetrievalSettings withNarratedExpansion(boolean narrate) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrate,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /** Rank by relevance alone, ignoring how fresh or how recently used a memory is. */
  public RetrievalSettings withoutRecency() {
    return withRecency(false, semanticWeight);
  }

  /** Re-rank by recency at the given balance of relevance against it. */
  public RetrievalSettings withRecency(double weightOnRelevance) {
    return withRecency(true, weightOnRelevance);
  }

  private RetrievalSettings withRecency(boolean enabled, double weight) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        enabled,
        weight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /** Return the most relevant results even if several say the same thing. */
  public RetrievalSettings withoutDiversity() {
    return withDiversity(false, diversityLambda);
  }

  /** Trade relevance for variety at the given lambda. */
  public RetrievalSettings withDiversity(double lambda) {
    return withDiversity(true, lambda);
  }

  private RetrievalSettings withDiversity(boolean enabled, double lambda) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        enabled,
        lambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /** The same settings with a different similarity floor. */
  public RetrievalSettings withSimilarityFloor(float floor) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        floor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /** The same settings with a different rank-fusion smoothing constant. */
  public RetrievalSettings withFusionSmoothing(int smoothing) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        smoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /** The same settings with a different over-fetch multiplier. */
  public RetrievalSettings withOverFetch(int candidates) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        candidates,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /**
   * Blends a memory's own importance into its rank, at the given weight against relevance.
   *
   * <p>The reference system scored persistent types by importance, relevance and recency together.
   * Whether importance earns a place in the default is a benchmark's decision, so the weight is
   * zero unless set — the retrieval ablation can turn it on and see.
   */
  public RetrievalSettings withImportance(double weight) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        weight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /**
   * Configures the difficulty-gated rerank threshold (#289). When the maximum semantic similarity
   * score among retrieved candidates is at or above {@code threshold}, the rerank stage is skipped
   * as a fast path. A threshold of {@code 0} or below disables the gate (always rerank). A
   * threshold above {@code 1} has the same effect as disabling semantic retrieval for reranking
   * purposes — no natural score reaches it.
   */
  public RetrievalSettings withDifficultyGateThreshold(float threshold) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        threshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /**
   * Configures the trust occupancy quota (#390). Caps the fraction of retrieved results that may be
   * untrusted. A value of {@code 1.0} disables the quota (default); {@code 0.0} blocks all
   * untrusted content.
   */
  public RetrievalSettings withTrustQuota(double quota) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        quota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /**
   * Switch the rank-fusion algorithm (#71).
   *
   * @param fusionType RRF (default) or additive normalised fusion
   */
  public RetrievalSettings withFusionType(FusionType fusionType) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  public RetrievalSettings withProfileCapTokens(int tokens) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        tokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  public RetrievalSettings withProfileCadence(int admissions) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        admissions,
        sourceChannel,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /**
   * The source layer as its own retriever (#266): with it on, text recall also searches records of
   * type {@code source} and fuses them with the other channels, so an answer can carry the text a
   * fact came from. Off by default; it adds served text, so it changes the measurement.
   */
  public RetrievalSettings withSourceChannel(boolean enabled) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        enabled,
        temporalWindow,
        entityBoost,
        fusedRerankWindow);
  }

  /**
   * The question's time window as its own retriever (#68): with it on, recall reads a time window
   * from the query text with a deterministic parser (no model) and fuses a further ranking of the
   * memories whose event time falls inside it. A question with no window adds no ranking. Off by
   * default; unmeasured.
   */
  public RetrievalSettings withTemporalWindow(boolean enabled) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        enabled,
        entityBoost,
        fusedRerankWindow);
  }

  /**
   * The entity boost as its own retriever (#71): with it on, recall finds the entities the query
   * names among those memories were admitted with, and fuses a further ranking of the memories that
   * name them. A query naming none adds no ranking. Off by default; unmeasured.
   */
  public RetrievalSettings withEntityBoost(boolean enabled) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        enabled,
        fusedRerankWindow);
  }

  /**
   * The fused-score re-rank's window (#844): with no recency or importance blend, hybrid recall's
   * place n is the best fused score among the first {@code n + window} fused places not yet placed,
   * because {@code fuseByPlace} scores are not monotone in place. {@code 0} turns the re-rank off,
   * leaving fused place order; the default is {@link #DEFAULT_FUSED_RERANK_WINDOW}. A single
   * channel's scores fall with position, so there any window gives the same order.
   *
   * @throws IllegalArgumentException if {@code window} is negative
   */
  public RetrievalSettings withFusedRerankWindow(int window) {
    return new RetrievalSettings(
        semanticEnabled,
        lexicalEnabled,
        similarityFloor,
        overFetch,
        fusionSmoothing,
        recencyEnabled,
        semanticWeight,
        diversityEnabled,
        diversityLambda,
        importanceWeight,
        graphHops,
        narrateExpansion,
        difficultyGateThreshold,
        trustQuota,
        fusionType,
        profileCapTokens,
        profileCadence,
        sourceChannel,
        temporalWindow,
        entityBoost,
        window);
  }

  /**
   * A one-line rendering of every setting, for recording beside a measurement.
   *
   * <p>A result without its exact configuration cannot be reproduced or compared, so this is part
   * of the evidence rather than a debugging aid.
   */
  public String describe() {
    var retrievers =
        semanticEnabled && lexicalEnabled ? "hybrid" : semanticEnabled ? "semantic" : "lexical";
    var importance = importanceWeight > 0 ? " importance=" + importanceWeight : "";
    var graph =
        graphHops > 0
            ? " graphHops=" + graphHops + (narrateExpansion ? " narrated" : " listed")
            : "";
    var gate = difficultyGateThreshold > 0 ? " gate=" + difficultyGateThreshold : "";
    var quota = trustQuota < 1.0 ? " trustQuota=" + trustQuota : "";
    var profile =
        profileCapTokens > 0 ? " profile=" + profileCapTokens + " cadence=" + profileCadence : "";
    // Adaptive fusion (#12) weighs each channel per query from that channel's own scores: its top,
    // second and lowest. The gate takes no setting, so this names the inputs; the per-query values
    // and the weights they gave are reported beside it (/api/v1/config fusion.gate.*).
    var fusion =
        switch (fusionType) {
          case RRF -> "";
          case ADAPTIVE -> " fusion=adaptive gate=separation(top,second,min)";
          default -> " fusion=" + fusionType.name().toLowerCase(java.util.Locale.ROOT);
        };
    // The smoothing constant belongs to rank fusion: printed for RRF only, where it applies.
    var rrfK = fusionType == FusionType.RRF ? " rrfK=" + fusionSmoothing : "";
    return "%s floor=%.2f overFetch=%d%s recency=%s diversity=%s"
            .formatted(
                retrievers,
                similarityFloor,
                overFetch,
                rrfK,
                recencyEnabled ? "w=%.2f".formatted(semanticWeight) : "off",
                diversityEnabled ? "λ=%.2f".formatted(diversityLambda) : "off")
        + importance
        + graph
        + gate
        + quota
        + fusion
        + profile
        + (sourceChannel ? " source" : "")
        + (temporalWindow ? " temporalWindow" : "")
        + (entityBoost ? " entityBoost" : "")
        + (fusedRerankWindow == DEFAULT_FUSED_RERANK_WINDOW
            ? ""
            : " fusedRerank=" + fusedRerankWindow);
  }

  private static void requireUnitInterval(double value, String name) {
    if (!(value >= 0.0 && value <= 1.0)) { // also rejects NaN
      throw new IllegalArgumentException(name + " must be in [0, 1]: " + value);
    }
  }
}
