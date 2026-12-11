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

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.WorkingMemorySessions;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.guardrail.OutputGuardrail;
import dev.langchain4j.guardrail.OutputGuardrailResult;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.observability.api.event.AiServiceStartedEvent;
import dev.langchain4j.observability.api.listener.AiServiceListener;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Randomized concurrency stress of the core invariant (#364 review, round 10). Several threads run
 * invocations (success, failure, guardrail reprompt, guardrail fatal, hung stream, lost), app
 * clear() and adds, extraction passes, promotions, sweeps with staleness-clock jumps, and revivals,
 * over one or two providers on shared sessions.
 */
class InvocationLifecycleStressTest {

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  interface Streamer {
    TokenStream chat(
        @MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  static final AtomicLong COUNTER = new AtomicLong();
  static final ThreadLocal<String> INPUT = new ThreadLocal<>();
  static final ThreadLocal<Integer> REQUESTS = ThreadLocal.withInitial(() -> 0);

  static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  /**
   * Answers by the calling invocation: FAIL throws, LOST throws an Error, BAD/FATAL answer badly.
   */
  static final class Model implements ChatModel {
    @Override
    public ChatResponse doChat(ChatRequest request) {
      var last = INPUT.get();
      int requestNumber = REQUESTS.get();
      REQUESTS.set(requestNumber + 1);
      if (requestNumber > 0 && last.startsWith("BAD-")) {
        last = "Try again";
      }
      if (last.startsWith("FAIL-")) {
        throw new IllegalStateException("model down");
      }
      if (last.startsWith("LOST-")) {
        throw new StackOverflowError("lost");
      }
      String text;
      if (last.startsWith("BAD-")) {
        text = "REJECTED answer-" + COUNTER.incrementAndGet();
      } else if (last.startsWith("FATAL-")) {
        text = "REJECTED-FATAL answer-" + COUNTER.incrementAndGet();
      } else if (last.startsWith("Try again")) {
        text = "polite-" + COUNTER.incrementAndGet();
      } else {
        text = "answer-" + COUNTER.incrementAndGet();
      }
      return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
    }
  }

  public static final class Judge implements OutputGuardrail {
    @Override
    public OutputGuardrailResult validate(AiMessage message) {
      var text = message.text() == null ? "" : message.text();
      if (text.contains("REJECTED-FATAL")) {
        return fatal("bad");
      }
      if (text.contains("REJECTED")) {
        return reprompt("bad", "Try again, politely.");
      }
      return success();
    }
  }

  static final StreamingChatModel HUNG =
      new StreamingChatModel() {
        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {}
      };

  static boolean forbidden(String content) {
    return content.contains("REJECTED")
        || content.startsWith("FAIL-")
        || content.startsWith("FATAL-")
        || content.startsWith("HUNG-")
        || content.startsWith("LOST-");
  }

  static boolean unique(String content) {
    return content.matches("^(OK|BAD|APP|answer|polite)-?.*\\d+$")
        || content.startsWith("answer-")
        || content.startsWith("polite-");
  }

  record Cleared(java.util.Set<String> contents, long seq, String conv) {}

  record Offer(String content, long passSeq, String conv) {}

  final class Round {
    final MemoryStore engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(8),
            new Bm25TextIndex(),
            RetrievalSettings.defaults());
    final WorkingMemorySessions sessions =
        new WorkingMemorySessions(new InMemoryDocumentStore(), engine);
    final AtomicLong offset = new AtomicLong();
    final java.util.concurrent.locks.ReentrantReadWriteLock pause =
        new java.util.concurrent.locks.ReentrantReadWriteLock();
    final AtomicLong seq = new AtomicLong();
    final ThreadLocal<Long> passSeq = ThreadLocal.withInitial(() -> 0L);
    final List<String> violations = new CopyOnWriteArrayList<>();
    final java.util.Set<String> successes = ConcurrentHashMap.newKeySet();
    final List<Offer> offers = new CopyOnWriteArrayList<>();
    final List<Cleared> clears = new CopyOnWriteArrayList<>();
    final List<MemoryChatMemoryProvider> providers = new ArrayList<>();
    final List<Assistant> assistants = new ArrayList<>();
    final List<Streamer> streamers = new ArrayList<>();
    final Map<Integer, List<UUID>> ids = new ConcurrentHashMap<>();
    final Map<String, UUID> idOf = new ConcurrentHashMap<>();
    final Map<String, String> offerState = new ConcurrentHashMap<>();
    final List<String> gateMiss = new CopyOnWriteArrayList<>();

    Object registry() {
      try {
        var m = WorkingMemorySessions.class.getDeclaredField("extensions");
        m.setAccessible(true);
        return ((Map<?, ?>) m.get(sessions)).get(SessionProviders.class);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
    }

    boolean indexed(MemoryChatMemoryProvider p, MemoryScope scope) {
      try {
        var f = SessionProviders.class.getDeclaredField("byScope");
        f.setAccessible(true);
        var set = ((Map<?, ?>) f.get(registry())).get(scope);
        return set != null && ((java.util.Set<?>) set).contains(p);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
    }

    final String[] convs = {"acme/jordan/c0", "acme/jordan/c1", "acme/jordan/c2"};

    Round(int providerCount) {
      for (var i = 0; i < providerCount; i++) {
        var p =
            MemoryChatMemoryProvider.builder()
                .sessions(sessions)
                .conversationScoped("acme", "jordan")
                .build();
        p.turns().ticker(() -> System.nanoTime() + offset.get());
        providers.add(p);
        var capture =
            ConversationCaptureListener.builder().chatMemory(p).executor(Runnable::run).build();
        var idList = new CopyOnWriteArrayList<UUID>();
        ids.put(i, idList);
        AiServiceListener<AiServiceStartedEvent> idRecorder =
            new AiServiceListener<>() {
              @Override
              public Class<AiServiceStartedEvent> getEventClass() {
                return AiServiceStartedEvent.class;
              }

              @Override
              public void onEvent(AiServiceStartedEvent event) {
                if (event.invocationContext() != null) {
                  idList.add(event.invocationContext().invocationId());
                  if (event.userMessage() != null) {
                    idOf.put(
                        ChatMessages.textOf(event.userMessage()),
                        event.invocationContext().invocationId());
                  }
                }
              }
            };
        var listeners = new ArrayList<AiServiceListener<?>>(capture.listeners());
        listeners.add(idRecorder);
        assistants.add(
            AiServices.builder(Assistant.class)
                .chatModel(new Model())
                .chatMemoryProvider(p)
                .outputGuardrails(new Judge())
                .registerListeners(listeners)
                .build());
        streamers.add(
            AiServices.builder(Streamer.class)
                .streamingChatModel(HUNG)
                .chatMemoryProvider(p)
                .registerListeners(listeners)
                .build());
      }
      sessions.addExtractionGate(
          new WorkingMemorySessions.ExtractionGate() {
            @Override
            public void beforePass(MemoryScope session) {
              passSeq.set(seq.incrementAndGet());
            }

            @Override
            public boolean eligible(MemoryScope session, MemoryMessage turn) {
              if (forbidden(turn.content())) {
                for (var pp : providers) {
                  if (pp.turns().isPending(session, turn)) {
                    var claimedHere = pp.turns().scopesInUse().contains(session);
                    if (!indexed(pp, session)) {
                      gateMiss.add(
                          (claimedHere ? "R2-SIGNATURE (claimed, unindexed) " : "UNCLAIMED-HELD ")
                              + turn.content());
                    }
                  }
                }
              }
              return true;
            }
          });
    }

    MemoryScope scope(String conv) {
      return providers.getFirst().scopeOf(conv);
    }

    void extract(String conv) {
      sessions.extractAndStage(
          scope(conv),
          (messages, now) -> {
            long start = passSeq.get();
            var out = new ArrayList<ExtractedMemory>();
            for (var m : messages) {
              offers.add(new Offer(m.content(), start, conv));
              if (forbidden(m.content())) {
                var sc = scope(conv);
                var id = idOf.get(m.content());
                var w = sessions.get(sc, Clock.systemUTC().instant()).orElse(null);
                offerState.merge(
                    m.content(),
                    "[pending="
                        + providers.stream().anyMatch(pp -> pp.turns().isPending(sc, m))
                        + " tracked="
                        + (id != null
                            && providers.stream().anyMatch(pp -> pp.turns().scopeOf(id) != null))
                        + " failed="
                        + (w != null
                            && w.messages().stream()
                                .anyMatch(x -> x.isSameTurnAs(m) && x.isFailed()))
                        + " hidden="
                        + (w != null
                            && w.messages().stream()
                                .anyMatch(x -> x.isSameTurnAs(m) && w.isHidden(x)))
                        + " revived="
                        + providers.stream()
                            .mapToLong(MemoryChatMemoryProvider::revivedInvocations)
                            .sum()
                        + " forgotten="
                        + providers.stream()
                            .mapToLong(MemoryChatMemoryProvider::forgottenInvocations)
                            .sum()
                        + "]",
                    String::concat);
              }
              out.add(ExtractedMemory.semantic("fact " + m.content()));
            }
            return out;
          },
          Clock.systemUTC().instant());
    }

    void promote(String conv) {
      sessions.promote(
          scope(conv),
          EMBEDDER,
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          Clock.systemUTC().instant(),
          true,
          com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
          com.integrallis.memory.api.provenance.Trust.REPORTED,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"),
          java.util.Map.of());
    }

    void invoker(long s, int ops) {
      var random = new Random(s);
      for (var i = 0; i < ops; i++) {
        var pi = random.nextInt(providers.size());
        var p = providers.get(pi);
        var conv = convs[random.nextInt(convs.length)];
        var n = COUNTER.incrementAndGet();
        var r = random.nextInt(100);
        REQUESTS.set(0);
        pause.readLock().lock();
        try {
          if (r < 30) {
            INPUT.set("OK-" + n);
            assistants.get(pi).chat(conv, INPUT.get());
            successes.add(INPUT.get());
          } else if (r < 42) {
            INPUT.set("FAIL-" + n);
            assistants.get(pi).chat(conv, INPUT.get());
            successes.add(INPUT.get());
          } else if (r < 54) {
            INPUT.set("BAD-" + n);
            assistants.get(pi).chat(conv, INPUT.get());
            successes.add(INPUT.get());
          } else if (r < 62) {
            INPUT.set("FATAL-" + n);
            assistants.get(pi).chat(conv, INPUT.get());
            successes.add(INPUT.get());
          } else if (r < 66) {
            streamers
                .get(pi)
                .chat(conv, "HUNG-" + n)
                .onPartialResponse(t -> {})
                .onCompleteResponse(x -> {})
                .onError(e -> {})
                .start();
          } else if (r < 70) {
            try {
              INPUT.set("LOST-" + n);
              assistants.get(pi).chat(conv, INPUT.get());
              successes.add(INPUT.get());
            } catch (Throwable lost) {
              // lost outcome on the older lines
            }
            clearAs(p, conv);
          } else if (r < 76) {
            clearAs(p, conv);
          } else if (r < 90) {
            if (random.nextBoolean()) {
              p.get(conv).add(UserMessage.from("APP-" + n));
            } else {
              p.get(conv).add(AiMessage.from("APP-" + n));
            }
          } else {
            var list = ids.get(pi);
            if (!list.isEmpty()) {
              p.revive(list.get(random.nextInt(list.size())));
            }
          }
        } catch (Throwable expected) {
          // failures are part of the mix
        } finally {
          INPUT.remove();
          REQUESTS.remove();
          pause.readLock().unlock();
        }
      }
    }

    void clearAs(MemoryChatMemoryProvider p, String conv) {
      var chat = p.get(conv);
      var snapshot = new java.util.HashSet<String>();
      for (ChatMessage m : chat.messages()) {
        var text = ChatMessages.textOf(m);
        if (text != null && unique(text)) {
          snapshot.add(text);
        }
      }
      chat.clear();
      clears.add(new Cleared(snapshot, seq.incrementAndGet(), conv));
    }

    List<String> run(long s, int threads, int ops) throws Exception {
      var stop = new AtomicBoolean();
      var background = new ArrayList<Thread>();
      for (var e = 0; e < 2; e++) {
        var es = s + 100 + e;
        background.add(
            Thread.ofPlatform()
                .start(
                    () -> {
                      var random = new Random(es);
                      while (!stop.get()) {
                        try {
                          extract(convs[random.nextInt(convs.length)]);
                        } catch (Throwable t) {
                          violations.add("extraction threw " + t);
                        }
                      }
                    }));
      }
      background.add(
          Thread.ofPlatform()
              .start(
                  () -> {
                    var random = new Random(s + 200);
                    while (!stop.get()) {
                      try {
                        promote(convs[random.nextInt(convs.length)]);
                      } catch (Throwable t) {
                        violations.add("promotion threw " + t);
                      }
                    }
                  }));
      // Large clock jumps happen while no invocation is in flight; sweeps still run concurrently.
      background.add(
          Thread.ofPlatform()
              .start(
                  () -> {
                    var random = new Random(s + 400);
                    while (!stop.get()) {
                      try {
                        Thread.sleep(300);
                      } catch (InterruptedException ie) {
                        return;
                      }
                      pause.writeLock().lock();
                      try {
                        offset.addAndGet(
                            java.time.Duration.ofMinutes(60 + random.nextInt(120)).toNanos());
                        Thread.sleep(20); // sweeps and passes run meanwhile
                      } catch (InterruptedException ie) {
                        return;
                      } finally {
                        pause.writeLock().unlock();
                      }
                    }
                  }));
      background.add(
          Thread.ofPlatform()
              .start(
                  () -> {
                    var random = new Random(s + 500);
                    while (!stop.get()) {
                      providers.get(random.nextInt(providers.size())).sweep();
                      try {
                        Thread.sleep(2);
                      } catch (InterruptedException ie) {
                        return;
                      }
                    }
                  }));
      var workers = new ArrayList<Thread>();
      for (var t = 0; t < threads; t++) {
        var ts = s * 31 + t;
        workers.add(Thread.ofPlatform().start(() -> invoker(ts, ops)));
      }
      for (var w : workers) {
        w.join();
      }
      stop.set(true);
      for (var b : background) {
        b.join();
      }
      // Quiescence: age everything well past every bound, sweep, extract and promote.
      for (var k = 0; k < 4; k++) {
        offset.addAndGet(java.time.Duration.ofHours(3).toNanos());
        Thread.sleep(5);
        for (var p : providers) {
          p.sweep();
        }
        for (var c : convs) {
          extract(c);
          promote(c);
        }
      }
      // Checks.
      var survived = new java.util.HashSet<String>();
      for (var c : convs) {
        var scope = scope(c);
        for (MemoryRecord rec : engine.records(scope.segment())) {
          survived.add(rec.content().replaceFirst("^fact ", ""));
        }
        for (var rec :
            sessions
                .get(scope, Clock.systemUTC().instant())
                .map(m -> m.staged())
                .orElse(List.of())) {
          survived.add(rec.content().replaceFirst("^fact ", ""));
        }
      }
      for (var c : clears) {
        for (var content : c.contents()) {
          if (!survived.contains(content)) {
            continue;
          }
          var before =
              offers.stream().anyMatch(o -> o.content().equals(content) && o.passSeq() < c.seq());
          if (!before) {
            violations.add(
                "cleared turn extracted only after its clear: " + content + " (" + c.conv() + ")");
          }
        }
      }
      for (var c : convs) {
        var scope = scope(c);
        for (var turn : sessions.get(scope, Clock.systemUTC().instant()).orElseThrow().messages()) {
          if (turn.isFailed() && successes.contains(turn.content())) {
            violations.add("successful question ended failed: " + turn.content() + " (" + c + ")");
          }
        }
        for (MemoryRecord rec : engine.records(scope.segment())) {
          if (forbidden(rec.content().replaceFirst("^fact ", ""))) {
            violations.add(
                "LONG-TERM holds forbidden content: "
                    + rec.content()
                    + " offers="
                    + offerState.get(rec.content().replaceFirst("^fact ", "")));
          }
        }
        for (var rec :
            sessions
                .get(scope, Clock.systemUTC().instant())
                .map(m -> m.staged())
                .orElse(List.of())) {
          if (forbidden(rec.content().replaceFirst("^fact ", ""))) {
            violations.add("STAGED holds forbidden content: " + rec.content());
          }
        }
      }
      for (var g : gateMiss.stream().distinct().toList())
        System.out.println("GATEMISS " + g.replaceAll(" [A-Z]+-\\d+$", ""));
      assertThat(successes).as("the workload completed successful invocations").isNotEmpty();
      engine.close();
      return violations;
    }
  }

  @ParameterizedTest
  @CsvSource({"1", "2"})
  void stress(int providerCount) throws Exception {
    var rounds = Integer.getInteger("stress.rounds", 8);
    var all = new ArrayList<String>();
    var hitRounds = 0;
    for (var round = 0; round < rounds; round++) {
      var v =
          new Round(providerCount)
              .run(1000L * round + providerCount, 6, Integer.getInteger("stress.ops", 100));
      if (!v.isEmpty()) {
        hitRounds++;
        all.addAll(v);
      }
    }
    var kinds = new java.util.TreeMap<String, Long>();
    for (var v : all) {
      kinds.merge(v.replaceAll("[:(].*", "").trim(), 1L, Long::sum);
      if (v.startsWith("LONG") && !v.contains("fact FATAL") && !v.contains("fact FAIL"))
        System.out.println("DETAIL " + v);
    }
    System.out.println(
        "STRESS providers="
            + providerCount
            + " rounds="
            + rounds
            + " roundsWithViolations="
            + hitRounds
            + " kinds="
            + kinds
            + " examples="
            + all.stream()
                .filter(v -> v.startsWith("cleared") || v.startsWith("successful"))
                .distinct()
                .limit(4)
                .toList()
            + " ltmPrefixes="
            + all.stream()
                .filter(v -> v.startsWith("LONG"))
                .map(v -> v.replaceAll("^.*fact ", "").replaceAll("[- ].*", ""))
                .collect(
                    java.util.stream.Collectors.groupingBy(
                        x -> x, java.util.TreeMap::new, java.util.stream.Collectors.counting())));
    assertThat(all).isEmpty();
  }
}
