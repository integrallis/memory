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
package com.integrallis.memory.facade;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.ScopedTemporalQuery;
import com.integrallis.memory.api.temporal.StructuredData;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Persistent guarded operations for one application-authenticated tenant/subject. The caller
 * authenticates Principal and selects authoritative resource identifiers; this facade does not
 * infer their meaning from question text. All sessions over one store must share a journal.
 * Embeddings are copied and cached only in this instance; the host keeps its embedder stable.
 */
public final class GuardedMemorySession {
  private final MemoryScope scope;
  private final GuardedJournal journal;
  private final Embedder embedder;
  private final Map<String, double[]> embeddings = new LinkedHashMap<>();

  /**
   * Set by {@link #erase()}: every later call is refused rather than served from nothing. Volatile
   * so that {@link #isErased()} can be read without this session's lock by a component that holds
   * its own (#331).
   */
  private volatile boolean erased;

  /**
   * Erases this session's tenant/subject from the shared journal (#309, {@link
   * GuardedJournal#erase}) and fences this instance: its embedding cache is dropped and any later
   * call on it is refused. A session opened afterwards binds the scope afresh.
   *
   * @return the number of stored entries deleted
   */
  public synchronized int erase() {
    erased = true;
    embeddings.clear();
    return journal.erase(scope);
  }

  /** The tenant/subject this session is bound to, as a segment scope. */
  public MemoryScope scope() {
    return scope;
  }

  /**
   * Whether {@link #erase()} has run on this instance. Read without this session's lock, so a
   * component that records work on the session's behalf (the model receipts, #331) can refuse to
   * write for a session that was erased while a request over it was still in flight.
   */
  public boolean isErased() {
    return erased;
  }

  /**
   * Binds one tenant/subject to the shared journal; this constructor does not authenticate users.
   */
  public GuardedMemorySession(MemoryScope scope, GuardedJournal journal, Embedder embedder) {
    this.scope = Objects.requireNonNull(scope, "scope").segment();
    this.journal = Objects.requireNonNull(journal, "journal");
    this.embedder = Objects.requireNonNull(embedder, "embedder");
    journal.bind(this.scope);
  }

  /** Persists a source-authenticated batch, retaining unsupported evidence as pending receipts. */
  public synchronized List<Map<String, Object>> ingestEvents(
      Principal who, List<Map<String, Object>> events) {
    return append(who, events, "evidence");
  }

  /**
   * Persists authorized resolution decisions without altering the pending events they reference.
   */
  public synchronized List<Map<String, Object>> resolvePending(
      Principal who, List<Map<String, Object>> events) {
    return append(who, events, "resolution");
  }

  private List<Map<String, Object>> append(
      Principal who, List<Map<String, Object>> supplied, String type) {
    authorize(who);
    var events = supplied.stream().map(StructuredData::copyMap).toList();
    for (var event : events) {
      if (!who.id().equals(event.get("source")))
        throw new SecurityException("Evidence source must equal the authenticated caller");
    }
    return journal.append(scope, events, type);
  }

  /** Number of persisted operations for this scope; changes exactly when the journal advances. */
  public synchronized long journalPosition(Principal who) {
    authorize(who);
    return journal.replay(scope).next();
  }

  /** Replays and returns immutable audit state with scope and journal configuration identity. */
  public synchronized Map<String, Object> snapshot(Principal who) {
    authorize(who);
    var result = new LinkedHashMap<>(journal.replay(scope).memory().snapshot());
    result.put("journal_format", GuardedJournal.FORMAT);
    result.put("journal_configuration_sha256", journal.configurationSha256());
    result.put("scope", Map.of("tenant", scope.tenantId(), "subject", scope.scopeId()));
    return StructuredData.copyMap(result);
  }

  /**
   * Retrieves only the supplied catalog tuple at explicit valid and known times. Unmatched tuples
   * return no support and invoke no embedder; question text cannot choose a different tuple.
   */
  public synchronized Map<String, Object> retrieveScoped(Principal who, ScopedTemporalQuery query) {
    authorize(who);
    Objects.requireNonNull(query, "query");
    if (!journal.contract().catalogVersion().equals(query.catalogVersion()))
      throw new IllegalArgumentException("Query catalog version differs from journal contract");
    var state = journal.replay(scope).memory();
    if (query.query().mode().equals("alias_bm25")) {
      return state.retrieveScoped(query, Map.of());
    }
    var selected =
        journal.contract().descriptors().entrySet().stream()
            .filter(entry -> entry.getValue().equals(query.resource()))
            .map(Map.Entry::getKey)
            .collect(Collectors.toSet());
    var vectors = new LinkedHashMap<String, double[]>();
    for (var event : state.acceptedEvents()) {
      if (selected.contains(event.get("key"))
          && (Long) event.get("recorded_at") <= query.query().knownAt()) {
        String text = (String) event.get("text");
        vectors.put(text, embedding(text));
      }
    }
    if (!vectors.isEmpty())
      vectors.put(query.query().question(), embedding(query.query().question()));
    return state.retrieveScoped(query, vectors);
  }

  private double[] embedding(String text) {
    return embeddings.computeIfAbsent(
        text,
        key -> {
          float[] vector = Objects.requireNonNull(embedder.embed(key), "embedding");
          var result = new double[vector.length];
          for (int n = 0; n < vector.length; n++) result[n] = vector[n];
          return result;
        });
  }

  private void authorize(Principal who) {
    Objects.requireNonNull(who, "who");
    if (erased) {
      throw new IllegalStateException(
          "This guarded session's tenant/subject was erased; open a new session");
    }
    if (!scope.tenantId().equals(who.tenantId()) || !who.canActFor(scope.scopeId()))
      throw new SecurityException("Principal cannot access this tenant/subject history");
  }
}
