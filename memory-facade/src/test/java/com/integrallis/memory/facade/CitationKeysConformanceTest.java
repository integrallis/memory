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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * The guard for #266's class: a memory citing a record it restates under a key the derived-source
 * cascade does not read, so forgetting or erasing the cited record never reaches it. Every metadata
 * key that names a record ({@link SecuredMemoryStore#RECORD_ID_KEYS}, itself kept exhaustive by
 * {@code RecordIdKeysConformanceTest}) is either a citation, read by {@link Derivation#sourceIdsOf}
 * through {@link Derivation#CITATION_KEYS}, or in {@link #NOT_A_CITATION} with why the cascade must
 * not follow it. A new key that names a record fails here until someone classifies it.
 */
class CitationKeysConformanceTest {

  /** Keys that name a record without restating it, with what the link is instead. */
  private static final Map<String, String> NOT_A_CITATION = notACitation();

  private static Map<String, String> notACitation() {
    var keys = new TreeMap<String, String>();
    keys.put(
        com.integrallis.memory.core.MemoryStore.SUPERSEDED_BY_KEY,
        "a version link to the newer version; supersession is the retirement itself");
    keys.put(
        com.integrallis.memory.core.MemoryStore.SUPERSEDES_KEY,
        "a version link to the older version the record replaced, not content it restates");
    keys.put(Derivation.STALE_SOURCE_KEY, "the cascade's own mark naming sources already retired");
    keys.put(
        com.integrallis.memory.core.TaskRevertPlan.REINSTATES_KEY,
        "a stand-in link; the cascade follows it through MemoryStore.standingFor (#554)");
    keys.put(
        com.integrallis.memory.core.consolidation.PredicateConsolidation.REKEYED_FROM_KEY,
        "a re-key moves the same content; the cascade ignores a re-key by design");
    keys.put(
        com.integrallis.memory.core.consolidation.PredicateConsolidation.REKEYED_TO_KEY,
        "a re-key moves the same content; the cascade ignores a re-key by design");
    keys.put(
        com.integrallis.memory.core.MemoryStore.MERGED_INTO_KEY,
        "a stand-in link; the cascade follows it through MemoryStore.standingFor (#532)");
    keys.put(
        com.integrallis.memory.core.MemoryStore.UNFOLDED_FROM_KEY,
        "a reinstated version of the folded memory itself, not a restatement of it (#530)");
    var recallMark =
        "an engine recall mark on a served record (#520), never stored: not a citation";
    keys.put(com.integrallis.memory.core.MemoryStore.CURRENT_VERSION_KEY, recallMark);
    keys.put(com.integrallis.memory.core.MemoryStore.CURRENT_VERSION_OF_KEY, recallMark);
    keys.put(com.integrallis.memory.core.MemoryStore.STALE_SOURCE_RETIRED_KEY, recallMark);
    keys.put(com.integrallis.memory.core.MemoryStore.STALE_SOURCE_CURRENT_KEY, recallMark);
    keys.put(com.integrallis.memory.core.MemoryStore.CURRENT_VERSION_OF_SOURCE_KEY, recallMark);
    keys.put(com.integrallis.memory.core.MemoryStore.CURRENT_VERSION_OF_SOURCE_FOR_KEY, recallMark);
    return java.util.Collections.unmodifiableMap(keys);
  }

  @Test
  void everyKeyThatNamesARecordIsClassifiedAsACitationOrNot() {
    var unclassified = new TreeSet<String>();
    for (var key : SecuredMemoryStore.RECORD_ID_KEYS) {
      if (!Derivation.CITATION_KEYS.contains(key) && !NOT_A_CITATION.containsKey(key)) {
        unclassified.add(key);
      }
    }
    assertThat(unclassified)
        .as("record-naming keys neither in Derivation.CITATION_KEYS nor in NOT_A_CITATION")
        .isEmpty();
    var both = new TreeMap<>(NOT_A_CITATION);
    both.keySet().retainAll(Derivation.CITATION_KEYS);
    assertThat(both).as("keys classified both ways").isEmpty();
    assertThat(SecuredMemoryStore.RECORD_ID_KEYS).containsAll(Derivation.CITATION_KEYS);
    assertThat(SecuredMemoryStore.RECORD_ID_KEYS).containsAll(NOT_A_CITATION.keySet());
  }
}
