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

import com.integrallis.memory.inference.ModelRef;

/**
 * The model every model-backed stage names, parsed once under {@link ModelRef}'s rule (#201): local
 * by default, hosted only by an explicit provider prefix. One bean, so extraction, the summarizer,
 * consolidation, the reranker and {@code /api/v1/config} all read the same parse, and a bare id
 * stops the server at startup whether or not its stage is switched on.
 *
 * <p>The defaults, and what they rest on:
 *
 * <ul>
 *   <li><b>facts</b> — Qwen3.5 4B Q4_K_M, the #134 S1 winner, measured (recall 0.972, precision
 *       0.990; {@value #FACTS_EVIDENCE}).
 *   <li><b>rerank</b> — MS MARCO MiniLM-L6, the qualified local cross-encoder #134 S3 measured
 *       ({@value #RERANK_EVIDENCE}). It beat no rerank on LongMemEval-S and not on HotpotQA, so the
 *       stage stays off; when an operator enables it, it runs locally.
 *   <li><b>summarizer</b> — the same Qwen3.5 4B, so one model serves extraction and summarization.
 *       Unmeasured as a summarizer, and {@code /config} says so.
 * </ul>
 *
 * @param facts {@code memory.server.facts.model}
 * @param summarizer {@code memory.server.summarizer.model}
 * @param rerank {@code memory.server.rerank.model}
 * @param decisionGate {@code memory.server.admission.decision-gate.model} (#69)
 */
public record StageModels(
    ModelRef facts, ModelRef summarizer, ModelRef rerank, ModelRef decisionGate) {

  /** The first three stages, with the decision gate on its default model. */
  public StageModels(ModelRef facts, ModelRef summarizer, ModelRef rerank) {
    this(
        facts,
        summarizer,
        rerank,
        ModelRef.parse("memory.server.admission.decision-gate.model", DEFAULT_DECISION_GATE));
  }

  /**
   * Qwen3.5 4B Q4_K_M, generation-qualified in the ModelJars catalog (template chatml-no-think).
   */
  public static final String QWEN35_4B =
      "modeljars:org.modeljars.huggingface:unsloth.qwen3.5-4b-gguf.q4_k_m:3.5.0-q4_k_m.2";

  /** MS MARCO MiniLM-L6 cross-encoder, reranking-qualified in the ModelJars catalog. */
  public static final String MINILM_L6_RERANK =
      "modeljars:org.modeljars.huggingface:cstr.ms-marco-minilm-l-6-v2-gguf.q4_k_imatrix_g7c_f7"
          + ":2.0.0-q4_k_imatrix_g7c_f7.2";

  /** {@code memory.server.facts.model} when unset. */
  public static final String DEFAULT_FACTS = QWEN35_4B;

  /** {@code memory.server.summarizer.model} when unset. */
  public static final String DEFAULT_SUMMARIZER = QWEN35_4B;

  /** {@code memory.server.rerank.model} when unset. */
  public static final String DEFAULT_RERANK = MINILM_L6_RERANK;

  /**
   * {@code memory.server.admission.decision-gate.model} when unset (#69): the same Qwen3.5 4B, run
   * by ModelJars' decision runtime in constrained mode. Unmeasured as a decision gate.
   */
  public static final String DEFAULT_DECISION_GATE = QWEN35_4B;

  /** Where the facts default was measured. */
  public static final String FACTS_EVIDENCE = "benchmark-results/2026-11-03-local-extraction-s1";

  /** Where the rerank default was measured. */
  public static final String RERANK_EVIDENCE = "benchmark-results/2026-11-04-local-rerank-s3";

  /** The evidence label of a default no benchmark has measured in its stage. */
  public static final String UNMEASURED = "unmeasured";

  /** The evidence label of a model the operator chose: this build records none for it. */
  public static final String OPERATOR_CHOSEN = "operator-chosen";

  /**
   * Parses the three settings, refusing any that names no provider.
   *
   * @throws IllegalArgumentException naming the first setting that breaks the rule
   */
  public static StageModels parse(String facts, String summarizer, String rerank) {
    return parse(facts, summarizer, rerank, DEFAULT_DECISION_GATE);
  }

  /** As {@link #parse(String, String, String)}, with the decision gate's model (#69). */
  public static StageModels parse(
      String facts, String summarizer, String rerank, String decisionGate) {
    return new StageModels(
        ModelRef.parse("memory.server.facts.model", facts),
        ModelRef.parse("memory.server.summarizer.model", summarizer),
        ModelRef.parse("memory.server.rerank.model", rerank),
        ModelRef.parse("memory.server.admission.decision-gate.model", decisionGate));
  }

  /** The shipped defaults. */
  public static StageModels defaults() {
    return parse(DEFAULT_FACTS, DEFAULT_SUMMARIZER, DEFAULT_RERANK);
  }

  /** {@code measured <dir>} for the measured default, {@code operator-chosen} otherwise. */
  public String factsEvidence() {
    return evidence(facts, DEFAULT_FACTS, FACTS_EVIDENCE);
  }

  /** {@code unmeasured} for the default, {@code operator-chosen} otherwise. */
  public String summarizerEvidence() {
    return evidence(summarizer, DEFAULT_SUMMARIZER, null);
  }

  /** {@code measured <dir>} for the measured default, {@code operator-chosen} otherwise. */
  public String rerankEvidence() {
    return evidence(rerank, DEFAULT_RERANK, RERANK_EVIDENCE);
  }

  /** {@code unmeasured} for the default, {@code operator-chosen} otherwise. */
  public String decisionGateEvidence() {
    return evidence(decisionGate, DEFAULT_DECISION_GATE, null);
  }

  private static String evidence(ModelRef ref, String shipped, String measuredIn) {
    if (!ref.configured().equals(shipped)) {
      return OPERATOR_CHOSEN;
    }
    return measuredIn == null ? UNMEASURED : "measured " + measuredIn;
  }

  /** One line for the boot log: each stage's setting and the route it selects. */
  public String describe() {
    return "facts="
        + facts.configured()
        + " ("
        + facts.route()
        + ") summarizer="
        + summarizer.configured()
        + " ("
        + summarizer.route()
        + ") rerank="
        + rerank.configured()
        + " ("
        + rerank.route()
        + ") decisionGate="
        + decisionGate.configured()
        + " ("
        + decisionGate.route()
        + ")";
  }
}
