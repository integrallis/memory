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
 * semantically similar (embedding cosine >= threshold) and textually overlapping (Jaccard >=
 * threshold) to an existing record of the same type, it is rejected BEFORE contradiction detection.
 *
 * <p>The rejection test uses a longer sentence at 0.70 and controlled identical embeddings. The
 * short "Jordan prefers email" / "Jordan prefers phone" example has Jaccard 0.5, so it does not
 * satisfy the issue's 0.85 acceptance; the labelled comparison records that gap separately.
 */
class SemanticNearDuplicateGateTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  private MemoryStore store;

  @AfterEach
  void tearDown() {
    if (store != null) {
      store.close();
    }
  }

  private MemoryStore storeWithRejection(double threshold) {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(16),
        new Bm25TextIndex(),
        RetrievalSettings.defaults());
  }

  private AdmissionDecision admit(
      MemoryStore store, String id, String content, float[] embedding, double threshold) {
    return admit(store, id, content, embedding, threshold, "Jordan", "prefers");
  }

  private AdmissionDecision admit(
      MemoryStore store,
      String id,
      String content,
      float[] embedding,
      double threshold,
      String subject,
      String predicate) {
    var meta = new LinkedHashMap<String, String>();
    meta.put("subject", subject);
    meta.put("predicate", predicate);
    var record = MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, content, meta, T0);
    return store.admit(
        record,
        embedding,
        AdmissionSettings.defaults().withSemanticNearDuplicateRejection(threshold),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void theGateDisabled_allowsContradictionToReachAdjudication() {
    // threshold = 0 disables the gate; the second claim reaches contradiction detection.
    store = storeWithRejection(0.0);

    var first = admit(store, "m1", "Jordan prefers email for contact.", vec(0), 0.0);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit(store, "m2", "Jordan prefers phone for contact.", vec(1), 0.0);
    assertThat(second).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void highJaccardAndSimilarEmbedding_rejectsBeforeContradiction() {
    // "Jordan prefers email for all contact" vs "Jordan prefers phone for all contact"
    // Jaccard = 5/7 = 0.714 (intersection: jordan, prefers, for, all, contact; union + email,
    // phone).
    // Same embedding → cosine 1.0, well above the 0.70 threshold.
    // Both checks pass → rejected before contradiction detection.
    store = storeWithRejection(0.70);

    var first = admit(store, "m1", "Jordan prefers email for all contact", vec(0), 0.70);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit(store, "m2", "Jordan prefers phone for all contact", vec(0), 0.70);
    assertThat(second).isInstanceOf(AdmissionDecision.Refused.class);
    var refused = (AdmissionDecision.Refused) second;
    assertThat(refused.reason()).contains("semantic near-duplicate");
    assertThat(refused.reason()).contains("m1");
  }

  @Test
  void lowJaccard_ignoresEmbeddingAndAllowsAdmit() {
    // Same embedding (cosine 1.0), but completely different text → Jaccard ~0.0.
    // Jaccard gate does not fire despite perfect embedding similarity.
    // Different subject so contradiction detection is skipped.
    store = storeWithRejection(0.70);

    var first = admit(store, "m1", "Jordan prefers email for all contact", vec(0), 0.70);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second =
        admit(
            store,
            "m2",
            "Staging database restored from backup nightly.",
            vec(0),
            0.70,
            "db",
            "backup");
    // Same embedding triggers the existing semanticDedup reporting gate (NearDuplicate),
    // but NOT the new rejection gate because Jaccard is near zero.
    assertThat(second)
        .isInstanceOfAny(AdmissionDecision.Admitted.class, AdmissionDecision.NearDuplicate.class);
  }

  @Test
  void lowEmbedding_differentText_jaccardIrrelevant() {
    // Different embeddings (cosine ~0.0), high Jaccard is irrelevant because embedding fails.
    store = storeWithRejection(0.70);

    var first = admit(store, "m1", "Jordan prefers email for all contact", vec(0), 0.70);
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second = admit(store, "m2", "Jordan prefers phone for all contact", farVec(), 0.70);
    // Embedding too far → gate does not fire → reaches contradiction detection.
    assertThat(second).isInstanceOf(AdmissionDecision.Contradicts.class);
  }

  @Test
  void differentType_sameTextAndEmbedding_notRejected() {
    // Same embedding, same text, but different type → gate scoped to type.
    store = storeWithRejection(0.70);

    var meta = new LinkedHashMap<String, String>();
    meta.put("subject", "Jordan");
    meta.put("predicate", "prefers");

    var first =
        store.admit(
            MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "identical text", meta, T0),
            vec(0),
            AdmissionSettings.defaults().withSemanticNearDuplicateRejection(0.70),
            MemoryGovernor.none(),
            T0,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));
    assertThat(first).isInstanceOf(AdmissionDecision.Admitted.class);

    var second =
        store.admit(
            MemoryRecord.create("m2", SCOPE, MemoryType.EPISODIC, "identical text", meta, T0),
            vec(0),
            AdmissionSettings.defaults().withSemanticNearDuplicateRejection(0.70),
            MemoryGovernor.none(),
            T0,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));
    assertThat(second).isInstanceOf(AdmissionDecision.Admitted.class);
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
