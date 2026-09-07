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
package com.integrallis.memory.api.inference;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * What the questions are about, as a signal for which relations are worth stabilising.
 *
 * <p>The relations a memory should work hardest to keep consistent are the ones people actually ask
 * about. A predicate nobody queries can fragment harmlessly; one that every question turns on must
 * keep a single key or corrections are lost on exactly the claims that matter. Today the ordering
 * fed back to extraction is <em>write</em> frequency, which is the signal we happen to have rather
 * than the signal we want.
 *
 * <p><b>This is a seam, not a result.</b> The default records nothing and changes nothing, so a
 * deployment behaves exactly as it does today until an implementation is installed and measured.
 * The bundled counting implementation is an <em>experimental first cut</em>: it is deliberately the
 * simplest thing that could produce the signal, so that a benchmark comparing it against {@link
 * #none()} measures the idea and not an elaboration of it.
 *
 * <p><b>The prerequisite, stated plainly.</b> Any query-derived ordering is empty at cold start and
 * only becomes useful once a deployment has served real questions. That is the same limitation
 * already recorded for learned trunk depth, and it is the reason this ships as an observer with a
 * no-op default rather than as a behaviour change.
 *
 * <p>The more speculative form of the idea — <em>minting</em> a relation because questions keep
 * asking for one the store has no key for, so the schema follows reads rather than writes — is not
 * implemented here and has no evidence behind it. It would fit this interface, which is part of why
 * the interface is shaped around observation rather than around ranking.
 */
public interface QueryVocabularySignal {

  /**
   * A question was asked of this scope.
   *
   * <p>Called on the retrieval path, so it must be cheap and must never throw: a memory that fails
   * to answer because its telemetry failed is a worse outcome than losing the telemetry.
   *
   * @param query the question as asked
   * @param retrievedPredicates the relations of the records retrieval actually returned, which is
   *     the closest available evidence of what the question was about
   */
  void observe(String query, List<String> retrievedPredicates);

  /**
   * Relations ordered by how much the questions care about them, most first.
   *
   * @param limit at most this many
   * @return an ordering, or empty when nothing has been observed — callers fall back to whatever
   *     ordering they used before
   */
  List<String> rankedByDemand(int limit);

  /** Records nothing, ranks nothing. The default, and the control arm for any measurement. */
  static QueryVocabularySignal none() {
    return new QueryVocabularySignal() {
      @Override
      public void observe(String query, List<String> retrievedPredicates) {
        // deliberately nothing
      }

      @Override
      public List<String> rankedByDemand(int limit) {
        return List.of();
      }
    };
  }

  /**
   * An in-memory count of which relations the questions retrieve — the experimental first cut.
   *
   * <p>Counts the predicate of every record a query returned. That is a proxy and a biased one: it
   * can only observe relations retrieval already finds, so a relation the store names badly enough
   * to be unfindable will never accumulate demand. The bias is worth stating because it bounds what
   * this can be used for — it can rank relations that exist, and it cannot discover ones that are
   * missing.
   *
   * <p>Bounded by {@code capacity} so an unbounded query stream cannot grow it without limit; the
   * least-demanded entry is dropped when full, which is the entry the ranking would not have
   * returned anyway.
   *
   * <p>Not persisted. A restart forgets, which for an experimental signal is the honest behaviour:
   * persisting it would make a benchmark arm depend on how long the process had been up.
   */
  static QueryVocabularySignal counting(int capacity) {
    if (capacity < 1) {
      throw new IllegalArgumentException("capacity must be positive: " + capacity);
    }
    var counts = new ConcurrentHashMap<String, LongAdder>();
    return new QueryVocabularySignal() {
      @Override
      public void observe(String query, List<String> retrievedPredicates) {
        if (retrievedPredicates == null) {
          return;
        }
        for (var predicate : retrievedPredicates) {
          if (predicate == null || predicate.isBlank()) {
            continue;
          }
          var key = predicate.strip().toLowerCase(Locale.ROOT);
          counts.computeIfAbsent(key, k -> new LongAdder()).increment();
        }
        if (counts.size() > capacity) {
          counts.entrySet().stream()
              .min(Comparator.comparingLong(e -> e.getValue().sum()))
              .map(Map.Entry::getKey)
              .ifPresent(counts::remove);
        }
      }

      @Override
      public List<String> rankedByDemand(int limit) {
        return counts.entrySet().stream()
            .sorted(
                Comparator.comparingLong((Map.Entry<String, LongAdder> e) -> e.getValue().sum())
                    .reversed())
            .limit(Math.max(0, limit))
            .map(Map.Entry::getKey)
            .toList();
      }
    };
  }

  /** Implementations on the classpath; {@link #none()} when there are none. */
  static QueryVocabularySignal discover() {
    var found = new ArrayList<QueryVocabularySignal>();
    ServiceLoader.load(QueryVocabularySignal.class).forEach(found::add);
    if (found.isEmpty()) {
      return none();
    }
    if (found.size() == 1) {
      return found.getFirst();
    }
    var all = List.copyOf(found);
    return new QueryVocabularySignal() {
      @Override
      public void observe(String query, List<String> retrievedPredicates) {
        for (var signal : all) {
          signal.observe(query, retrievedPredicates);
        }
      }

      @Override
      public List<String> rankedByDemand(int limit) {
        for (var signal : all) {
          var ranked = signal.rankedByDemand(limit);
          if (!ranked.isEmpty()) {
            return ranked;
          }
        }
        return List.of();
      }
    };
  }

  /** Guards a signal so a failing implementation cannot take the retrieval path with it. */
  static QueryVocabularySignal quiet(QueryVocabularySignal delegate) {
    Objects.requireNonNull(delegate, "delegate");
    return new QueryVocabularySignal() {
      @Override
      public void observe(String query, List<String> retrievedPredicates) {
        try {
          delegate.observe(query, retrievedPredicates);
        } catch (RuntimeException ignored) {
          // Telemetry must never fail a query. See the interface note.
        }
      }

      @Override
      public List<String> rankedByDemand(int limit) {
        try {
          return delegate.rankedByDemand(limit);
        } catch (RuntimeException ignored) {
          return List.of();
        }
      }
    };
  }
}
