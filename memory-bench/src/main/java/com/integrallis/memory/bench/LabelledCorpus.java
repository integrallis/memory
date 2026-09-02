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

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A small hand-labelled corpus for tuning retrieval knobs.
 *
 * <p>This is deliberately <b>not</b> a benchmark. It is far too small to say anything about how
 * this system compares to others, and it was written by the same person tuning against it. Its only
 * job is to turn "pick a similarity floor" from a guess into a measurement, and to be the first
 * thing that breaks if a retrieval change makes matters worse.
 *
 * <p>Comparable numbers come from running the real MemoryAgentBench through its own harness. These
 * numbers must never be reported as if they were that.
 *
 * <p>Queries are written to exercise cases retrieval gets wrong in different ways: paraphrase with
 * no shared vocabulary, exact identifiers an embedding blurs, near-miss topics that share words but
 * not meaning, and queries whose right answer is nothing at all.
 */
final class LabelledCorpus {

  private LabelledCorpus() {}

  /** Memory id to its text. */
  static final Map<String, String> MEMORIES =
      Map.ofEntries(
          Map.entry("refund-window", "Refunds are available within thirty days of purchase."),
          Map.entry("refund-method", "Refunds are issued to the original payment method."),
          Map.entry(
              "shipping-time", "Orders usually arrive five to seven business days after dispatch."),
          Map.entry("shipping-cost", "Delivery is free on orders over fifty pounds."),
          Map.entry("chair-order", "Recommended the Aeron chair in graphite, order SKU-99042."),
          Map.entry("desk-order", "Ordered the standing desk in oak, reference SKU-10233."),
          Map.entry("user-role", "Jordan is an engineering manager at CloudScale."),
          Map.entry(
              "user-pref-email", "Jordan prefers to be contacted by email rather than phone."),
          Map.entry(
              "meeting", "The quarterly planning meeting moved to the first Tuesday of March."),
          Map.entry("warranty", "The warranty covers manufacturing defects for two years."));

  /** A query and the memories a correct system should return for it. */
  record Query(String text, Set<String> relevant, String probes) {}

  static final List<Query> QUERIES =
      List.of(
          new Query(
              "how do I get my money back?",
              Set.of("refund-window", "refund-method"),
              "paraphrase, no shared vocabulary"),
          new Query(
              "when will my parcel turn up?",
              Set.of("shipping-time"),
              "paraphrase, no shared vocabulary"),
          new Query("SKU-99042", Set.of("chair-order"), "exact identifier"),
          new Query("SKU-10233", Set.of("desk-order"), "exact identifier"),
          new Query("what does Jordan do for a living?", Set.of("user-role"), "paraphrase"),
          new Query("how should I reach Jordan?", Set.of("user-pref-email"), "paraphrase"),
          new Query("how long is the guarantee?", Set.of("warranty"), "synonym"),
          new Query("when is the planning session?", Set.of("meeting"), "synonym"),
          new Query("is postage charged?", Set.of("shipping-cost"), "paraphrase"),
          new Query("orbital mechanics of binary stars", Set.of(), "nothing is relevant"));
}
