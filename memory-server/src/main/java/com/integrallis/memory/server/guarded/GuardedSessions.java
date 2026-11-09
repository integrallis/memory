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
package com.integrallis.memory.server.guarded;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.GuardedJournal;
import com.integrallis.memory.facade.GuardedMemorySession;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** One process owns the fsynced guarded journal; its typed header rejects legacy openers. */
public final class GuardedSessions implements AutoCloseable {
  private final FileChannel lockChannel;
  private final FileLock lease;
  private final FileDocumentStore documents;
  private final GuardedJournal journal;
  private final Embedder embedder;
  private final Map<MemoryScope, GuardedMemorySession> sessions = new ConcurrentHashMap<>();
  private volatile boolean failed;

  public GuardedSessions(GuardedServerSettings settings, Embedder embedder) throws IOException {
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
    GuardedJournal guarded = null;
    try {
      acquired = lockChannel.tryLock();
      if (acquired == null)
        throw new IllegalStateException("Another process owns the structured journal");
      opened = FileDocumentStore.strict(directory.resolve("structured.log"));
      opened.syncEveryWrite(true);
      guarded = new GuardedJournal(opened, settings.policies(), settings.contract());
    } catch (RuntimeException | IOException error) {
      try {
        if (opened != null) opened.close();
      } finally {
        try {
          if (acquired != null) acquired.close();
        } finally {
          lockChannel.close();
        }
      }
      throw error;
    }
    lease = acquired;
    documents = opened;
    journal = guarded;
  }

  public synchronized GuardedMemorySession session(
      Principal principal, String tenant, String subject) {
    if (!principal.tenantId().equals(tenant) || !principal.canActFor(subject))
      throw new SecurityException("Principal cannot access this tenant/subject history");
    if (failed)
      throw new IllegalStateException(
          "Structured storage requires operator inspection and restart");
    return sessions.computeIfAbsent(
        MemoryScope.of(tenant, subject),
        scope -> new GuardedMemorySession(scope, journal, embedder));
  }

  /**
   * Erases one tenant/subject (#309), as segment erasure does: the open session, if any, is fenced
   * and dropped, the scope's header and operations are deleted from the journal, and the journal
   * file is rewritten without them, so their bytes leave the disk rather than staying in the log
   * behind a deletion record. Serialized with {@link #session}, so no session is opened over the
   * scope while it is erased.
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
      var deleted = open != null ? open.erase() : journal.erase(segment);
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
   * erasure purge pass, so many erasures cost one rewrite. Crash-safe ({@code
   * FileDocumentStore.compact}).
   */
  public synchronized void purge() {
    if (failed)
      throw new IllegalStateException(
          "Structured storage requires operator inspection and restart");
    try {
      documents.compact();
    } catch (RuntimeException error) {
      storageFailure();
      throw error;
    }
  }

  /** A failed append can be committed or partially written; subsequent service must not guess. */
  public void storageFailure() {
    failed = true;
    journal.storageFailure();
  }

  @Override
  public void close() throws IOException {
    storageFailure();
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
