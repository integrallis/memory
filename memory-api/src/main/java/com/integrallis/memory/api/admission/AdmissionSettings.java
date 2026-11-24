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
 * @param semanticNearDuplicateRejection cosine similarity at or above which a candidate is rejected
 *     when its text also overlaps the incumbent by Jaccard; {@code 0} disables the gate
 * @param groupedPerSessionExtraction whether facts are extracted once per session or per turn
 * @param extractionPolicy salience and attribution rules for claim extraction (#269)
 * @param sourceLayer whether extracted facts store a sourceId pointing to the raw text (#266)
 */
public record AdmissionSettings(
    boolean exactDedup,
    boolean contradictionDetection,
    boolean semanticDedup,
    double nearDuplicateSimilarity,
    String writerId,
    double semanticNearDuplicateRejection,
    boolean groupedPerSessionExtraction,
    ExtractionPolicy extractionPolicy,
    boolean sourceLayer,
    boolean updateGate,
    double updateGateThreshold) {

  public AdmissionSettings {
    if (!(nearDuplicateSimilarity > 0.0 && nearDuplicateSimilarity <= 1.0)) {
      throw new IllegalArgumentException(
          "nearDuplicateSimilarity must be in (0, 1]: " + nearDuplicateSimilarity);
    }
    if (!(semanticNearDuplicateRejection >= 0.0 && semanticNearDuplicateRejection <= 1.0)) {
      throw new IllegalArgumentException(
          "semanticNearDuplicateRejection must be in [0, 1]: " + semanticNearDuplicateRejection);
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
        + (semanticNearDuplicateRejection > 0 ? " rejectND=" + semanticNearDuplicateRejection : "")
        + (groupedPerSessionExtraction ? " groupedExtraction" : "")
        + (updateGate ? " updateGate@" + updateGateThreshold : "")
        + " extraction="
        + extractionPolicy.describe()
        + (sourceLayer ? " sourceLayer" : "");
  }

  public static AdmissionSettings defaults() {
    return new AdmissionSettings(
        true,
        true,
        true,
        0.90,
        "admission",
        0.0,
        false,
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
        groupedPerSessionExtraction,
        extractionPolicy,
        sourceLayer,
        updateGate,
        updateGateThreshold);
  }

  public AdmissionSettings withSemanticNearDuplicateRejection(double threshold) {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        threshold,
        groupedPerSessionExtraction,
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
        groupedPerSessionExtraction,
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
        groupedPerSessionExtraction,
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
        groupedPerSessionExtraction,
        extractionPolicy,
        sourceLayer,
        updateGate,
        updateGateThreshold);
  }

  public AdmissionSettings withGroupedPerSessionExtraction(boolean grouped) {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        semanticNearDuplicateRejection,
        grouped,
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
        groupedPerSessionExtraction,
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
        groupedPerSessionExtraction,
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
        groupedPerSessionExtraction,
        extractionPolicy,
        enabled,
        updateGate,
        updateGateThreshold);
  }
}
