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
package com.integrallis.memory.bench.dataset;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A published evaluation set: queries with documents to search and labels saying which of them
 * answer the query.
 *
 * <p>These come from datasets published by other people, which is the whole point of them. A corpus
 * written by the same hand as the system under test scores well on the cases that hand thought of,
 * so it can show that behaviour changed but never that behaviour is good.
 *
 * <p>Documents are carried per query rather than as one shared corpus because that is the form the
 * multi-hop QA sets take: each question ships its supporting paragraphs mixed with distractors.
 * That shape also means one query's evaluation cannot influence the next, which matters here —
 * recall records that a memory was read, so a shared store would let earlier queries change the
 * ranking later ones see.
 */
public interface EvalSet {

  /** The name reported beside results, including any subsetting. */
  String name();

  /** How the data is licensed and where it came from, printed with the results. */
  String provenance();

  List<Query> queries();

  /**
   * One query, the documents it is to be searched against, and the ids that correctly answer it.
   *
   * <p>Times are carried when the dataset has them. Without them a recency or decay stage cannot be
   * measured at all — every memory looks equally old, so the stage has nothing to rank on and its
   * ablation reports a flat line that reads like "no effect" when it is really "no data". The
   * retrieval sets have no timestamps; the conversational ones do.
   *
   * @param id the dataset's own identifier, so a result can be traced back to a record
   * @param text the question as asked
   * @param documents document id to text
   * @param relevant the subset of document ids labelled as answering the query
   * @param documentTimes when each document was written, empty if the dataset does not say
   * @param askedAt when the question was asked, which is "now" for the purposes of recency
   */
  record Query(
      String id,
      String text,
      Map<String, String> documents,
      Set<String> relevant,
      Map<String, Instant> documentTimes,
      Instant askedAt) {

    /** A query from a dataset that records no times. */
    public Query(String id, String text, Map<String, String> documents, Set<String> relevant) {
      this(id, text, documents, relevant, Map.of(), TIMELESS);
    }

    public Query {
      // Order-preserving copies, never Map.copyOf/Set.copyOf: those iterate in an order salted per
      // JVM, so every sweep that wrote a query's documents in iteration order wrote them in a
      // different order on every run, and an HNSW index built from them was a different graph.
      documents = Collections.unmodifiableMap(new LinkedHashMap<>(documents));
      relevant = Collections.unmodifiableSet(new LinkedHashSet<>(relevant));
      documentTimes = Collections.unmodifiableMap(new LinkedHashMap<>(documentTimes));
      // Every document id must be one the store accepts as a new record id (#696), so a loader
      // that passes a dataset's keys through fails here, at load, not part-way through a sweep.
      for (var documentId : documents.keySet()) {
        if (documentId.indexOf(com.integrallis.memory.core.MemoryStore.LINK_SEPARATOR) >= 0) {
          throw new IllegalArgumentException(
              "query "
                  + id
                  + " has document id '"
                  + documentId
                  + "', which holds the record-link separator a record id may not hold");
        }
      }
      if (!documents.keySet().containsAll(relevant)) {
        throw new IllegalArgumentException(
            "query " + id + " is labelled with documents that are not in its candidate set");
      }
      if (!documents.keySet().containsAll(documentTimes.keySet())) {
        throw new IllegalArgumentException(
            "query " + id + " times a document that is not in its candidate set");
      }
    }

    /** Whether this query can exercise a recency or decay stage. */
    public boolean isTimed() {
      return !documentTimes.isEmpty();
    }

    /** When a document was written, or the fixed instant used by timeless datasets. */
    public Instant timeOf(String documentId) {
      return documentTimes.getOrDefault(documentId, TIMELESS.minusSeconds(86400));
    }
  }

  /**
   * The instant standing in for "now" where a dataset records no times. Fixed rather than the wall
   * clock so that two runs of a timeless dataset compare.
   */
  Instant TIMELESS = Instant.parse("2026-03-02T00:00:00Z");
}
