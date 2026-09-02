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

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * MuSiQue: multi-hop questions, each shipping twenty paragraphs of which a labelled few actually
 * support the answer.
 *
 * <p>Chosen as the first real measurement because the labels are per-paragraph booleans rather than
 * free text, so recall@k and MRR can be computed directly without an LLM judge standing between the
 * system and the number.
 *
 * <p>What it measures is finding a passage in a small candidate set. It says nothing about writing,
 * consolidation, forgetting or temporal reasoning, and it carries no timestamps, so recency and
 * decay cannot be measured on it at all.
 *
 * <p>Source: {@code musique.json} as distributed with HippoRAG (MIT). MuSiQue itself is CC BY 4.0,
 * Trivedi et al., <i>MuSiQue: Multihop Questions via Single-hop Question Composition</i>, TACL
 * 2022.
 */
public final class MusiqueEvalSet implements EvalSet {

  private final String name;
  private final List<Query> queries;

  private MusiqueEvalSet(String name, List<Query> queries) {
    this.name = name;
    this.queries = queries;
  }

  /**
   * Reads the dataset, keeping at most {@code limit} questions.
   *
   * <p>The subset is the first {@code n} in file order rather than a random sample, so that two
   * runs compare the same questions. A sweep whose questions move between runs cannot attribute a
   * difference in the numbers to the configuration.
   */
  public static MusiqueEvalSet load(Path file, int limit) {
    var mapper = new ObjectMapper();
    var queries = new ArrayList<Query>();
    try {
      var root = mapper.readTree(Files.newInputStream(file));
      for (var record : root) {
        if (queries.size() >= limit) {
          break;
        }
        var documents = new LinkedHashMap<String, String>();
        var relevant = new LinkedHashSet<String>();
        for (var paragraph : record.path("paragraphs")) {
          var id = "p" + paragraph.path("idx").asInt();
          // Title and body both carry signal, and a retriever that only ever sees the body is
          // being measured on less than the dataset provides.
          documents.put(
              id,
              paragraph.path("title").asText() + ". " + paragraph.path("paragraph_text").asText());
          if (paragraph.path("is_supporting").asBoolean()) {
            relevant.add(id);
          }
        }
        // A question whose supporting paragraphs were not marked cannot be scored either way;
        // counting it as a miss would understate recall, counting it as a hit would overstate it.
        if (relevant.isEmpty()) {
          continue;
        }
        queries.add(
            new Query(
                record.path("id").asText(), record.path("question").asText(), documents, relevant));
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read MuSiQue at " + file, e);
    }
    if (queries.isEmpty()) {
      throw new IllegalStateException("no usable questions found in " + file);
    }
    return new MusiqueEvalSet("musique[" + queries.size() + "]", List.copyOf(queries));
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public String provenance() {
    return "MuSiQue (CC BY 4.0, Trivedi et al. TACL 2022), as distributed with HippoRAG (MIT)";
  }

  @Override
  public List<Query> queries() {
    return queries;
  }
}
