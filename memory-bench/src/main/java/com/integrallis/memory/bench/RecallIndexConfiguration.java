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
package com.integrallis.memory.bench;

import com.integrallis.vectors.core.SimilarityFunction;
import com.integrallis.vectors.db.IndexType;
import com.integrallis.vectors.db.QuantizerKind;
import com.integrallis.vectors.db.SearchRequest;
import com.integrallis.vectors.db.VectorCollection;
import com.integrallis.vectors.db.VectorCollectionConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/** Algorithm selection belongs to this measurement, independently of the product default. */
record RecallIndexConfiguration(IndexType type) {
  RecallIndexConfiguration {
    if (type != IndexType.FLAT && type != IndexType.HNSW) {
      throw new IllegalArgumentException("Only FLAT and HNSW are qualified by this instrument");
    }
  }

  static RecallIndexConfiguration parse(String configured) {
    var value = configured == null ? "flat" : configured.toLowerCase(Locale.ROOT);
    return switch (value) {
      case "flat" -> new RecallIndexConfiguration(IndexType.FLAT);
      case "hnsw" -> new RecallIndexConfiguration(IndexType.HNSW);
      default -> throw new IllegalArgumentException("memory.bench.index must be flat or hnsw");
    };
  }

  VectorCollection open(int dimension) {
    var collection =
        VectorCollection.builder()
            .dimension(dimension)
            .metric(SimilarityFunction.COSINE)
            .indexType(type)
            .quantizer(QuantizerKind.NONE)
            .hnswM(16)
            .hnswEfConstruction(200)
            .hnswBuildThreads(1)
            .build();
    try {
      verify(collection.config());
      return collection;
    } catch (RuntimeException failure) {
      collection.close();
      throw failure;
    }
  }

  void verify(VectorCollectionConfig actual) {
    if (actual.indexType() != type
        || actual.metric() != SimilarityFunction.COSINE
        || actual.quantizerKind() != QuantizerKind.NONE
        || (type == IndexType.HNSW
            && !new VectorCollectionConfig.HnswParams(16, 200, 1).equals(actual.hnswParams()))) {
      throw new IllegalStateException(
          "Recall index configuration differs from requested arm: " + actual);
    }
  }

  String describe(int dimension, int k) {
    try (var probe = open(dimension)) {
      // Memory's adapter initially fetches k+1 (saturating), then widens ties. Report the
      // initial library default and the adaptive policy, not a falsely constant efSearch.
      var initialFetch = (int) Math.min((long) k + 1, Integer.MAX_VALUE);
      var request = SearchRequest.builder(new float[dimension], initialFetch).build();
      return "collection="
          + probe.config()
          + "\n"
          + "search.route=VectorCollectionIndex.search; filter=any; no tombstones\n"
          + "search.initialFetch="
          + initialFetch
          + "\n"
          + "search.initialSearchListSize="
          + request.searchListSize()
          + "\n"
          + "search.overQueryFactor="
          + request.overQueryFactor()
          + "\n"
          + "search.filterExpansion="
          + request.filterExpansion()
          + "\n"
          + "search.multiStart="
          + request.searchMultiStart()
          + "\n"
          + "search.policy=adapter-managed defaults; tied boundaries may widen fetch and search list; "
          + "FLAT ignores search list; no fixed efSearch override\n";
    }
  }

  static Path retainConfiguration(Path observations, String description) {
    var file = observations.resolveSibling(observations.getFileName() + ".configuration.txt");
    try {
      Files.writeString(file, description, StandardOpenOption.CREATE_NEW);
      return file;
    } catch (IOException failure) {
      throw new UncheckedIOException("Cannot retain recall index configuration", failure);
    }
  }
}
