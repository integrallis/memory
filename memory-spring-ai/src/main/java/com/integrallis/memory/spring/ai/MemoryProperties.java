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

  /** The memory-recall advisor's settings. */
  public static class Recall {

    /**
     * Whether to register the recall advisor. Off by default: an advisor silently changing every
     * prompt is a surprise, and an application should ask for memory-grounded answers.
     */
    private boolean enabled = false;

    /** How many memories to put in front of the model. */
    private int limit = 5;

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
  }
}
