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

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.facade.ErasurePurge;
import com.integrallis.memory.facade.Memory;
import java.util.Objects;

/**
 * Makes every erasure of a memory reach its Spring AI session log (#445 review), registered on the
 * memory's builder so that it is in place before the build resumes erasures:
 *
 * <ul>
 *   <li>an erasure step ({@link Memory.Builder#erasureStep}): every erasure of a segment, through
 *       any surface, deletes this repository's sessions that belong to it and were stamped below
 *       the erasure's epoch, the memory's own clock-free count of its erasures ({@link
 *       MemorySessionRepository#eraseSegment}), and compacts the store at once; the step is also
 *       the store's restore guard, so a purge pass, a roll-forward of an erasure whose step failed,
 *       and an erasure resumed on build re-run it, and a session the principal opened after the
 *       erasure is never touched;
 *   <li>a purge step ({@link Memory.Builder#purgeStep}): every pass compacts the session store
 *       ({@link MemorySessionRepository#compactStore}), and the pass certifies nothing {@code
 *       PURGED} unless that succeeded.
 * </ul>
 *
 * A failed step or compaction therefore leaves the erasure uncertified until a pass succeeds. The
 * auto-configuration registers it on the {@code Memory} bean's builder; an application that builds
 * its own {@code Memory} calls {@link #register}.
 */
public final class SessionErasure {

  private SessionErasure() {}

  /**
   * The turns working memory holds in {@code scope}'s transcript. A turn folded into a summary is
   * not among them, so its event is erased with the rest of the author's log, never kept.
   */
  private static java.util.Set<String> heldTurns(Memory memory, MemoryScope scope) {
    var held = new java.util.HashSet<String>();
    memory
        .session(scope)
        .ifPresent(session -> session.messages().forEach(turn -> held.add(turn.turnId())));
    return held;
  }

  /**
   * Registers the erasure and purge steps for {@code repository} on {@code builder}.
   *
   * @param defaultSubject the subject a session that names no principal belongs to
   * @return the builder
   */
  public static Memory.Builder register(
      Memory.Builder builder, MemorySessionRepository repository, String defaultSubject) {
    Objects.requireNonNull(builder, "builder");
    Objects.requireNonNull(repository, "repository");
    Objects.requireNonNull(defaultSubject, "defaultSubject");
    // The memory this builder builds, known once it is built: its erasures are the ones this
    // repository serves (one repository, one memory, fifth review).
    var built = new java.util.concurrent.atomic.AtomicReference<Memory>();
    return builder
        // Stamped by epoch from the memory, never by a clock (fourth review).
        .onBuilt(
            memory -> {
              built.set(memory);
              repository.attach(memory, memory.engine()::erasureEpoch, defaultSubject);
              // Before any erasure runs (#871): the turns' tool-call ids are turn data author
              // erasure reads, whether or not this process has captured a turn yet.
              WorkingMemoryTurns.register(memory.sessions());
              // A session's log writes take its working-memory lock (#871), so an author erasure,
              // holding its segment's exclusion, sees none begin or end inside it.
              repository.serializeWith((scope, body) -> memory.sessions().serialized(scope, body));
            })
        .erasureStep(
            new ErasurePurge.RestoreGuard() {
              @Override
              public int eraseRestored(ErasureCertificate certificate) {
                if (certificate.selection().isPresent()) {
                  return repository.eraseSelected(
                      certificate, defaultSubject, scope -> heldTurns(built.get(), scope));
                }
                return repository.eraseSegment(
                    certificate.segment(),
                    defaultSubject,
                    certificate.erasedAt(),
                    certificate.segmentEpoch(),
                    built.get());
              }

              @Override
              public boolean supportsRecordErasure() {
                return true;
              }

              @Override
              public void freezeRecordErasure(ErasureCertificate frozen) {
                repository.freezeSelected(frozen);
              }

              @Override
              public void requireRecordErasure(
                  MemoryScope scope, ErasureCertificate.Selection selection) {
                repository.requireRecordErasure(scope, selection.author(), defaultSubject);
              }
            })
        .purgeStep(
            "spring-ai-session log (tenant " + repository.tenant() + ")", repository::compactStore);
  }
}
