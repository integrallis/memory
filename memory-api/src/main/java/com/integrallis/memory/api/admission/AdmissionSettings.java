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

/**
 * The admission pipeline's stages and thresholds, expressed as data.
 *
 * <p>Every stage can be disabled independently, for the same reason retrieval's stages can: a
 * benchmark that cannot isolate a stage cannot attribute a result to it. The stage <em>order</em>
 * is not a setting — exact dedup, then near-duplicate rejection, then contradiction detection, then
 * semantic dedup. Running near-duplicate rejection later would swallow contradictions as
 * near-duplicates (MemClaw, arXiv 2606.24535), and an order knob would exist only to reintroduce
 * that defect.
 *
 * @param exactDedup whether identical content within the segment is rejected
 * @param contradictionDetection whether same-subject-and-predicate, different-content candidates
 *     invalidate their predecessor
 * @param semanticDedup whether near-duplicates are reported (they are always still admitted)
 * @param nearDuplicateSimilarity cosine similarity at or above which a neighbour is reported; a
 *     provisional value pending the sweep in the decision register (row 8) — the inherited 0.35
 *     from the reference system was a distance, not a similarity, and transfers nothing
 * @param writerId recorded on invalidation claims this pipeline mints
 * @param semanticNearDuplicateRejection cosine similarity at or above which a candidate is rejected
 *     when its text also overlaps the incumbent by Jaccard; {@code 0} disables the gate. The gate
 *     runs after exact dedup and before contradiction detection (#389).
 */
public record AdmissionSettings(
    boolean exactDedup,
    boolean contradictionDetection,
    boolean semanticDedup,
    double nearDuplicateSimilarity,
    String writerId,
    double semanticNearDuplicateRejection,
    boolean groupedPerSessionExtraction) {

  public AdmissionSettings {
    if (!(nearDuplicateSimilarity > 0.0 && nearDuplicateSimilarity <= 1.0)) {
      throw new IllegalArgumentException(
          "nearDuplicateSimilarity must be in (0, 1]: " + nearDuplicateSimilarity);
    }
    if (!(semanticNearDuplicateRejection >= 0.0 && semanticNearDuplicateRejection <= 1.0)) {
      throw new IllegalArgumentException(
          "semanticNearDuplicateRejection must be in [0, 1]: " + semanticNearDuplicateRejection);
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
        + (groupedPerSessionExtraction ? " groupedExtraction" : "");
  }

  public static AdmissionSettings defaults() {
    return new AdmissionSettings(true, true, true, 0.90, "admission", 0.0, false);
  }

  public AdmissionSettings withNearDuplicateSimilarity(double similarity) {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        semanticDedup,
        similarity,
        writerId,
        semanticNearDuplicateRejection,
        groupedPerSessionExtraction);
  }

  public AdmissionSettings withSemanticNearDuplicateRejection(double threshold) {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        threshold,
        groupedPerSessionExtraction);
  }

  public AdmissionSettings withoutExactDedup() {
    return new AdmissionSettings(
        false,
        contradictionDetection,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        semanticNearDuplicateRejection,
        groupedPerSessionExtraction);
  }

  public AdmissionSettings withoutContradictionDetection() {
    return new AdmissionSettings(
        exactDedup,
        false,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        semanticNearDuplicateRejection,
        groupedPerSessionExtraction);
  }

  public AdmissionSettings withoutSemanticDedup() {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        false,
        nearDuplicateSimilarity,
        writerId,
        semanticNearDuplicateRejection,
        groupedPerSessionExtraction);
  }

  public AdmissionSettings withGroupedPerSessionExtraction(boolean grouped) {
    return new AdmissionSettings(
        exactDedup,
        contradictionDetection,
        semanticDedup,
        nearDuplicateSimilarity,
        writerId,
        semanticNearDuplicateRejection,
        grouped);
  }
}
