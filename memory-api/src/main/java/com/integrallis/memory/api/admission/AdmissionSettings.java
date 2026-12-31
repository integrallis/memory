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
package com.integrallis.memory.api.admission;

import com.integrallis.memory.api.extraction.ExtractionPolicy;

/**
 * How admission evaluates candidates, and how extraction prepares them (#269).
 *
 * <p>Extraction policy lives here because extraction and admission are a single pipeline in the
 * controller: the same request is extracted, then admitted, and both stages must agree on what the
 * claim means.
 *
 * @param exactDedup whether a candidate whose contentHash already exists is skipped
 * @param contradictionDetection whether a conflicting claim invalidates its predecessor
 * @param semanticDedup whether near-duplicate embeddings are skipped
 * @param nearDuplicateSimilarity cosine threshold for semantic dedup
 * @param writerId recorded on invalidation claims this pipeline mints
 * @param semanticNearDuplicateRejection whether a same-type candidate is refused, before
 *     contradiction detection, when it is near an incumbent on both measures below (#389)
 * @param nearDuplicateRejectionCosine the embedding cosine at or above which the gate considers an
 *     incumbent; reported when the gate is off too
 * @param nearDuplicateRejectionJaccard the word-set Jaccard overlap at or above which the gate
 *     refuses once the cosine holds. A separate cut from the cosine because the two measures sit on
 *     different scales: "Jordan prefers email" / "Jordan prefers phone" overlap by 0.5 however
 *     close their embeddings are
 * @param extractionPolicy salience and attribution rules for claim extraction (#269)
 * @param sourceLayer whether extracted facts store a sourceId pointing to the raw text (#266)
 */
public record AdmissionSettings(
    boolean exactDedup,
    boolean contradictionDetection,
    boolean semanticDedup,
    double nearDuplicateSimilarity,
    String writerId,
    boolean semanticNearDuplicateRejection,
    double nearDuplicateRejectionCosine,
    double nearDuplicateRejectionJaccard,
    ExtractionPolicy extractionPolicy,
    boolean sourceLayer,
    boolean updateGate,
    double updateGateThreshold) {

  /**
   * The cosine cut of the near-duplicate rejection gate when none is configured: the best
   * separation of published duplicates from non-duplicates on admission-v2's dev split, measured
   * with the server's default embedder (embeddinggemma-300m) through this gate
   * (benchmark-results/2026-12-30-near-duplicate-cuts). Measured for that embedder only; the gate
   * itself stays off by default.
   */
  public static final double DEFAULT_NEAR_DUPLICATE_REJECTION_COSINE = 0.97;

  /**
   * The Jaccard cut beside {@link #DEFAULT_NEAR_DUPLICATE_REJECTION_COSINE}. Not a measured value:
   * at cosine 0.97 the dev split scores every Jaccard cut in [0, 0.5] the same, and 0.5 is the
   * protocol's pre-registered tie-break (the higher cut).
   */
  public static final double DEFAULT_NEAR_DUPLICATE_REJECTION_JACCARD = 0.5;

  public AdmissionSettings {
    if (!(nearDuplicateSimilarity > 0.0 && nearDuplicateSimilarity <= 1.0)) {
      throw new IllegalArgumentException(
          "nearDuplicateSimilarity must be in (0, 1]: " + nearDuplicateSimilarity);
    }
    if (!(nearDuplicateRejectionCosine > 0.0 && nearDuplicateRejectionCosine <= 1.0)) {
      throw new IllegalArgumentException(
          "nearDuplicateRejectionCosine must be in (0, 1]: " + nearDuplicateRejectionCosine);
    }
    if (!(nearDuplicateRejectionJaccard >= 0.0 && nearDuplicateRejectionJaccard <= 1.0)) {
      throw new IllegalArgumentException(
          "nearDuplicateRejectionJaccard must be in [0, 1]: " + nearDuplicateRejectionJaccard);
    }
    if (updateGate && !(updateGateThreshold > 0.0 && updateGateThreshold <= 1.0)) {
      throw new IllegalArgumentException(
          "updateGateThreshold must be in (0, 1] when gate is enabled: " + updateGateThreshold);
    }
    if (writerId == null || writerId.isBlank()) {
      throw new IllegalArgumentException("writerId must name the admitting process");
    }
  }

  /**
   * What this configuration admits and refuses, for {@code /config}.
   *
   * <p>{@code contradictionDetection} is the switch that decides whether a competing claim on a
   * {@code (subject, predicate)} supersedes the incumbent or is stored beside it. It is the
   * difference between a store that adjudicates and one that accumulates, so an arm that cannot
   * report it cannot say which system it measured.
   */
  public String describe() {
    return "exactDedup="
        + exactDedup
        + " contradictionDetection="
        + contradictionDetection
        + " semanticDedup="
        + semanticDedup
        + (semanticDedup ? "@" + nearDuplicateSimilarity : "")
        + (semanticNearDuplicateRejection ? " rejectND=" + nearDuplicateRejectionCuts() : "")
        + (updateGate ? " updateGate@" + updateGateThreshold : "")
        + " extraction="
        + extractionPolicy.describe()
        + (sourceLayer ? " sourceLayer" : "");
  }

  /**
   * The near-duplicate rejection gate (#389) and both of its cuts, whether or not it is on, for
   * {@code /config}: {@code off cosine@0.85,jaccard@0.5} or {@code on cosine@...}.
   */
  public String describeNearDuplicateRejection() {
    return (semanticNearDuplicateRejection ? "on " : "off ") + nearDuplicateRejectionCuts();
  }

  private String nearDuplicateRejectionCuts() {
    return "cosine@" + nearDuplicateRejectionCosine + ",jaccard@" + nearDuplicateRejectionJaccard;
  }

  public static AdmissionSettings defaults() {
    return new AdmissionSettings(
        true,
        true,
        true,
        0.90,
        "admission",
        false,
        DEFAULT_NEAR_DUPLICATE_REJECTION_COSINE,
        DEFAULT_NEAR_DUPLICATE_REJECTION_JACCARD,
        ExtractionPolicy.defaults(),
        false,
        false,
        0.0);
  }

  public AdmissionSettings withNearDuplicateSimilarity(double similarity) {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        semanticDedup,
        similarity,
        writerId,
        semanticNearDuplicateRejection,
        nearDuplicateRejectionCosine,
        nearDuplicateRejectionJaccard,
        extractionPolicy,
        sourceLayer,
        updateGate,
        updateGateThreshold);
  }

  /**
   * The near-duplicate rejection gate (#389): on or off, and its two cuts. A candidate is refused
   * when an incumbent of its type is at or above {@code cosine} and their word sets overlap at or
   * above {@code jaccard}.
   */
  public AdmissionSettings withSemanticNearDuplicateRejection(
      boolean enabled, double cosine, double jaccard) {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        enabled,
        cosine,
        jaccard,
        extractionPolicy,
        sourceLayer,
        updateGate,
        updateGateThreshold);
  }

  public AdmissionSettings withoutExactDedup() {
    return new AdmissionSettings(
        false,
        contradictionDetection,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        semanticNearDuplicateRejection,
        nearDuplicateRejectionCosine,
        nearDuplicateRejectionJaccard,
        extractionPolicy,
        sourceLayer,
        updateGate,
        updateGateThreshold);
  }

  public AdmissionSettings withoutContradictionDetection() {
    return new AdmissionSettings(
        exactDedup,
        false,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        semanticNearDuplicateRejection,
        nearDuplicateRejectionCosine,
        nearDuplicateRejectionJaccard,
        extractionPolicy,
        sourceLayer,
        updateGate,
        updateGateThreshold);
  }

  public AdmissionSettings withoutSemanticDedup() {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        false,
        nearDuplicateSimilarity,
        writerId,
        semanticNearDuplicateRejection,
        nearDuplicateRejectionCosine,
        nearDuplicateRejectionJaccard,
        extractionPolicy,
        sourceLayer,
        updateGate,
        updateGateThreshold);
  }

  public AdmissionSettings withExtractionPolicy(ExtractionPolicy policy) {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        semanticNearDuplicateRejection,
        nearDuplicateRejectionCosine,
        nearDuplicateRejectionJaccard,
        policy,
        sourceLayer,
        updateGate,
        updateGateThreshold);
  }

  public AdmissionSettings withUpdateGate(boolean enabled, double threshold) {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        semanticNearDuplicateRejection,
        nearDuplicateRejectionCosine,
        nearDuplicateRejectionJaccard,
        extractionPolicy,
        sourceLayer,
        enabled,
        threshold);
  }

  public AdmissionSettings withSourceLayer(boolean enabled) {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        semanticNearDuplicateRejection,
        nearDuplicateRejectionCosine,
        nearDuplicateRejectionJaccard,
        extractionPolicy,
        enabled,
        updateGate,
        updateGateThreshold);
  }
}
