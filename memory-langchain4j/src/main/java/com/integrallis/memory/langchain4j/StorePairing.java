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
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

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
 * store gives it to the running invocation on that session whose question it is ({@link #claim}).
 * On the outcome the listener takes the turn back ({@link #settle}).
 *
 * <p><b>Whose question a turn is.</b> LangChain4j may store the question with text added after it:
 * retrieval augmentation through {@code DefaultContentInjector}'s template, which is the question,
 * a blank line and "Answer using the following information:" (1.6.0 {@code
 * DefaultContentInjector.java:48-53}, 1.17.2 {@code :47-52}, 1.23.0 {@code :47-51}; 1.6.0 always
 * stores that message, later lines with {@code storeRetrievedContentInChatMemory}), and output
 * format instructions, which start with a line break ({@code "\nYou must"}, 1.6.0 {@code
 * ServiceOutputParser.java:106}). So a turn is a question's when its text is the question or begins
 * with it followed by a line break. The longest such question owns it, never merely the oldest:
 * "book" does not own "Shall we book it for Friday?" augmented. Only when no question begins the
 * text does one contained in it count, again the longest. Equally good owners that asked the
 * identical text (two running invocations asking the same thing) get the turns first in, first out,
 * by when they were announced: the words are the same either way, and an unclaimed turn would leave
 * a failed question unmarked. Equally good owners with different texts (two contained questions of
 * the same length) get nothing, rather than a guess, and the store warns. A question with no text
 * (an image-only message) owns a turn no texted question does, when it is the only one.
 *
 * <p><b>Bounded.</b> An invocation whose outcome LangChain4j never reports (a stream started with
 * {@code ignoreErrors()} below 1.23.0) would otherwise stay here for good. At most {@code
 * perSession} invocations are kept per session ({@link #PER_SESSION} by default), and {@code total}
 * in all ({@link #TOTAL}); announcing one more forgets one, an invocation nothing has been heard of
 * for {@link #STALE} first, else the oldest. Settling only on the next invocation of a conversation
 * would bound it tighter, but would forget one still running beside it, whose failure could then
 * not be marked. Forgetting an invocation that was not stale is counted ({@link #forgotten()}) and
 * reported to the store, which warns; its failure is not marked, and nothing is written in its
 * place.
 */
final class StorePairing {

  /** How many unsettled invocations one session keeps by default. */
  static final int PER_SESSION = 16;

  /** How many unsettled invocations are kept in all by default. */
  static final int TOTAL = 4096;

  /** How long without an event an invocation is taken for one that will never report. */
  static final Duration STALE = Duration.ofMinutes(10);

  /** Called when an invocation that was not stale is forgotten. */
  @FunctionalInterface
  interface Forgetting {
    void forgot(int perSession, int total);
  }

  /** What {@link #claim} did. */
  enum Claim {
    /** The turn was given to the invocation whose question it is. */
    CLAIMED,
    /** No announced invocation asked it. */
    NONE,
    /** Two invocations with different questions could own it equally; it went to neither. */
    AMBIGUOUS
  }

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
    long heard;

    Pending(MemoryScope scope, String question, long heard) {
      this.scope = scope;
      this.question = question;
      this.heard = heard;
    }
  }

  private final int perSession;
  private final int total;
  private final LongSupplier ticker;
  private final Forgetting forgetting;

  /** Unsettled invocations, oldest first. Guarded by {@code this}. */
  private final LinkedHashMap<UUID, Pending> pending = new LinkedHashMap<>();

  /** Guarded by {@code this}. */
  private long forgotten;

  StorePairing() {
    this(PER_SESSION, TOTAL, System::nanoTime, (perSession, total) -> {});
  }

  StorePairing(int perSession, int total, LongSupplier ticker) {
    this(perSession, total, ticker, (p, t) -> {});
  }

  StorePairing(int perSession, int total, LongSupplier ticker, Forgetting forgetting) {
    if (perSession < 1 || total < 1) {
      throw new IllegalArgumentException("bounds must be positive");
    }
    this.perSession = perSession;
    this.total = total;
    this.ticker = ticker;
    this.forgetting = forgetting;
  }

  /** A paired listener saw this invocation start on this session, asking {@code question}. */
  void expect(MemoryScope scope, UUID invocation, String question) {
    var forgot = 0;
    synchronized (this) {
      var now = ticker.getAsLong();
      pending.put(invocation, new Pending(scope, question, now));
      var inSession = new ArrayList<UUID>();
      for (Map.Entry<UUID, Pending> entry : pending.entrySet()) {
        if (entry.getValue().scope.equals(scope)) {
          inSession.add(entry.getKey());
        }
      }
      while (inSession.size() > perSession) {
        forgot += forgetOne(inSession, now);
      }
      while (pending.size() > total) {
        forgot += forgetOne(new ArrayList<>(pending.keySet()), now);
      }
      forgotten += forgot;
    }
    if (forgot > 0) {
      forgetting.forgot(perSession, total);
    }
  }

  /**
   * Forgets one of {@code candidates} (oldest first): the oldest stale one, else the oldest.
   * Answers 1 when the one forgotten was not stale, a running invocation as far as is known.
   */
  private int forgetOne(List<UUID> candidates, long now) {
    var victim = candidates.getFirst();
    for (var id : candidates) {
      if (now - pending.get(id).heard > STALE.toNanos()) {
        victim = id;
        break;
      }
    }
    var running = now - pending.get(victim).heard <= STALE.toNanos();
    pending.remove(victim);
    candidates.remove(victim);
    return running ? 1 : 0;
  }

  /** Whether an announced, unclaimed invocation on this session asked {@code text}. */
  synchronized boolean awaits(MemoryScope scope, String text) {
    return !owners(scope, text).isEmpty();
  }

  /** The store saved a new trailing user turn on this session: gives it to its question's owner. */
  synchronized Claim claim(MemoryScope scope, MemoryMessage turn) {
    var owners = owners(scope, turn.content());
    if (owners.isEmpty()) {
      return Claim.NONE;
    }
    if (owners.size() > 1) {
      return Claim.AMBIGUOUS;
    }
    var owner = owners.getFirst();
    owner.turn = turn;
    owner.heard = ticker.getAsLong();
    return Claim.CLAIMED;
  }

  /**
   * The unclaimed invocations on this session that equally best own {@code text}: one, several
   * (ambiguous), or none.
   */
  private List<Pending> owners(MemoryScope scope, String text) {
    var begins = new ArrayList<Pending>();
    var contains = new ArrayList<Pending>();
    var untexted = new ArrayList<Pending>();
    for (var candidate : pending.values()) {
      if (candidate.turn != null || !candidate.scope.equals(scope)) {
        continue;
      }
      var question = candidate.question;
      if (question == null) {
        untexted.add(candidate);
      } else if (beginsWith(text, question)) {
        begins.add(candidate);
      } else if (text.contains(question)) {
        contains.add(candidate);
      }
    }
    if (!begins.isEmpty()) {
      return firstOfIdentical(longest(begins));
    }
    if (!contains.isEmpty()) {
      return firstOfIdentical(longest(contains));
    }
    return untexted;
  }

  /**
   * Equally good owners that all asked the identical text: the first announced, so turns are given
   * out first in, first out. The words are the same whichever invocation a turn goes to, so this
   * cannot put the wrong question in the transcript, and leaving the turn unclaimed would leave a
   * failed question unmarked. Owners with different texts stay ambiguous.
   */
  private static List<Pending> firstOfIdentical(List<Pending> owners) {
    var question = owners.getFirst().question;
    for (var owner : owners) {
      if (!owner.question.equals(question)) {
        return owners;
      }
    }
    return List.of(owners.getFirst());
  }

  /** The text is the question, or the question followed by a line break and what was added. */
  private static boolean beginsWith(String text, String question) {
    return text.startsWith(question)
        && (text.length() == question.length() || text.charAt(question.length()) == '\n');
  }

  private static List<Pending> longest(List<Pending> candidates) {
    var length = 0;
    for (var candidate : candidates) {
      length = Math.max(length, candidate.question.length());
    }
    var best = new ArrayList<Pending>();
    for (var candidate : candidates) {
      if (candidate.question.length() == length) {
        best.add(candidate);
      }
    }
    return best;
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

  /** How many invocations were forgotten by the bounds while not stale. */
  synchronized long forgotten() {
    return forgotten;
  }
}
