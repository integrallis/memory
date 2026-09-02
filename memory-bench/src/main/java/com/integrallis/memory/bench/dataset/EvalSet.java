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
   * @param id the dataset's own identifier, so a result can be traced back to a record
   * @param text the question as asked
   * @param documents document id to text
   * @param relevant the subset of document ids labelled as answering the query
   */
  record Query(String id, String text, Map<String, String> documents, Set<String> relevant) {
    public Query {
      documents = Map.copyOf(documents);
      relevant = Set.copyOf(relevant);
      if (!documents.keySet().containsAll(relevant)) {
        throw new IllegalArgumentException(
            "query " + id + " is labelled with documents that are not in its candidate set");
      }
    }
  }
}
