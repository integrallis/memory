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

import com.integrallis.memory.api.admission.AdmissionQuota;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.api.extraction.ExtractionAttribution;
import com.integrallis.memory.api.extraction.ExtractionPolicy;
import com.integrallis.memory.api.extraction.ExtractionSalience;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.inference.LocalDecisionGate;
import java.util.Locale;
import java.util.Map;

/**
 * The admission switches the server exposes as properties (#69, #56, #70, #269, #389), composed in
 * one place so {@code MemoryServerConfig} and {@code /api/v1/config} read the same parse.
 *
 * <p>Every one is off, or at the library default, unless set: none has an evidence row in this
 * repository, so none moves a default.
 */
public final class AdmissionWiring {

  private AdmissionWiring() {}

  /**
   * The admission settings the properties describe, before the profile applies supersession.
   *
   * @param sourceLayer {@code memory.server.admission.source-layer} (#266)
   * @param nearDuplicateSimilarity {@code memory.server.admission.near-duplicate-similarity}: the
   *     cosine at which semantic dedup reports a near duplicate; the library default is 0.90
   * @param rejectNearDuplicates {@code memory.server.admission.near-duplicate-rejection.enabled}
   *     (#389): whether a same-type candidate near an incumbent on both cuts below is refused
   * @param rejectCosine {@code memory.server.admission.near-duplicate-rejection.cosine}: the
   *     embedding cosine cut
   * @param rejectJaccard {@code memory.server.admission.near-duplicate-rejection.jaccard}: the
   *     word-set Jaccard cut, separate because the two measures sit on different scales
   * @param updateGate {@code memory.server.admission.update-gate} (#70): the cosine a signalled
   *     update must reach to supersede its incumbent; 0 is off
   * @param salience {@code memory.server.facts.salience} (#269): {@code all} or {@code
   *     worth_remembering}
   * @param attribution {@code memory.server.facts.attribution} (#269): {@code off}, {@code record}
   *     or {@code speaker-precedence}
   */
  public static AdmissionSettings settings(
      boolean sourceLayer,
      double nearDuplicateSimilarity,
      boolean rejectNearDuplicates,
      double rejectCosine,
      double rejectJaccard,
      double updateGate,
      String salience,
      String attribution) {
    var admission =
        AdmissionSettings.defaults()
            .withNearDuplicateSimilarity(nearDuplicateSimilarity)
            .withSemanticNearDuplicateRejection(rejectNearDuplicates, rejectCosine, rejectJaccard)
            .withExtractionPolicy(
                ExtractionPolicy.defaults()
                    .withSalience(salience(salience))
                    .withAttribution(attribution(attribution)));
    if (updateGate > 0.0) {
      admission = admission.withUpdateGate(true, updateGate);
    }
    return sourceLayer ? admission.withSourceLayer(true) : admission;
  }

  /** The single near-duplicate threshold #389 replaced with two cuts, under each name it had. */
  static final java.util.List<String> RETIRED_NEAR_DUPLICATE_KEYS =
      java.util.List.of(
          "memory.server.admission.reject-near-duplicates",
          "MEMORY_ADMISSION_REJECT_NEAR_DUPLICATES");

  /**
   * Stops the server when the retired single threshold is set (#389). Ignoring it would leave the
   * gate off while the operator believed it on; reading it as one of the cuts would apply one
   * number to two scales, the defect the split removed.
   *
   * @throws IllegalStateException naming the key that was set and the keys that replace it
   */
  public static void refuseRetiredNearDuplicateThreshold(
      org.springframework.core.env.Environment environment) {
    for (var key : RETIRED_NEAR_DUPLICATE_KEYS) {
      if (environment.containsProperty(key)) {
        throw new IllegalStateException(
            key
                + " is retired (#389): one threshold served two scales. Set"
                + " memory.server.admission.near-duplicate-rejection.enabled (default false),"
                + " memory.server.admission.near-duplicate-rejection.cosine (default 0.97) and"
                + " memory.server.admission.near-duplicate-rejection.jaccard (default 0.5)"
                + " instead (MEMORY_ADMISSION_NEAR_DUPLICATE_REJECTION_ENABLED, _COSINE, _JACCARD).");
      }
    }
  }

  /**
   * {@code memory.server.facts.attribution}, parsed; any value but {@code off}, {@code record} or
   * {@code speaker-precedence} stops the server, naming the property and the valid values.
   */
  static ExtractionAttribution attribution(String value) {
    try {
      return ExtractionAttribution.parse(value);
    } catch (IllegalArgumentException refused) {
      throw new IllegalArgumentException(
          "memory.server.facts.attribution='"
              + value
              + "' is not a valid value; valid values: "
              + ExtractionAttribution.validValues(),
          refused);
    }
  }

  /** {@code memory.server.facts.salience}, parsed; an unknown value stops the server. */
  public static ExtractionSalience salience(String value) {
    return ExtractionSalience.valueOf(value.strip().toUpperCase(Locale.ROOT));
  }

  /**
   * The admission quota {@code memory.server.admission.quota.max-per-writer} names (#56): empty is
   * none; N bounds how many records one authenticated principal may admit into one segment, counted
   * in memory from start. Asserted identity retains the segment owner's counter.
   */
  public static AdmissionQuota quota(String maxPerWriter) {
    if (maxPerWriter == null || maxPerWriter.isBlank()) {
      return AdmissionQuota.none();
    }
    return new CredentialAdmissionQuota(Long.parseLong(maxPerWriter.strip()));
  }

  /**
   * Installs the typed decision gate (#69) when {@code memory.server.admission.decision-gate
   * .enabled} is on. Fatal when it is on and nothing serves it: a gate that was asked for and is
   * absent would run the (subject, predicate) rule while the switch read as on.
   */
  public static void installGate(
      Memory memory,
      boolean enabled,
      TypedDecisionGate gate,
      double duplicateThreshold,
      double contradictionThreshold,
      java.time.Duration timeout) {
    if (!enabled) {
      return;
    }
    if (gate == null) {
      throw new IllegalStateException(
          "memory.server.admission.decision-gate.enabled=true but no TypedDecisionGate serves it");
    }
    memory.engine().typedDecisionGate(gate, duplicateThreshold, contradictionThreshold, timeout);
    System.out.println(
        "[memory-server] admission: "
            + memory.engine().describeSupersessionPath()
            + " -- unmeasured, and the confidence it gates on is uncalibrated (#33)");
  }

  /**
   * The admission keys of {@code /api/v1/config}, read off the engine that enforces them.
   *
   * @param gate the bean serving the decision gate, or {@code null}
   */
  public static void report(
      Map<String, String> config, Memory memory, StageModels models, TypedDecisionGate gate) {
    var engine = memory.engine();
    // Which rule decides a supersession and at which thresholds (#69). Beside `supersede`, which
    // stays a bare boolean because harnesses assert it by exact match.
    config.put("supersedePath", engine.describeSupersessionPath());
    var on = !"subject-predicate".equals(engine.describeSupersessionPath());
    config.put("decisionGate", String.valueOf(on));
    config.put(
        "decisionGateModel",
        models.decisionGate().local()
            ? models.decisionGate().configured()
            : models.decisionGate().id());
    config.put(
        "decisionGateModelResolved",
        on && gate instanceof LocalDecisionGate local ? local.id() : "");
    config.put("decisionGateRoute", route(on, models, gate));
    config.put("decisionGateEvidence", models.decisionGateEvidence());
    // Answers an admission applied (#475 review), and answers thrown away: stale under the lock,
    // or arriving after the timeout. The local model's own call count is reported beside them.
    config.put("decisionGateCalls", on ? String.valueOf(engine.gateAnswersUsed()) : "");
    config.put("decisionGateDiscarded", on ? String.valueOf(engine.gateAnswersDiscarded()) : "");
    config.put(
        "decisionGateModelCalls",
        on && gate instanceof LocalDecisionGate local ? "" + local.calls() : "");
    // Gate answers found stale under the write lock and asked again, and admissions decided by
    // the (subject, predicate) rule after MemoryStore.MAX_GATE_ATTEMPTS stale answers.
    config.put("decisionGateReRuns", String.valueOf(engine.gateReRuns()));
    // The rule decided although a gate was installed: the total, then why.
    config.put("decisionGateFallbacks", String.valueOf(engine.gateFallbacks()));
    config.put("decisionGateStaleFallbacks", String.valueOf(engine.gateStaleFallbacks()));
    config.put("decisionGateUnderLockFallbacks", String.valueOf(engine.gateUnderLockFallbacks()));
    // Classifications that threw, timed out or answered nothing usable: each admission they
    // belonged to was decided by the (subject, predicate) rule (#456 review).
    config.put("decisionGateFailures", String.valueOf(engine.gateFailures()));
    config.put("decisionGateTimeout", on ? engine.gateTimeout().toString() : "");
    // Per-writer admission quota (#56); a refusal is a 429 and a REFUSED journal line.
    config.put("admissionQuota", engine.admissionQuota().describe());
  }

  private static String route(boolean on, StageModels models, TypedDecisionGate gate) {
    if (!on) {
      return models.decisionGate().route() + " (off)";
    }
    return switch (gate) {
      case null -> "absent";
      case LocalDecisionGate local -> local.route();
      default -> "custom " + gate.getClass().getName();
    };
  }
}
