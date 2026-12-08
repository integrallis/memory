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
package com.integrallis.memory.spring.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for the memory auto-configuration, under {@code integrallis.memory}.
 *
 * <p>Every default here is either a measured value or an off switch. Nothing that costs tokens or
 * changes retrieval behaviour turns itself on: an application that adds the dependency gets working
 * memory and secured recall, and opts in to anything else.
 */
@ConfigurationProperties("integrallis.memory")
public class MemoryProperties {

  /** Whether to auto-configure memory beans at all. */
  private boolean enabled = true;

  /**
   * The tenant memories belong to when a conversation id does not name one. Multi-tenant
   * applications should map principals themselves rather than relying on this.
   */
  private String tenant = "default";

  /** The subject memories are about when a conversation id does not name one. */
  private String subject = "default";

  /** Where memories persist between restarts; empty keeps everything in memory. */
  private String dataDir = "";

  private final Recall recall = new Recall();

  private final Retrieval retrieval = new Retrieval();

  private final Rerank rerank = new Rerank();

  private final Capture capture = new Capture();

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  public String getTenant() {
    return tenant;
  }

  public void setTenant(String tenant) {
    this.tenant = tenant;
  }

  public String getSubject() {
    return subject;
  }

  public void setSubject(String subject) {
    this.subject = subject;
  }

  public String getDataDir() {
    return dataDir;
  }

  public void setDataDir(String dataDir) {
    this.dataDir = dataDir;
  }

  public Recall getRecall() {
    return recall;
  }

  public Retrieval getRetrieval() {
    return retrieval;
  }

  public Rerank getRerank() {
    return rerank;
  }

  public Capture getCapture() {
    return capture;
  }

  /** The auto-configured {@code ConversationCaptureAdvisor} (#658). */
  public static class Capture {

    /**
     * The trust the source writing these conversations earns, recorded against each captured turn
     * so that what is promoted from it stays held at that level whoever promotes it: reported (the
     * default, which records nothing) or untrusted. A higher level is refused: capture records only
     * a hold, never a raise.
     */
    private String writerTrust = "reported";

    public String getWriterTrust() {
      return writerTrust;
    }

    public void setWriterTrust(String writerTrust) {
      this.writerTrust = writerTrust;
    }
  }

  /**
   * Retrieval switches (#71, #289, #391), each off by default and unmeasured: the same switches
   * memory-server exposes as {@code memory.server.retrieval.fusion}, {@code
   * memory.server.rerank.difficulty-gate} and {@code memory.server.retrieval.intent-gate}.
   */
  public static class Retrieval {

    /** How the semantic and keyword rankings are combined: rrf, additive or adaptive. */
    private String fusion = "rrf";

    /**
     * Skip the reranker when the best served semantic score is at or above this cosine, in [0, 1];
     * 0 is off. Needs {@code integrallis.memory.rerank.enabled=true}.
     */
    private float difficultyGate = 0.0f;

    /**
     * The intent gate: off, or heuristic (temporal and contradiction questions skip the reranker).
     * Needs {@code integrallis.memory.rerank.enabled=true}.
     */
    private String intentGate = "off";

    public String getFusion() {
      return fusion;
    }

    public void setFusion(String fusion) {
      this.fusion = fusion;
    }

    public float getDifficultyGate() {
      return difficultyGate;
    }

    public void setDifficultyGate(float difficultyGate) {
      this.difficultyGate = difficultyGate;
    }

    public String getIntentGate() {
      return intentGate;
    }

    public void setIntentGate(String intentGate) {
      this.intentGate = intentGate;
    }
  }

  /** The rerank stage: the application's own {@code Reranker} bean, used only when enabled. */
  public static class Rerank {

    /**
     * Whether recall reranks with the application's {@code Reranker} bean. Off by default, so a
     * Reranker an application defines for its own use is never picked up silently.
     */
    private boolean enabled = false;

    /** Candidates fetched per requested result when reranking. */
    private int overFetch = 3;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getOverFetch() {
      return overFetch;
    }

    public void setOverFetch(int overFetch) {
      this.overFetch = overFetch;
    }
  }

  /** The memory-recall advisor's settings. */
  public static class Recall {

    /**
     * Whether to register the recall advisor. Off by default: an advisor silently changing every
     * prompt is a surprise, and an application should ask for memory-grounded answers.
     */
    private boolean enabled = false;

    /** How many memories to put in front of the model. */
    private int limit = 5;

    /**
     * The ceiling on the injected context, in tokens (#73); 0, the default, sets none. Enforced by
     * the library: memories past the budget are dropped from the tail and the context says so.
     */
    private int budgetTokens = 0;

    /**
     * How recalled memories are packed (#73): greedy (whole memories, the default) or index (one
     * line per memory, opened by id). Unmeasured.
     */
    private String packing = "greedy";

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getLimit() {
      return limit;
    }

    public void setLimit(int limit) {
      this.limit = limit;
    }

    public int getBudgetTokens() {
      return budgetTokens;
    }

    public void setBudgetTokens(int budgetTokens) {
      this.budgetTokens = budgetTokens;
    }

    public String getPacking() {
      return packing;
    }

    public void setPacking(String packing) {
      this.packing = packing;
    }
  }
}
