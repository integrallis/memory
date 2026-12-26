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
package com.integrallis.memory.spring.ai.session;

import com.integrallis.memory.api.inference.Embedder;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventQuery;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;

/**
 * A {@link SessionRepository} that answers {@link #searchEvents}, and with it Spring AI's {@code
 * conversation_search} tool, with keyword matches and then semantic hits (#443); every other method
 * is the wrapped repository's own.
 *
 * <p>Spring AI's default search ({@link EventQuery#apply}) finds a message only when its text holds
 * a keyword, so a model looking for "invoice" never finds "the bill has not arrived". This search
 * runs two channels over the session's whole log, the events a compaction covered included:
 *
 * <ol>
 *   <li><b>Keyword.</b> The messages {@link EventQuery#matches} accepts, oldest first: exactly the
 *       reference answer, so an application relying on keyword semantics loses nothing.
 *   <li><b>Embedding.</b> The other messages the query also admits (a {@link EventType#MESSAGE}
 *       event, not synthetic, of a searched message type, not older than {@code since}), ranked by
 *       the cosine similarity of their text's embedding to the embedding of the keywords joined by
 *       spaces, most similar first (log order breaks ties), keeping those at or above the
 *       similarity floor.
 * </ol>
 *
 * The keyword matches come first, then the semantic hits, and the query's page is cut from that one
 * list within {@link EventQuery#MAX_MATCHES}. The semantic part is therefore ordered by similarity,
 * not by time, and the tool's description, which promises keyword matches oldest first, describes
 * only its first part. A search the keyword channel fills to the page's limit embeds nothing.
 *
 * <p>The frozen published-data evaluation in {@code benchmark-results/2026-12-25-session-search}
 * found no consistent recall improvement in its primary ANY mode: keyword results already filled
 * almost every first page. The separately reported ALL sensitivity mode improved. This fixed
 * keyword constructor and dataset selection do not establish a general similarity floor; the
 * application chooses it. Because it can add matches the reference does not, this repository does
 * not claim Spring AI's contract for search; with a semantic channel that finds nothing it passes
 * the contract unmodified ({@code SemanticSearchDelegationContractTest}).
 *
 * <p>Each message's embedding is cached by session and event id (events never change), up to a
 * bound, least recently used first out, and dropped with its session: on delete, on an expiry
 * sweep, and, over {@link MemorySessionRepository}, whenever the repository removes the session (an
 * erasure included).
 */
public final class SemanticSearchSessionRepository implements SessionRepository {

  private final SessionRepository delegate;
  private final Embedder embedder;
  private final double minSimilarity;

  private record CacheKey(String sessionId, String eventId) {}

  private final Map<CacheKey, float[]> vectors;

  /** Guarded by vectors; a removal invalidates fills from searches already in flight. */
  private long cacheGeneration;

  private SemanticSearchSessionRepository(Builder builder) {
    this.delegate = Objects.requireNonNull(builder.delegate, "delegate");
    this.embedder = Objects.requireNonNull(builder.embedder, "embedder");
    if (builder.minSimilarity == null) {
      throw new IllegalStateException(
          "minSimilarity is required: the floor a semantic hit's cosine similarity must reach is"
              + " application-specific, so the application chooses it");
    }
    this.minSimilarity = builder.minSimilarity;
    var bound = builder.cacheSize;
    this.vectors =
        Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
              private static final long serialVersionUID = 1L;

              @Override
              protected boolean removeEldestEntry(Map.Entry<CacheKey, float[]> eldest) {
                return size() > bound;
              }
            });
    // An embedding is derived from a session's words: it leaves with the session (#443 review).
    if (delegate instanceof MemorySessionRepository memory) {
      memory.onRemoved(this::evict);
    }
  }

  /** How many message embeddings are cached now. */
  public int cachedEmbeddings() {
    return vectors.size();
  }

  /** Drops the cached embeddings of a session. */
  private void evict(String sessionId) {
    synchronized (vectors) {
      cacheGeneration++;
      vectors.keySet().removeIf(key -> key.sessionId().equals(sessionId));
    }
  }

  public static Builder builder() {
    return new Builder();
  }

  @Override
  public List<SessionEvent> searchEvents(String sessionId, EventQuery query) {
    if (sessionId == null || sessionId.isEmpty()) {
      throw new IllegalArgumentException("sessionId must not be null or empty");
    }
    Objects.requireNonNull(query, "query");
    final long generation;
    synchronized (vectors) {
      generation = cacheGeneration;
    }
    int limit = query.limit();
    var keyword = new ArrayList<SessionEvent>();
    var others = new ArrayList<SessionEvent>();
    for (var event : delegate.findEvents(sessionId, EventFilter.all())) {
      if (query.matches(event)) {
        keyword.add(event);
      } else if (searchable(event, query)) {
        others.add(event);
      }
    }
    if (keyword.size() >= limit || others.isEmpty()) {
      return query.pageOf(keyword.subList(0, Math.min(limit, keyword.size())));
    }
    var target = embedder.embed(String.join(" ", query.keywords()));
    record Hit(SessionEvent event, int position, double similarity) {}
    var hits = new ArrayList<Hit>();
    for (int i = 0; i < others.size(); i++) {
      var event = others.get(i);
      var similarity = cosine(target, vectorOf(sessionId, event, generation));
      if (similarity >= minSimilarity) {
        hits.add(new Hit(event, i, similarity));
      }
    }
    hits.sort(
        Comparator.comparingDouble(Hit::similarity).reversed().thenComparingInt(Hit::position));
    var matches = new ArrayList<SessionEvent>(keyword);
    for (var hit : hits) {
      if (matches.size() == limit) {
        break;
      }
      matches.add(hit.event());
    }
    return query.pageOf(matches);
  }

  /** What {@link EventQuery#matches} requires of an event, its keywords aside. */
  private static boolean searchable(SessionEvent event, EventQuery query) {
    if (!EventType.MESSAGE.equals(event.getType()) || !event.hasMessage() || event.isSynthetic()) {
      return false;
    }
    if (query.messageTypes() != null && !query.messageTypes().contains(event.getMessageType())) {
      return false;
    }
    Instant since = query.since();
    if (since != null && event.getTimestamp().isBefore(since)) {
      return false;
    }
    var text = event.getMessage().getText();
    return text != null && !text.isBlank();
  }

  private float[] vectorOf(String sessionId, SessionEvent event, long generation) {
    var key = new CacheKey(sessionId, event.getId());
    synchronized (vectors) {
      if (generation == cacheGeneration) {
        var cached = vectors.get(key);
        if (cached != null) {
          return cached;
        }
      }
    }
    var vector = embedder.embed(event.getMessage().getText());
    synchronized (vectors) {
      if (generation == cacheGeneration) {
        vectors.put(key, vector);
      }
    }
    // Fallback for delegates without removal callbacks. Existence alone does not protect an
    // erased-and-recreated ID; the generation fence handles removals we observe (#755).
    if (delegate.findById(sessionId) == null) {
      evict(sessionId);
    }
    return vector;
  }

  /** The cosine similarity; 0 when either vector has no length, so it relates to nothing. */
  static double cosine(float[] a, float[] b) {
    if (a.length != b.length) {
      throw new IllegalStateException(
          "the embedder answered vectors of " + a.length + " and " + b.length + " dimensions");
    }
    double dot = 0;
    double na = 0;
    double nb = 0;
    for (int i = 0; i < a.length; i++) {
      dot += (double) a[i] * b[i];
      na += (double) a[i] * a[i];
      nb += (double) b[i] * b[i];
    }
    return na == 0 || nb == 0 ? 0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
  }

  // ---------------------------------------------------------------- the delegate's own

  @Override
  public Session save(Session session) {
    return delegate.save(session);
  }

  @Override
  public boolean saveIfAbsent(Session session) {
    return delegate.saveIfAbsent(session);
  }

  @Override
  public Session findById(String sessionId) {
    return delegate.findById(sessionId);
  }

  @Override
  public List<Session> findByMetadata(String name, String value) {
    return delegate.findByMetadata(name, value);
  }

  @Override
  public void delete(String sessionId) {
    delegate.delete(sessionId);
    evict(sessionId);
  }

  @Override
  public int deleteExpiredSessions(Instant before) {
    var deleted = delegate.deleteExpiredSessions(before);
    if (deleted > 0 && !(delegate instanceof MemorySessionRepository)) {
      // The delegate reports only a count. A now-present ID may already have been recreated,
      // so querying existence cannot identify which old embeddings must leave (#755).
      synchronized (vectors) {
        cacheGeneration++;
        vectors.clear();
      }
    }
    return deleted;
  }

  @Override
  public void appendEvent(SessionEvent event) {
    delegate.appendEvent(event);
  }

  @Override
  public boolean appendEvents(String sessionId, List<SessionEvent> events, long expectedVersion) {
    return delegate.appendEvents(sessionId, events, expectedVersion);
  }

  @Override
  public long getEventVersion(String sessionId) {
    return delegate.getEventVersion(sessionId);
  }

  @Override
  public List<SessionEvent> findEvents(String sessionId, EventFilter filter) {
    return delegate.findEvents(sessionId, filter);
  }

  /** Assembly; the delegate, the embedder and the similarity floor are required. */
  public static final class Builder {
    private SessionRepository delegate;
    private Embedder embedder;
    private Double minSimilarity;
    private int cacheSize = 10_000;

    private Builder() {}

    /** The repository every method but search is, and whose log search reads. */
    public Builder delegate(SessionRepository delegate) {
      this.delegate = delegate;
      return this;
    }

    /** The embedder of the keywords and the messages; memory's own, in a Spring application. */
    public Builder embedder(Embedder embedder) {
      this.embedder = embedder;
      return this;
    }

    /**
     * The cosine similarity, in [-1, 1], a message's embedding must reach to be a semantic hit.
     * Required: no value has been measured.
     */
    public Builder minSimilarity(double minSimilarity) {
      if (!(minSimilarity >= -1 && minSimilarity <= 1)) {
        throw new IllegalArgumentException("minSimilarity must be in [-1, 1]: " + minSimilarity);
      }
      this.minSimilarity = minSimilarity;
      return this;
    }

    /** How many message embeddings are kept; 10,000 unless given. */
    public Builder cacheSize(int cacheSize) {
      if (cacheSize < 0) {
        throw new IllegalArgumentException("cacheSize must not be negative: " + cacheSize);
      }
      this.cacheSize = cacheSize;
      return this;
    }

    public SemanticSearchSessionRepository build() {
      return new SemanticSearchSessionRepository(this);
    }
  }
}
