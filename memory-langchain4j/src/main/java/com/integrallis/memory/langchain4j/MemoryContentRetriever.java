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
package com.integrallis.memory.langchain4j;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.security.SecuredMemoryStore;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;

/**
 * LangChain4j's {@link ContentRetriever} over secured recall — long-term memory as a RAG source.
 *
 * <p>An {@code AiServices} application wires this like any other retriever and its answers become
 * memory-grounded. What arrives is not a document chunk but a memory: each content segment carries
 * the memory's id, type and recorded time as metadata, so an application can show its work ("you
 * told me this in March") rather than quoting an anonymous passage.
 *
 * <p>Retrieval runs as a {@link Principal} through the secured store, so a retriever is another
 * caller under the same access rules. A denial returns nothing rather than failing the call: the
 * model answers without those memories, which is the behaviour a conversation can survive.
 *
 * <p>Like the Spring AI advisor, this reads and never writes. Deciding what a conversation was
 * worth remembering belongs to admission — extraction, deduplication, contradiction detection — not
 * to a retriever's side effect.
 *
 * <p>LangChain4j 1.20.0 added {@code retrieveAsync}, whose default fails; its {@code
 * DefaultRetrievalAugmentor} then either offloads {@code retrieve} (only when built with {@code
 * offloadBlocking(true)}) or fails the asynchronous AI Service call. This retriever answers it by
 * running {@link #retrieve(Query)} on an explicit executor — one virtual thread per call unless the
 * builder is given another — so the asynchronous path works without that flag. The method carries
 * no {@code @Override} so the class still compiles against the 1.17.2 baseline line.
 */
public final class MemoryContentRetriever implements ContentRetriever {

  private final SecuredMemoryStore store;
  private final Function<Query, Principal> principals;
  private final Function<Query, MemoryScope> scopes;
  private final Function<String, float[]> embed;
  private final int limit;
  private final Clock clock;
  private final Executor executor;

  private MemoryContentRetriever(Builder builder) {
    this.store = Objects.requireNonNull(builder.store, "store");
    this.principals = Objects.requireNonNull(builder.principals, "principals");
    this.scopes = Objects.requireNonNull(builder.scopes, "scopes");
    this.embed = Objects.requireNonNull(builder.embed, "embed");
    this.limit = builder.limit;
    this.clock = builder.clock;
    this.executor = builder.executor;
  }

  public static Builder builder() {
    return new Builder();
  }

  @Override
  public List<Content> retrieve(Query query) {
    Objects.requireNonNull(query, "query");
    var text = query.text();
    if (text == null || text.isBlank()) {
      return List.of();
    }
    List<com.integrallis.memory.api.model.MemoryRecord> recalled;
    try {
      recalled =
          store.recall(
              principals.apply(query),
              scopes.apply(query),
              text,
              embed.apply(text),
              limit,
              MemoryFilter.any(),
              clock.instant());
    } catch (SecuredMemoryStore.AccessDeniedException denied) {
      return List.of();
    }
    var contents = new ArrayList<Content>(recalled.size());
    for (var memory : recalled) {
      // The metadata is the point: a memory that can say when it was recorded and what type it is
      // lets an application attribute its answer instead of quoting an anonymous passage.
      // How the value came about (#59): attested (a computation produced it) or asserted, with the
      // computation named when there is one, so an application can tell a figure from an opinion.
      var metadata = new java.util.HashMap<String, Object>();
      metadata.put("memoryId", memory.id());
      metadata.put("memoryType", memory.typeId());
      metadata.put("recordedAt", memory.validity().recordedAt().toString());
      metadata.put(
          "provenance",
          com.integrallis.memory.api.provenance.ProvenanceKind.of(memory.metadata()).declared());
      com.integrallis.memory.api.provenance.Attestation.of(memory.metadata())
          .filter(a -> !a.computation().isEmpty())
          .ifPresent(a -> metadata.put("computation", a.computation()));
      // #520: recall's current-version marks, as metadata and beside the text as the packed
      // context renders them. A current record recall appended for a historical one comes after
      // the ranked results and is not counted against the limit.
      for (var key : com.integrallis.memory.api.provenance.EngineProvenance.RECALL_MARKS) {
        var value = memory.metadata().get(key);
        if (value != null) {
          metadata.put(key, value);
        }
      }
      var segment =
          TextSegment.from(
              memory.content()
                  + com.integrallis.memory.core.packing.ContextAssembler.currentVersionNote(memory),
              dev.langchain4j.data.document.Metadata.from(metadata));
      contents.add(Content.from(segment));
    }
    return List.copyOf(contents);
  }

  /** {@link #retrieve(Query)} on this retriever's executor (LangChain4j 1.20.0 async seam). */
  public CompletableFuture<List<Content>> retrieveAsync(Query query) {
    return CompletableFuture.supplyAsync(() -> retrieve(query), executor);
  }

  /** Assembly; store, principal mapping, scope mapping and an embedder are required. */
  public static final class Builder {
    private SecuredMemoryStore store;
    private Function<Query, Principal> principals;
    private Function<Query, MemoryScope> scopes;
    private Function<String, float[]> embed;
    private int limit = 5;
    private Clock clock = Clock.systemUTC();
    private Executor executor = VirtualThreads.EXECUTOR;

    public Builder store(SecuredMemoryStore store) {
      this.store = store;
      return this;
    }

    public Builder principals(Function<Query, Principal> principals) {
      this.principals = principals;
      return this;
    }

    public Builder scopes(Function<Query, MemoryScope> scopes) {
      this.scopes = scopes;
      return this;
    }

    /** Fixed caller and segment — for single-user applications and demos. */
    public Builder actingAs(Principal principal, MemoryScope scope) {
      this.principals = query -> principal;
      this.scopes = query -> scope;
      return this;
    }

    public Builder embedder(Embedder embedder) {
      this.embed = embedder::embed;
      return this;
    }

    public Builder limit(int limit) {
      if (limit < 1) {
        throw new IllegalArgumentException("limit must be positive: " + limit);
      }
      this.limit = limit;
      return this;
    }

    public Builder clock(Clock clock) {
      this.clock = Objects.requireNonNull(clock, "clock");
      return this;
    }

    /**
     * Where {@code retrieveAsync} runs the blocking recall; one virtual thread per call if unset.
     */
    public Builder executor(Executor executor) {
      this.executor = Objects.requireNonNull(executor, "executor");
      return this;
    }

    public MemoryContentRetriever build() {
      return new MemoryContentRetriever(this);
    }
  }
}
