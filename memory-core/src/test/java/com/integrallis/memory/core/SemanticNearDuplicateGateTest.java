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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #389: Semantic near-duplicate admission gate — MemClaw insight. When a candidate is both
 * semantically similar (embedding cosine >= its cut) and textually overlapping (word-set Jaccard >=
 * its own cut) to an existing record of the same type, it is rejected BEFORE contradiction
 * detection.
 *
 * <p>The two measures have separate cuts because they sit on different scales: one shared cut
 * either admitted the issue's "Jordan prefers email" / "Jordan prefers phone" (overlap 0.5) at
 * cosine 0.85, or, lowered to 0.5, refused a pair at cosine 0.6. Embeddings here are controlled
 * vectors, so each test sets the cosine exactly.
 */
class SemanticNearDuplicateGateTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final AdmissionSettings OFF = AdmissionSettings.defaults();

  private MemoryStore store;

  @AfterEach
  void tearDown() {
    if (store != null) {
      store.close();
    }
  }

  private static MemoryStore newStore() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(16),
        new Bm25TextIndex(),
        RetrievalSettings.defaults());
  }

  private static AdmissionSettings rejecting(double cosine, double jaccard) {
    return AdmissionSettings.defaults().withSemanticNearDuplicateRejection(true, cosine, jaccard);
  }

  private AdmissionDecision admit(
      String id, String content, float[] embedding, AdmissionSettings settings) {
    return admit(id, content, embedding, settings, "Jordan", "prefers");
  }

  private AdmissionDecision admit(
      String id,
      String content,
      float[] embedding,
      AdmissionSettings settings,
      String subject,
      String predicate) {
    var meta = new LinkedHashMap<String, String>();
    meta.put("subject", subject);
    meta.put("predicate", predicate);
    var record = MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, meta, T0);
    return store.admit(
        record,
        embedding,
        settings,
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void theGateIsOffByDefault() {
    assertThat(OFF.semanticNearDuplicateRejection()).isFalse();
    store = newStore();

    assertThat(admit("m1", "Jordan prefers email", vec(0), OFF))
        .isInstanceOf(AdmissionDecision.Admitted.class);
    // Same words, same embedding: off, the gate refuses nothing and semantic dedup reports it.
    assertThat(admit("m2", "Jordan prefers email!", vec(0), OFF, "Jordan", "contact"))
        .isInstanceOf(AdmissionDecision.NearDuplicate.class);
  }

  @Test
  void theGateDisabled_allowsContradictionToReachAdjudication() {
    store = newStore();

    assertThat(admit("m1", "Jordan prefers email for contact.", vec(0), OFF))
        .isInstanceOf(AdmissionDecision.Admitted.class);

    assertThat(admit("m2", "Jordan prefers phone for contact.", vec(1), OFF))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void theIssueExampleIsRefusedAtCosine085() {
    // AC2: "Jordan prefers email" then "Jordan prefers phone" at t=0.85. The embeddings are
    // identical (cosine 1.0); the word sets overlap by 2/4 = 0.5, which the overlap cut admits
    // when it is at or below 0.5. Under one shared cut this pair was admitted at 0.85.
    store = newStore();
    var settings = rejecting(0.85, 0.5);

    assertThat(admit("m1", "Jordan prefers email", vec(0), settings))
        .isInstanceOf(AdmissionDecision.Admitted.class);

    assertThat(admit("m2", "Jordan prefers phone", vec(0), settings, "Jordan", "contact"))
        .isInstanceOfSatisfying(
            AdmissionDecision.Refused.class,
            refused -> assertThat(refused.reason()).startsWith("semantic near-duplicate of m1"));
  }

  @Test
  void aDistantEmbeddingIsAdmittedWhenOnlyTheOverlapCutIsLow() {
    // The converse: the overlap cut that refuses the pair above does not lower the cosine cut. A
    // pair at cosine 0.6 overlapping by the same 0.5 is admitted. One shared cut of 0.5 refused it.
    store = newStore();
    var settings = rejecting(0.85, 0.5);

    assertThat(admit("m1", "Jordan prefers email", vec(0), settings))
        .isInstanceOf(AdmissionDecision.Admitted.class);

    assertThat(admit("m2", "Jordan ignores email", at(0.6), settings, "Jordan", "contact"))
        .isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  void theOverlapCutIsItsOwn() {
    // Cosine 1.0 passes the 0.85 cosine cut; overlap 0.5 is below a 0.6 overlap cut.
    store = newStore();
    var settings = rejecting(0.85, 0.6);

    admit("m1", "Jordan prefers email", vec(0), settings);

    assertThat(admit("m2", "Jordan prefers phone", vec(0), settings, "Jordan", "contact"))
        .isNotInstanceOf(AdmissionDecision.Refused.class);
  }

  @Test
  void highJaccardAndSimilarEmbedding_rejectsBeforeContradiction() {
    // Jaccard 5/7 = 0.714, cosine 1.0, both above 0.70: refused before contradiction detection.
    store = newStore();
    var settings = rejecting(0.70, 0.70);

    assertThat(admit("m1", "Jordan prefers email for all contact", vec(0), settings))
        .isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit("m2", "Jordan prefers phone for all contact", vec(0), settings);
    assertThat(second).isInstanceOf(AdmissionDecision.Refused.class);
    var refused = (AdmissionDecision.Refused) second;
    assertThat(refused.reason()).contains("semantic near-duplicate");
    assertThat(refused.reason()).contains("m1");
  }

  @Test
  void theIssueExampleWithUnrelatedContentIsAdmitted() {
    // AC3: the same gate permits "Jordan prefers email" followed by "Staging db restored Sunday".
    // Same embedding (cosine 1.0); no word in common, so the overlap cut does not fire.
    store = newStore();
    var settings = rejecting(0.85, 0.5);

    admit("m1", "Jordan prefers email", vec(0), settings);

    assertThat(admit("m2", "Staging db restored Sunday", vec(0), settings, "db", "backup"))
        .isNotInstanceOf(AdmissionDecision.Refused.class);
  }

  @Test
  void lowEmbedding_differentText_jaccardIrrelevant() {
    store = newStore();
    var settings = rejecting(0.70, 0.70);

    admit("m1", "Jordan prefers email for all contact", vec(0), settings);

    // Embedding too far: the gate does not fire and the claim reaches contradiction detection.
    assertThat(admit("m2", "Jordan prefers phone for all contact", farVec(), settings))
        .isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void differentType_sameTextAndEmbedding_notRejected() {
    store = newStore();
    var settings = rejecting(0.70, 0.70);
    var meta = new LinkedHashMap<String, String>();
    meta.put("subject", "Jordan");
    meta.put("predicate", "prefers");
    var access =
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly");

    var first =
        store.admit(
            MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "identical text", meta, T0),
            vec(0),
            settings,
            MemoryGovernor.none(),
            T0,
            access);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second =
        store.admit(
            MemoryRecord.create("m2", SCOPE, MemoryType.EPISODIC, "identical text", meta, T0),
            vec(0),
            settings,
            MemoryGovernor.none(),
            T0,
            access);
    assertThat(second).isInstanceOf(AdmissionDecision.Admitted.class);
  }

  @Test
  void eachCutIsValidatedOnItsOwnScale() {
    var defaults = AdmissionSettings.defaults();
    org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
        .isThrownBy(() -> defaults.withSemanticNearDuplicateRejection(true, 0.0, 0.5))
        .withMessageContaining("nearDuplicateRejectionCosine");
    org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
        .isThrownBy(() -> defaults.withSemanticNearDuplicateRejection(true, 0.85, 1.5))
        .withMessageContaining("nearDuplicateRejectionJaccard");
    assertThat(defaults.withSemanticNearDuplicateRejection(true, 0.85, 0.5).describe())
        .contains("rejectND=cosine@0.85,jaccard@0.5");
    assertThat(defaults.describe()).doesNotContain("rejectND");
    assertThat(defaults.describeNearDuplicateRejection())
        .isEqualTo(
            "off cosine@"
                + AdmissionSettings.DEFAULT_NEAR_DUPLICATE_REJECTION_COSINE
                + ",jaccard@"
                + AdmissionSettings.DEFAULT_NEAR_DUPLICATE_REJECTION_JACCARD);
  }

  /** A unit vector at cosine {@code cosine} from {@code vec(0)}. */
  private static float[] at(double cosine) {
    var v = new float[16];
    v[0] = (float) cosine;
    v[1] = (float) Math.sqrt(1 - cosine * cosine);
    return v;
  }

  private static float[] vec(int dim) {
    var v = new float[16];
    v[dim] = 1.0f;
    return v;
  }

  private static float[] farVec() {
    var v = new float[16];
    v[15] = 1.0f;
    return v;
  }
}
