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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The guard for the risk the owner accepted with #296's failed-turn marking: a failed turn stays in
 * the session's transcript, so every reader of the transcript must either read {@code
 * WorkingMemory.contextMessages()}, which leaves failed turns out, or deliberately show failed
 * turns marked. A reader that calls {@code messages()} without doing either hands an unanswered
 * question back as conversation, which is the defect #296 fixed.
 *
 * <p>Hidden turns (#349, owner decision 2026-11-10) take the same path: a turn a framework took out
 * of the conversation (a guardrail's rejected answer, a cleared chat memory) stays in the
 * transcript for erasure and audit, and {@code contextMessages()} and {@code unpersistedMessages()}
 * leave it out, so it is neither handed back nor extracted. Every reviewed reader below either
 * reads only those, or shows hidden turns marked as it shows failed ones, or reads no conversation
 * at all.
 *
 * <p>The test scans every {@code src/main/java} tree in the repository, every module and demo, for
 * {@code .messages()} and {@code ::messages} outside comments, and requires the files and counts to
 * be exactly the reviewed list below. A new call, in a new file or an old one, fails the test until
 * it is moved to {@code contextMessages()} or added here with its reason. Known readers that must
 * keep reading {@code contextMessages()} are checked by name.
 *
 * <p>Readers that read no transcript at all are covered by their absence from the scan: the recall
 * advisor and the content retriever (they recall long-term memory), the capture advisor and
 * listener (they only write), and the OKF export (it exports long-term memory).
 *
 * <p>The scan matches by name, not type, so a {@code messages()} on another type is listed too,
 * with a reason that says so; a false entry costs a line, a missed reader costs the defect.
 */
class TranscriptReadersTest {

  /** Why a file may call {@code messages()}. */
  private enum Kind {
    /** Shows the full transcript to a person, with each failed and each hidden turn marked. */
    SHOWS_FAILED_MARKED,
    /** Stores the transcript, the failed mark included (the hidden mark is session data). */
    STORES_THE_MARK,
    /** Working memory's own read-modify-write of a session, not a reader of conversation. */
    SESSION_LIFECYCLE,
    /** Reads a dreaming {@code Transcript}, which the facade builds from contextMessages(). */
    DREAMING_TRANSCRIPT,
    /** Not a working-memory transcript at all. */
    NOT_A_TRANSCRIPT
  }

  private record Reviewed(int calls, Kind kind, String reason, String mustContain) {}

  private static final Map<String, Reviewed> REVIEWED =
      Map.ofEntries(
          Map.entry(
              "memory-bench/src/main/java/com/integrallis/memory/bench/DreamStageApplicability.java",
              new Reviewed(
                  1,
                  Kind.DREAMING_TRANSCRIPT,
                  "counts native published-data turns in an immutable dreaming Transcript;"
                      + " no working-memory session, failed/hidden turn, or conversation reader",
                  "t.messages().size()")),
          Map.entry(
              "memory-server/src/main/java/com/integrallis/memory/server/api/SessionController.java",
              new Reviewed(
                  1,
                  Kind.SHOWS_FAILED_MARKED,
                  "the session response lists every turn with its `failed` and `hidden` flags",
                  "session.isHidden(m)")),
          Map.entry(
              "memory-core/src/main/java/com/integrallis/memory/core/codec/WorkingMemoryCodec.java",
              new Reviewed(
                  4,
                  Kind.STORES_THE_MARK,
                  "encodes the transcript; v2 carries the failed flag per message, v3 the turn id"
                      + " when it is not derivable",
                  "isFailed()")),
          Map.entry(
              "memory-core/src/main/java/com/integrallis/memory/core/WorkingMemorySessions.java",
              new Reviewed(
                  56,
                  Kind.SESSION_LIFECYCLE,
                  "append (and the turn it appended, keyed for its writer's trust, #651),"
                      + " appendTurn, setSystemMessage (and the system turn it set, keyed for its"
                      + " writer's trust, #658), hideTurns, showTurn and unmarkTurnFailed"
                      + " (#349), save's secret redaction of every turn and staged memory it is given"
                      + " (#463), compaction, replaceMessages, extraction's commit, marking and settling;"
                      + " extraction is offered unpersistedMessages(), which excludes failed turns;"
                      + " selected staging coverage counts every source turn, including failed/hidden turns,"
                      + " to refuse ambiguous erasure provenance (#460);"
                      + " the per-turn erasure stamps (#317) pair every stored turn, failed or not,"
                      + " with its stamp; promotion maps EXTRACTED_FROM digests back to turns (#278);"
                      + " selected-record cleanup checks and removes exact source turns, including"
                      + " failed turns, and preserves every surviving turn's flags and epoch (#460);"
                      + " authoredTurns names every turn stamped with an author, failed turns included,"
                      + " so author erasure removes all of them, and author erasure refuses on any"
                      + " unstamped user turn, failed or not (#460);"
                      + " replies pairs every user turn with the assistant turn answering it, failed"
                      + " or not, so author erasure removes the answer with the turn (#460), and"
                      + " with the whole tool round trip that answer closes (rr #861);"
                      + " author erasure refuses on a tool result no user turn precedes, failed or"
                      + " not, since the question it answers is gone (rr #861);"
                      + " a linked attachment stays only while a turn the session holds, failed or"
                      + " not, links it (#460);"
                      + " the reply link check, recordExchange's question lookup and write's held-turn"
                      + " set read turn ids only, so a link and a stamp name only turns the session"
                      + " holds (#460);"
                      + " update's stamping form reads the stored turns only to refuse re-attributing"
                      + " one, by id or by its words, and a window save reads them to leave re-stored"
                      + " words unstamped; an extend that does not continue the stored turns re-reads them"
                      + " to leave re-sent turns unstamped (#460);"
                      + " selective-erasure coverage reads the held turn ids to tell an adapter's turn data"
                      + " from unclassified session data (#460);"
                      + " these erasure reads never offer conversation to a model",
                  "unpersistedMessages()")),
          Map.entry(
              "memory-core/src/main/java/com/integrallis/memory/core/dreaming/StagedDream.java",
              new Reviewed(
                  1,
                  Kind.DREAMING_TRANSCRIPT,
                  "bounds-checks a proposal span against a Transcript",
                  "transcript.messages()")),
          Map.entry(
              "memory-core/src/main/java/com/integrallis/memory/core/dreaming/DreamStages.java",
              new Reviewed(
                  5,
                  Kind.DREAMING_TRANSCRIPT,
                  "each stage reads transcript messages to match text against records, and statedAt dates an extracted fact at its source turn; not a working-memory transcript",
                  "transcript.messages()")),
          Map.entry(
              "memory-core/src/main/java/com/integrallis/memory/core/dreaming/ProposalJson.java",
              new Reviewed(
                  1,
                  Kind.DREAMING_TRANSCRIPT,
                  "writes a Transcript's message count into a proposal",
                  "transcript.messages()")),
          Map.entry(
              "memory-bench/src/main/java/com/integrallis/memory/bench/reader/ModelJarsReader.java",
              new Reviewed(
                  1,
                  Kind.NOT_A_TRANSCRIPT,
                  "an HTTP chat request's messages, not working memory",
                  "request.messages()")),
          Map.entry(
              "memory-langchain4j/src/main/java/com/integrallis/memory/langchain4j/MemoryChatMemory.java",
              new Reviewed(
                  6,
                  Kind.SESSION_LIFECYCLE,
                  "keeps what was stored for every turn still in the session, failed or hidden, marks"
                      + " turns hidden (never removes them), copies the session with new data, and"
                      + " inserts a replacement after the turn it replaces (#349), and reads the whole transcript"
                      + " only to show the rejecting invocation its own rejected answer; the view LangChain4j"
                      + " is shown reads contextMessages()",
                  "memory.contextMessages()")),
          Map.entry(
              "memory-spring-ai/src/main/java/com/integrallis/memory/spring/ai/ConversationCaptureAdvisor.java",
              new Reviewed(
                  2,
                  Kind.SESSION_LIFECYCLE,
                  "reads only the id of the user turn it just appended, so the answer is linked to"
                      + " that question (#460); no turn's text is read or handed back",
                  "getLast().turnId()")),
          Map.entry(
              "memory-spring-ai-session/src/main/java/com/integrallis/memory/spring/ai/session/SessionErasure.java",
              new Reviewed(
                  1,
                  Kind.SESSION_LIFECYCLE,
                  "reads only the ids of the turns a session holds, failed and hidden turns included,"
                      + " so that author erasure keeps in the Spring AI log exactly the turns it keeps"
                      + " in working memory (#871); no turn's text is read or handed back",
                  "turn.turnId()")),
          Map.entry(
              "memory-spring-ai-session/src/main/java/com/integrallis/memory/spring/ai/session/WorkingMemoryTurns.java",
              new Reviewed(
                  1,
                  Kind.SESSION_LIFECYCLE,
                  "reads only the ids of the turns a session holds, failed and hidden turns included, so"
                      + " that a Spring AI event is appended once (#445); no turn's text is read or"
                      + " handed back",
                  "MemoryMessage::id")),
          Map.entry(
              "demos/src/main/java/com/integrallis/memory/demos/WorkbenchScenarios.java",
              new Reviewed(
                  1,
                  Kind.NOT_A_TRANSCRIPT,
                  "prints the turn count of a session the demo itself just built, with no failed turn",
                  "conversation.messages().size()")),
          Map.entry(
              "integration-tests/quarkus/src/main/java/com/integrallis/memory/quarkus/MemoryBeans.java",
              new Reviewed(
                  1,
                  Kind.NOT_A_TRANSCRIPT,
                  "the scripted Quarkus model reads a LangChain4j ChatRequest, not a working-memory transcript",
                  "request.messages()")));

  /** Readers that hand turns back as conversation and must keep reading contextMessages(). */
  private static final Set<String> CONTEXT_READERS =
      Set.of(
          // Dreaming transcripts: the only place a Transcript is built.
          "memory-facade/src/main/java/com/integrallis/memory/facade/Memory.java",
          // MCP working_memory_get.
          "memory-mcp/src/main/java/com/integrallis/memory/mcp/MemoryTools.java",
          // LangChain4j's history window.
          "memory-langchain4j/src/main/java/com/integrallis/memory/langchain4j/MemoryChatMemoryStore.java",
          // LangChain4j's chat memory (#349).
          "memory-langchain4j/src/main/java/com/integrallis/memory/langchain4j/MemoryChatMemory.java",
          // The workbench demo's working-memory tool.
          "demos/workbench/src/main/java/com/integrallis/memory/workbench/MemoryRig.java");

  private static final Pattern CALL = Pattern.compile("(?:\\.|::)messages\\(\\)|::messages\\b");
  private static final Pattern BLOCK_COMMENT = Pattern.compile("(?s)/\\*.*?\\*/");
  private static final Pattern LINE_COMMENT = Pattern.compile("//[^\\n]*");

  @Test
  void everyReaderOfTheFullTranscriptIsReviewed() throws IOException {
    var root = repositoryRoot();
    var found = new TreeMap<String, Integer>();
    try (Stream<Path> files = Files.walk(root)) {
      files
          .filter(path -> path.toString().endsWith(".java"))
          .filter(path -> !excluded(root.relativize(path)))
          .filter(
              path ->
                  root.relativize(path).toString().replace('\\', '/').contains("src/main/java/"))
          .forEach(
              path -> {
                var calls = CALL.matcher(code(path)).results().count();
                if (calls > 0) {
                  found.put(root.relativize(path).toString().replace('\\', '/'), (int) calls);
                }
              });
    }

    var expected = new TreeMap<String, Integer>();
    REVIEWED.forEach((path, reviewed) -> expected.put(path, reviewed.calls()));
    assertThat(found)
        .as(
            "A file calls messages() on what may be a working-memory transcript. Read"
                + " contextMessages() instead, which leaves failed turns (#296) out; or, if it"
                + " deliberately shows the full transcript, show each failed turn marked and add it"
                + " to TranscriptReadersTest.REVIEWED with its reason.")
        .isEqualTo(expected);
  }

  @Test
  void eachReviewedReaderStillDoesWhatItsReasonSays() throws IOException {
    var root = repositoryRoot();
    for (var entry : REVIEWED.entrySet()) {
      assertThat(code(root.resolve(entry.getKey())))
          .as(
              entry.getKey()
                  + " ("
                  + entry.getValue().kind()
                  + ": "
                  + entry.getValue().reason()
                  + ")")
          .contains(entry.getValue().mustContain());
    }
  }

  @Test
  void theConversationReadersReadContextMessages() throws IOException {
    var root = repositoryRoot();
    for (var path : CONTEXT_READERS) {
      assertThat(code(root.resolve(path))).as(path).contains("contextMessages");
    }
  }

  private static boolean excluded(Path relative) {
    for (var part : relative) {
      var name = part.toString();
      if (name.equals("build") || name.startsWith(".")) {
        return true;
      }
    }
    return false;
  }

  /** The file's source with comments removed, so documentation naming messages() is not a call. */
  private static String code(Path path) {
    try {
      var source = Files.readString(path, StandardCharsets.UTF_8);
      return LINE_COMMENT.matcher(BLOCK_COMMENT.matcher(source).replaceAll("")).replaceAll("");
    } catch (IOException e) {
      throw new IllegalStateException("cannot read " + path, e);
    }
  }

  private static Path repositoryRoot() {
    var dir = Path.of("").toAbsolutePath();
    while (dir != null && !Files.exists(dir.resolve("settings.gradle.kts"))) {
      dir = dir.getParent();
    }
    if (dir == null) {
      throw new IllegalStateException(
          "no settings.gradle.kts above " + Path.of("").toAbsolutePath());
    }
    return dir;
  }
}
