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
 * HotpotQA and 2WikiMultihopQA, which share a record shape: a question, a handful of candidate
 * documents keyed by title, and {@code supporting_facts} naming the titles that answer it.
 *
 * <p>Relevance here is at document granularity. The dataset also records which sentence within a
 * document supports the answer, which is finer than anything the store retrieves, so that detail is
 * discarded rather than approximated.
 *
 * <p>Sources: HotpotQA (CC BY-SA 4.0, Yang et al., EMNLP 2018) and 2WikiMultihopQA (Apache-2.0, Ho
 * et al., COLING 2020), both as distributed with HippoRAG (MIT).
 */
public final class SupportingFactsEvalSet implements EvalSet {

  private final String name;
  private final String provenance;
  private final List<Query> queries;

  private SupportingFactsEvalSet(String name, String provenance, List<Query> queries) {
    this.name = name;
    this.provenance = provenance;
    this.queries = queries;
  }

  /**
   * Reads at most {@code limit} questions in file order.
   *
   * <p>File order rather than a random sample, so two runs compare the same questions; a sweep
   * whose questions move between runs cannot attribute a change in the numbers to configuration.
   */
  public static SupportingFactsEvalSet load(String key, String provenance, Path file, int limit) {
    var mapper = new ObjectMapper();
    var queries = new ArrayList<Query>();
    try {
      var root = mapper.readTree(Files.newInputStream(file));
      for (var record : root) {
        if (queries.size() >= limit) {
          break;
        }
        var documents = new LinkedHashMap<String, String>();
        for (var entry : record.path("context")) {
          // [title, [sentence, ...]] — the title carries signal and is also the join key the
          // labels use, so it is indexed along with the body.
          var title = entry.path(0).asText();
          var body = new StringBuilder(title).append('.');
          for (var sentence : entry.path(1)) {
            body.append(' ').append(sentence.asText().strip());
          }
          // Keyed by the comma-free record id; the body keeps the title as published.
          documents.put(recordId(title), body.toString());
        }
        var relevant = new LinkedHashSet<String>();
        for (var fact : record.path("supporting_facts")) {
          var title = fact.path(0).asText();
          // A label naming a document absent from the candidates would silently cap recall below
          // one; skipping it keeps the ceiling honest, and the count below reports how often.
          // The same mapping as the documents, so a label matches its document exactly.
          var id = recordId(title);
          if (documents.containsKey(id)) {
            relevant.add(id);
          }
        }
        if (relevant.isEmpty()) {
          continue;
        }
        queries.add(
            new Query(
                record.path("_id").asText(),
                record.path("question").asText(),
                documents,
                relevant));
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + key + " at " + file, e);
    }
    if (queries.isEmpty()) {
      throw new IllegalStateException("no usable questions found in " + file);
    }
    return new SupportingFactsEvalSet(
        key + "[" + queries.size() + "]", provenance, List.copyOf(queries));
  }

  /**
   * The record id a title is stored under. Titles carry commas ("Paris, Texas"), which a record id
   * may not since #696 ({@link com.integrallis.memory.core.MemoryStore#LINK_SEPARATOR}), so {@code
   * %} becomes {@code %25} and {@code ,} becomes {@code %2C}. Escaping the escape character first
   * makes the mapping injective and {@link #title} its inverse; a title with neither character is
   * its own id.
   */
  static String recordId(String title) {
    return title.replace("%", "%25").replace(",", "%2C");
  }

  /** The title {@link #recordId} mapped to {@code recordId}. */
  static String title(String recordId) {
    var out = new StringBuilder(recordId.length());
    for (var i = 0; i < recordId.length(); i++) {
      var c = recordId.charAt(i);
      if (c == '%' && recordId.startsWith("%2C", i)) {
        out.append(',');
        i += 2;
      } else if (c == '%' && recordId.startsWith("%25", i)) {
        out.append('%');
        i += 2;
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public String provenance() {
    return provenance;
  }

  @Override
  public List<Query> queries() {
    return queries;
  }
}
