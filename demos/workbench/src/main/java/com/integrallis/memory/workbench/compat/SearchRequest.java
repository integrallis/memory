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
package com.integrallis.memory.workbench.compat;

import java.util.ArrayList;
import java.util.List;

/** The reference search request, restricted to the fields the workbench actually sets. */
public class SearchRequest {

  public enum SearchMode {
    TEXT,
    VECTOR,
    HYBRID,
    FILTER_ONLY
  }

  private String semanticQuery;
  private String textQuery;
  private String userId;
  private String memoryType;
  private List<String> topics = new ArrayList<>();
  private int limit = 10;
  private SearchMode mode = SearchMode.HYBRID;
  private boolean recencyBoost;

  public static SearchRequestBuilder builder() {
    return new SearchRequestBuilder();
  }

  public String getSemanticQuery() {
    return semanticQuery;
  }

  public String getTextQuery() {
    return textQuery;
  }

  public String getUserId() {
    return userId;
  }

  public String getMemoryType() {
    return memoryType;
  }

  public List<String> getTopics() {
    return topics;
  }

  public int getLimit() {
    return limit;
  }

  public SearchMode getMode() {
    return mode;
  }

  public boolean isRecencyBoost() {
    return recencyBoost;
  }

  /** Named as in the reference so builder-typed locals keep compiling. */
  public static final class SearchRequestBuilder {
    private final SearchRequest request = new SearchRequest();

    public SearchRequestBuilder semanticQuery(String q) {
      request.semanticQuery = q;
      return this;
    }

    public SearchRequestBuilder textQuery(String q) {
      request.textQuery = q;
      return this;
    }

    public SearchRequestBuilder userId(String userId) {
      request.userId = userId;
      return this;
    }

    public SearchRequestBuilder memoryType(String type) {
      request.memoryType = type;
      return this;
    }

    public SearchRequestBuilder memoryTypes(List<String> types) {
      request.memoryType = types.isEmpty() ? null : types.getFirst();
      return this;
    }

    public SearchRequestBuilder topics(List<String> topics) {
      request.topics = new ArrayList<>(topics);
      return this;
    }

    public SearchRequestBuilder limit(int limit) {
      request.limit = limit;
      return this;
    }

    public SearchRequestBuilder mode(SearchMode mode) {
      request.mode = mode;
      return this;
    }

    public SearchRequestBuilder recencyBoost(boolean boost) {
      request.recencyBoost = boost;
      return this;
    }

    public SearchRequest build() {
      return request;
    }
  }
}
