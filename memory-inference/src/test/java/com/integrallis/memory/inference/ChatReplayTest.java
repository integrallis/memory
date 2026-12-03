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
package com.integrallis.memory.inference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The chat replay layer's contract, without weights: a scripted model stands in for the live one so
 * the record path, the fixture it writes and the replay path that reads it back are pinned on every
 * build. The real-model round trip is {@link RecordedChatFixtureTest} (committed fixture, always)
 * and {@link RealModelRecordTest} (live model, opt-in).
 */
class ChatReplayTest {

  private static final String CONFIGURED = "modeljars:org.example:tiny-chat:1.0.0";
  private static final ChatReplay.Provenance PROVENANCE =
      new ChatReplay.Provenance(
          "org.example:tiny-chat:1.0.0", "a".repeat(64), "pure-java", "chatml");

  @TempDir Path dir;

  /** Answers from a script and counts every call, so a replay that reached it is visible. */
  private static final class Scripted implements ChatModel {
    final AtomicInteger calls = new AtomicInteger();
    final List<String> prompts = new ArrayList<>();

    @Override
    public String id() {
      return CONFIGURED;
    }

    @Override
    public String complete(String system, String user, int maxTokens) {
      calls.incrementAndGet();
      prompts.add(system + "|" + user + "|" + maxTokens);
      return "answer to " + user;
    }
  }

  private ChatModel recorder(Scripted live) {
    return ChatReplay.recording(live, PROVENANCE, ChatReplay.fixtureFile(dir, CONFIGURED));
  }

  private ChatModel replay() {
    return ChatReplay.open(
        ChatReplay.Mode.REPLAY,
        dir,
        CONFIGURED,
        configured -> {
          throw new AssertionError("replay must never open the live model");
        });
  }

  @Test
  void recordWritesAVersionedFixtureNamingTheModelAndItsArtifact() throws IOException {
    var live = new Scripted();
    var recorder = recorder(live);

    assertThat(recorder.complete("sys", "hello", 32)).isEqualTo("answer to hello");
    assertThat(live.calls).hasValue(1);

    var file = ChatReplay.fixtureFile(dir, CONFIGURED);
    assertThat(file.getFileName().toString()).isEqualTo("org.example_tiny-chat_1.0.0.json");
    var text = Files.readString(file);
    assertThat(text)
        .contains("\"format\" : \"memory-chat-replay\"")
        .contains("\"version\" : 1")
        .contains("\"id\" : \"" + CONFIGURED + "\"")
        .contains("\"coordinate\" : \"org.example:tiny-chat:1.0.0\"")
        .contains("\"artifactSha256\" : \"" + "a".repeat(64) + "\"")
        .contains("\"promptTemplate\" : \"chatml\"")
        .contains("\"key\" : \"" + ChatReplay.key(CONFIGURED, "chatml", "sys", "hello", 32) + "\"")
        .contains("\"response\" : \"answer to hello\"");
  }

  @Test
  void replayServesTheRecordedAnswerDeterministicallyWithoutTheLiveModel() {
    var live = new Scripted();
    var recorder = recorder(live);
    recorder.complete("sys", "hello", 32);
    recorder.complete("sys", "again", 32);

    var replay = replay();
    for (var round = 0; round < 3; round++) {
      assertThat(replay.complete("sys", "hello", 32)).isEqualTo("answer to hello");
      assertThat(replay.complete("sys", "again", 32)).isEqualTo("answer to again");
    }
    assertThat(live.calls).as("the live model ran only while recording").hasValue(2);
    assertThat(((ChatReplay.Counted) replay).served()).isEqualTo(6);
    assertThat(((ChatReplay.Counted) recorder).recorded()).isEqualTo(2);
    assertThat(((ChatReplay.Counted) replay).fixture())
        .isEqualTo(ChatReplay.fixtureFile(dir, CONFIGURED));
    assertThat(replay.id()).isEqualTo(CONFIGURED);
    assertThat(replay.route()).startsWith("replay modeljars/pure-java template=chatml");
    assertThat(replay.tokenCount("anything")).isZero();
  }

  @Test
  void aPromptNobodyRecordedFailsLoudlyNamingItsKeyAndTheFixture() {
    recorder(new Scripted()).complete("sys", "hello", 32);
    var replay = replay();

    // Any change to a key component is a miss: the user text, the system text, the cap.
    for (var call :
        List.<Runnable>of(
            () -> replay.complete("sys", "hello!", 32),
            () -> replay.complete("system", "hello", 32),
            () -> replay.complete("sys", "hello", 33))) {
      assertThatIllegalStateException()
          .isThrownBy(call::run)
          .withMessageContaining("chat replay miss")
          .withMessageContaining("org.example_tiny-chat_1.0.0.json")
          .withMessageContaining("mode=record");
    }
    var counted = (ChatReplay.Counted) replay;
    assertThat(counted.misses()).isEqualTo(3);
    assertThat(counted.served()).isZero();
  }

  @Test
  void aFixtureWhoseEntryNoLongerMatchesItsKeyIsRefusedAtOpen() throws IOException {
    recorder(new Scripted()).complete("sys", "hello", 32);
    var file = ChatReplay.fixtureFile(dir, CONFIGURED);
    // Someone edits the recorded prompt by hand; the stored key now names another request.
    Files.writeString(
        file, Files.readString(file).replace("\"user\" : \"hello\"", "\"user\" : \"hullo\""));

    assertThatIllegalStateException()
        .isThrownBy(this::replay)
        .withMessageContaining("does not match its request");
  }

  @Test
  void aFixtureForAnotherModelOrFormatIsRefused() throws IOException {
    recorder(new Scripted()).complete("sys", "hello", 32);
    var file = ChatReplay.fixtureFile(dir, CONFIGURED);
    var other = ChatReplay.fixtureFile(dir, "modeljars:org.example:other:1.0.0");
    Files.writeString(other, Files.readString(file));
    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                ChatReplay.open(
                    ChatReplay.Mode.REPLAY, dir, "modeljars:org.example:other:1.0.0", c -> null))
        .withMessageContaining("recorded from " + CONFIGURED);

    Files.writeString(file, Files.readString(file).replace("\"version\" : 1", "\"version\" : 2"));
    assertThatIllegalStateException()
        .isThrownBy(this::replay)
        .withMessageContaining("version 2")
        .withMessageContaining("version 1");
  }

  @Test
  void replayWithNoFixtureIsRefusedAtOpenNotAtTheFirstCall() {
    assertThatIllegalStateException()
        .isThrownBy(this::replay)
        .withMessageContaining("no chat replay fixture")
        .withMessageContaining("org.example_tiny-chat_1.0.0.json");
  }

  @Test
  void recordingOverAFixtureFromAnotherArtifactIsRefused() {
    recorder(new Scripted()).complete("sys", "hello", 32);
    var otherBuild =
        new ChatReplay.Provenance(
            "org.example:tiny-chat:1.0.0", "b".repeat(64), "pure-java", "chatml");

    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                ChatReplay.recording(
                    new Scripted(), otherBuild, ChatReplay.fixtureFile(dir, CONFIGURED)))
        .withMessageContaining("a".repeat(64))
        .withMessageContaining("b".repeat(64));
  }

  @Test
  void recordingAddsToAnExistingFixtureAndKeepsEntriesInKeyOrder() throws IOException {
    recorder(new Scripted()).complete("sys", "one", 8);
    recorder(new Scripted()).complete("sys", "two", 8);

    var replay = replay();
    assertThat(replay.complete("sys", "one", 8)).isEqualTo("answer to one");
    assertThat(replay.complete("sys", "two", 8)).isEqualTo("answer to two");
    var text = Files.readString(ChatReplay.fixtureFile(dir, CONFIGURED));
    var a = ChatReplay.key(CONFIGURED, "chatml", "sys", "one", 8);
    var b = ChatReplay.key(CONFIGURED, "chatml", "sys", "two", 8);
    assertThat(text.indexOf(a.compareTo(b) < 0 ? a : b))
        .isLessThan(text.indexOf(a.compareTo(b) < 0 ? b : a));
  }

  @Test
  void offOpensTheLiveModelUnchanged() {
    var live = new Scripted();
    var model = ChatReplay.open(ChatReplay.Mode.OFF, null, CONFIGURED, configured -> live);
    assertThat(model).isSameAs(live);
  }

  @Test
  void recordRefusesAModelThatCannotNameItsArtifact() {
    assertThatIllegalStateException()
        .isThrownBy(
            () -> ChatReplay.open(ChatReplay.Mode.RECORD, dir, CONFIGURED, c -> new Scripted()))
        .withMessageContaining("a local ModelJars model");
  }

  @Test
  void theKeyIsUnambiguousAcrossFieldBoundaries() {
    assertThat(ChatReplay.key("m", "t", "ab", "c", 1))
        .isNotEqualTo(ChatReplay.key("m", "t", "a", "bc", 1))
        .hasSize(64)
        .matches("[0-9a-f]{64}");
  }

  @Test
  void modesParseCaseInsensitivelyAndRefuseAnythingElse() {
    assertThat(ChatReplay.Mode.parse("Replay")).isEqualTo(ChatReplay.Mode.REPLAY);
    assertThat(ChatReplay.Mode.parse(" record ")).isEqualTo(ChatReplay.Mode.RECORD);
    assertThat(ChatReplay.Mode.parse("")).isEqualTo(ChatReplay.Mode.OFF);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> ChatReplay.Mode.parse("vcr"))
        .withMessageContaining("off, record or replay");
  }
}
