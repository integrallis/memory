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

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * What a {@link MemoryChatMemoryStore} and the {@link ConversationCaptureListener}s paired with it
 * share (#349): which invocation's question the store saved as which turn.
 *
 * <p>LangChain4j fires an invocation's started event before its {@code ChatMemory} adds the user's
 * message, on every supported line (1.6.0 {@code DefaultAiServices.java:250} then {@code :311};
 * 1.17.2 {@code :209} then {@code :267}; 1.23.0 {@code :408} then {@code :1026}, and {@code :545}
 * before the asynchronous add at {@code :1176}), and dispatches listeners synchronously. So a
 * paired listener announces the invocation with its question ({@link #expect}, the text of {@code
 * AiServiceStartedEvent.userMessage()}, {@code AiServiceStartedEvent.java:26} on all three lines)
 * before the store saves the window that adds it. When a save adds a new trailing user turn, the
 * store gives it to the running invocation on that session whose question it is ({@link #claim}):
 * the same text, or a text containing it, because LangChain4j may store the question after
 * retrieval augmentation or output-format instructions were added to it (1.6.0 stores that message;
 * later lines store it when {@code storeRetrievedContentInChatMemory} is set). Matching by
 * question, not by arrival order, keeps two invocations on one conversation from taking each
 * other's turn. On the outcome the listener takes the turn back ({@link #settle}).
 *
 * <p><b>Bounded.</b> An invocation whose outcome LangChain4j never reports (a stream started with
 * {@code ignoreErrors()} below 1.23.0) would otherwise stay here for good. At most {@link
 * #PER_SESSION} invocations are kept per session, and {@link #TOTAL} in all; announcing one more
 * forgets the oldest. Settling only on the next invocation of a conversation would bound it
 * tighter, but would also forget an invocation still running beside it, whose failure could then
 * not be marked. A forgotten invocation settles as {@link Settled#forgotten()}: nothing is marked,
 * and nothing is written in its place.
 */
final class StorePairing {

  /** How many unsettled invocations one session keeps. */
  static final int PER_SESSION = 16;

  /** How many unsettled invocations are kept in all. */
  static final int TOTAL = 4096;

  /**
   * An invocation on its outcome: whether it was still known here, the question it announced, and
   * the turn the store saved for it, if any.
   */
  record Settled(boolean known, MemoryScope scope, String question, MemoryMessage turn) {
    static Settled forgotten() {
      return new Settled(false, null, null, null);
    }

    /** The store saved this invocation's question as {@link #turn()}. */
    boolean claimed() {
      return turn != null;
    }
  }

  private static final class Pending {
    final MemoryScope scope;
    final String question;
    MemoryMessage turn;

    Pending(MemoryScope scope, String question) {
      this.scope = scope;
      this.question = question;
    }
  }

  /** Unsettled invocations, oldest first. Guarded by {@code this}. */
  private final LinkedHashMap<UUID, Pending> pending = new LinkedHashMap<>();

  /** A paired listener saw this invocation start on this session, asking {@code question}. */
  synchronized void expect(MemoryScope scope, UUID invocation, String question) {
    pending.put(invocation, new Pending(scope, question));
    var inSession = new ArrayList<UUID>();
    for (Map.Entry<UUID, Pending> entry : pending.entrySet()) {
      if (entry.getValue().scope.equals(scope)) {
        inSession.add(entry.getKey());
      }
    }
    for (var i = 0; i < inSession.size() - PER_SESSION; i++) {
      pending.remove(inSession.get(i));
    }
    var oldest = pending.keySet().iterator();
    while (pending.size() > TOTAL) {
      oldest.next();
      oldest.remove();
    }
  }

  /**
   * The store saved a new trailing user turn on this session: it belongs to the oldest unclaimed
   * invocation there whose question it is, the same text first, then a text containing it, then a
   * question that had no text (an image-only message). False when no paired listener announced one.
   */
  synchronized boolean claim(MemoryScope scope, MemoryMessage turn) {
    Pending contained = null;
    Pending untexted = null;
    for (var candidate : pending.values()) {
      if (candidate.turn != null || !candidate.scope.equals(scope)) {
        continue;
      }
      if (candidate.question == null) {
        untexted = untexted == null ? candidate : untexted;
      } else if (turn.content().equals(candidate.question)) {
        candidate.turn = turn;
        return true;
      } else if (contained == null && turn.content().contains(candidate.question)) {
        contained = candidate;
      }
    }
    var owner = contained != null ? contained : untexted;
    if (owner == null) {
      return false;
    }
    owner.turn = turn;
    return true;
  }

  /** The invocation ended: forgets it, and answers with what the store saved for it. */
  synchronized Settled settle(UUID invocation) {
    var entry = pending.remove(invocation);
    return entry == null
        ? Settled.forgotten()
        : new Settled(true, entry.scope, entry.question, entry.turn);
  }

  /** How many invocations are unsettled. */
  synchronized int outstanding() {
    return pending.size();
  }
}
