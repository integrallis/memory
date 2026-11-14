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
package com.integrallis.memory.server.extraction;

import com.integrallis.memory.api.inference.FactExtractor;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A composite extractor that tries a primary implementation and, when it fails, falls back to a
 * secondary. Used for local-extraction with hosted fallback (#394): a local model that is not yet
 * loaded or that returns low-quality output does not block ingestion — the hosted extractor answers
 * instead, and the fallback is observable in logs and metrics.
 *
 * <p>The fallback is counted and reported; a high fallback rate is a signal that the local model
 * needs attention (weights missing, prompt drift, temperature too high).
 */
public final class AutoFallbackFactExtractor implements FactExtractor {

  private final FactExtractor primary;
  private final FactExtractor fallback;
  private final AtomicInteger primaryCalls = new AtomicInteger();
  private final AtomicInteger fallbackCalls = new AtomicInteger();

  public AutoFallbackFactExtractor(FactExtractor primary, FactExtractor fallback) {
    if (primary == fallback) {
      throw new IllegalArgumentException("primary and fallback must be different instances");
    }
    this.primary = primary;
    this.fallback = fallback;
  }

  public FactExtractor primary() {
    return primary;
  }

  public FactExtractor fallback() {
    return fallback;
  }

  public int primaryCalls() {
    return primaryCalls.get();
  }

  public int fallbackCalls() {
    return fallbackCalls.get();
  }

  @Override
  public List<Fact> extract(String text) {
    try {
      var result = primary.extract(text);
      primaryCalls.incrementAndGet();
      // If the primary returns empty for non-blank text, try the host.
      if (result.isEmpty() && text != null && !text.isBlank()) {
        return fallbackExtract(text);
      }
      return result;
    } catch (Exception e) {
      return fallbackExtract(text);
    }
  }

  @Override
  public List<Fact> extract(String text, List<String> knownPredicates) {
    try {
      var result = primary.extract(text, knownPredicates);
      primaryCalls.incrementAndGet();
      if (result.isEmpty() && text != null && !text.isBlank()) {
        return fallbackExtract(text, knownPredicates);
      }
      return result;
    } catch (Exception e) {
      return fallbackExtract(text, knownPredicates);
    }
  }

  private List<Fact> fallbackExtract(String text) {
    fallbackCalls.incrementAndGet();
    return fallback.extract(text);
  }

  private List<Fact> fallbackExtract(String text, List<String> knownPredicates) {
    fallbackCalls.incrementAndGet();
    return fallback.extract(text, knownPredicates);
  }

  /**
   * Delegates to the primary; this is for audit, and both extractors share the same instruction.
   */
  @Override
  public Map<String, String> promptHashes() {
    return primary.promptHashes();
  }

  @Override
  public String modelId() {
    return primary.modelId() + " (auto-fallback to " + fallback.modelId() + ")";
  }

  @Override
  public String toString() {
    return "AutoFallbackFactExtractor{primary=" + primary + ", fallback=" + fallback + "}";
  }
}
