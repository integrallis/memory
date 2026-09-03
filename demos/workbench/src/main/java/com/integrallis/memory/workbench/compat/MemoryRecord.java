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

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The reference system's record shape, as the workbench templates and services consume it. */
public class MemoryRecord {

  private String id;
  private String text;
  private String memoryType;
  private String userId;
  private List<String> topics = new ArrayList<>();
  private List<String> entities = new ArrayList<>();
  private Map<String, Object> metadata = new LinkedHashMap<>();
  private Instant createdAt = Instant.now();
  private double relevanceScore;
  private boolean pinned;

  public static Builder builder() {
    return new Builder();
  }

  public String getId() {
    return id;
  }

  public String getText() {
    return text;
  }

  public String getMemoryType() {
    return memoryType;
  }

  public String getUserId() {
    return userId;
  }

  public List<String> getTopics() {
    return topics;
  }

  public List<String> getEntities() {
    return entities;
  }

  public Map<String, Object> getMetadata() {
    return metadata;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public double getRelevanceScore() {
    return relevanceScore;
  }

  public boolean isPinned() {
    return pinned;
  }

  public void setId(String id) {
    this.id = id;
  }

  public void setText(String text) {
    this.text = text;
  }

  public void setMemoryType(String memoryType) {
    this.memoryType = memoryType;
  }

  public void setUserId(String userId) {
    this.userId = userId;
  }

  public void setTopics(List<String> topics) {
    this.topics = topics;
  }

  public void setEntities(List<String> entities) {
    this.entities = entities;
  }

  public void setMetadata(Map<String, Object> metadata) {
    this.metadata = metadata;
  }

  public void setCreatedAt(Instant createdAt) {
    this.createdAt = createdAt;
  }

  public void setRelevanceScore(double relevanceScore) {
    this.relevanceScore = relevanceScore;
  }

  public void setPinned(boolean pinned) {
    this.pinned = pinned;
  }

  public Builder toBuilder() {
    var b = new Builder();
    b.record.id = id;
    b.record.text = text;
    b.record.memoryType = memoryType;
    b.record.userId = userId;
    b.record.topics = new ArrayList<>(topics);
    b.record.entities = new ArrayList<>(entities);
    b.record.metadata = new LinkedHashMap<>(metadata);
    b.record.createdAt = createdAt;
    return b;
  }

  /** Fluent construction matching the reference builder the scenario player uses. */
  public static final class Builder {
    private final MemoryRecord record = new MemoryRecord();

    public Builder id(String id) {
      record.id = id;
      return this;
    }

    public Builder text(String text) {
      record.text = text;
      return this;
    }

    public Builder memoryType(String memoryType) {
      record.memoryType = memoryType;
      return this;
    }

    public Builder userId(String userId) {
      record.userId = userId;
      return this;
    }

    public Builder topics(List<String> topics) {
      record.topics = new ArrayList<>(topics);
      return this;
    }

    public Builder entities(List<String> entities) {
      record.entities = new ArrayList<>(entities);
      return this;
    }

    public Builder metadata(Map<String, Object> metadata) {
      record.metadata = new LinkedHashMap<>(metadata);
      return this;
    }

    public Builder createdAt(Instant createdAt) {
      record.createdAt = createdAt;
      return this;
    }

    public Builder pinned(boolean pinned) {
      record.pinned = pinned;
      return this;
    }

    public Builder relevanceScore(double score) {
      record.relevanceScore = score;
      return this;
    }

    public MemoryRecord build() {
      return record;
    }
  }
}
