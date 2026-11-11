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
package com.integrallis.memory.server.structured;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.codec.StructuredCodec;
import com.integrallis.memory.facade.StructuredMemorySession;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** One process owns the fsynced structured journal; legacy storage cannot access this namespace. */
public final class StructuredSessions implements AutoCloseable {
  private final FileChannel lockChannel;
  private final FileLock lease;
  private final FileDocumentStore documents;

  /** The structured log, for the tests of its purge in this package. */
  FileDocumentStore documents() {
    return documents;
  }

  /** The epoch each segment is erased up to in structured.log, for the restore guard (#317). */
  private final com.integrallis.memory.server.ErasureWatermarks watermarks;

  private final Map<String, Object> policies;
  private final Embedder embedder;
  private final Map<MemoryScope, StructuredMemorySession> sessions = new ConcurrentHashMap<>();
  private volatile boolean failed;

  public StructuredSessions(StructuredServerSettings settings, Embedder embedder)
      throws IOException {
    this.policies = settings.policies();
    this.embedder = embedder;
    Path directory = Path.of(settings.dataDirectory());
    Files.createDirectories(directory);
    lockChannel =
        FileChannel.open(
            directory.resolve("structured.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE);
    FileLock acquired = null;
    FileDocumentStore opened = null;
    try {
      acquired = lockChannel.tryLock();
      if (acquired == null)
        throw new IllegalStateException("Another process owns the structured journal");
      opened = FileDocumentStore.strict(directory.resolve("structured.log"));
      opened.syncEveryWrite(true);
      String policy = StructuredCodec.encode(policies);
      opened.putIfAbsent("structured-server-policy", policy);
      if (!opened.get("structured-server-policy").orElseThrow().equals(policy))
        throw new IllegalStateException("Structured journal policy changed");
    } catch (RuntimeException | IOException error) {
      if (opened != null) opened.close();
      if (acquired != null) acquired.close();
      lockChannel.close();
      throw error;
    }
    lease = acquired;
    documents = opened;
    watermarks =
        new com.integrallis.memory.server.ErasureWatermarks(
            directory.resolve("structured-erasures.log"));
  }

  public synchronized StructuredMemorySession session(
      Principal principal, String tenant, String subject) {
    if (!principal.tenantId().equals(tenant) || !principal.canActFor(subject))
      throw new SecurityException("Principal cannot access this tenant/subject history");
    if (failed)
      throw new IllegalStateException(
          "Structured storage requires operator inspection and restart");
    return sessions.computeIfAbsent(
        MemoryScope.of(tenant, subject),
        scope -> new StructuredMemorySession(scope, policies, documents, embedder));
  }

  /**
   * Erases one tenant/subject (#309), as segment erasure does: the open session, if any, is fenced
   * and dropped, the segment's policy snapshot and operations are deleted, and the journal file is
   * rewritten without them, so their bytes leave the disk rather than staying in the log behind a
   * deletion record. Serialized with {@link #session}, so no session is opened over the segment
   * while it is erased.
   *
   * @return the number of journal entries deleted
   */
  public synchronized int erase(MemoryScope scope) {
    if (failed)
      throw new IllegalStateException(
          "Structured storage requires operator inspection and restart");
    var segment = scope.segment();
    var open = sessions.remove(segment);
    try {
      var deleted = open != null ? open.erase() : StructuredMemorySession.erase(documents, segment);
      // The deletions hide the subject at once; their bytes leave structured.log in the erasure
      // purge pass (#317), which calls purge().
      return deleted;
    } catch (RuntimeException error) {
      storageFailure();
      throw error;
    }
  }

  /**
   * Rewrites {@code structured.log} without what erasures deleted from it (#317): a step of the
   * erasure purge pass, so many erasures cost one rewrite.
   *
   * <p>Not under this object's monitor, so session lookups and appends go on during the rewrite;
   * the log's copy-on-write compaction takes its own lock only to snapshot and to swap. A failed
   * compaction leaves the previous log intact, so it is reported to the purge pass, which retries
   * with backoff, and does not mark the storage failed: an append failure means the log's state is
   * unknown, a compaction failure does not.
   */
  public void purge() {
    if (failed)
      throw new IllegalStateException(
          "Structured storage requires operator inspection and restart");
    documents.compact();
  }

  /**
   * Erases one tenant/subject as {@link #erase(MemoryScope)} does and records that it is erased up
   * to {@code epoch}, the erasure epoch the erasure opened (#317), for the restore guard.
   *
   * @return the number of journal entries deleted
   */
  public synchronized int erase(MemoryScope scope, long epoch) {
    var deleted = erase(scope);
    watermarks.raise(scope, epoch);
    return deleted;
  }

  /**
   * The restore guard (#317): when this store's watermark for the segment is below {@code epoch},
   * structured.log was restored from before that erasure, so everything it holds for the segment
   * predates it; it is erased again and the watermark raised.
   *
   * @return the number of journal entries erased again; 0 when the store was not rolled back
   */
  public synchronized int eraseRestored(MemoryScope scope, long epoch) {
    if (watermarks.of(scope) >= epoch) return 0;
    return erase(scope, epoch);
  }

  /** A failed append can be committed or partially written; subsequent service must not guess. */
  public void storageFailure() {
    failed = true;
  }

  @Override
  public void close() throws IOException {
    failed = true;
    watermarks.close();
    try {
      documents.close();
    } finally {
      try {
        lease.close();
      } finally {
        lockChannel.close();
      }
    }
  }
}
