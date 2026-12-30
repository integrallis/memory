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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Reranker;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jline.keymap.KeyMap;
import org.jline.terminal.TerminalBuilder;
import org.jline.terminal.impl.ExternalTerminal;
import org.jline.utils.InfoCmp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #402: JLine shell — interactive REPL with history and tab-completion.
 *
 * <p>The session tests type into a headless JLine terminal (an {@link ExternalTerminal} over byte
 * streams, type {@code xterm}) and run the real {@code memory shell} through {@link MemoryCli#run}
 * over an embedded store in a temporary {@code MEMORY_HOME}. The terminal reaches the shell through
 * {@link TerminalBuilder#setTerminalOverride}, JLine's documented hook for handing a nested
 * application its terminal, so the shell builds its terminal exactly as it does for a user.
 */
class ShellCommandTest {

  @TempDir Path home;

  private static final Embedder STUB = text -> new float[] {1.0f, 0.0f};

  private static final EmbedderSource STUB_EMBEDDER = EmbedderSource.of("shell-stub", STUB);

  /** The up-arrow key, as the test terminal's terminfo entry (xterm) says the key sends it. */
  private static String upArrow() throws IOException {
    try (var probe =
        new ExternalTerminal(
            "probe",
            "xterm",
            new ByteArrayInputStream(new byte[0]),
            new ByteArrayOutputStream(),
            StandardCharsets.UTF_8)) {
      return KeyMap.key(probe, InfoCmp.Capability.key_up);
    }
  }

  private CliEnvironment env(
      ByteArrayOutputStream out, ByteArrayOutputStream err, EmbedderSource embedders) {
    return new CliEnvironment(
        Map.of("MEMORY_HOME", home.toString()),
        home,
        "test-user",
        new PrintStream(out, true, StandardCharsets.UTF_8),
        new PrintStream(err, true, StandardCharsets.UTF_8),
        embedders,
        RerankerSource.of("counting fixture", reranker));
  }

  private CliEnvironment env(ByteArrayOutputStream out, ByteArrayOutputStream err) {
    return env(out, err, STUB_EMBEDDER);
  }

  /** A reranker that keeps the order it is given, so a shell with --rerank fetches nothing. */
  private final Reranker reranker =
      (query, documents) -> java.util.stream.IntStream.range(0, documents.size()).boxed().toList();

  /** What one shell session printed. */
  private record Session(int code, String out, String err, String screen) {}

  /**
   * Runs {@code memory shell} with {@code typed} as the keystrokes; the input ends after them,
   * which the shell reads as Ctrl-D.
   */
  private Session shell(EmbedderSource embedders, String typed) throws IOException {
    return shell(embedders, typed, new String[0]);
  }

  /** As {@link #shell(EmbedderSource, String)}, with global options before {@code shell}. */
  @SuppressWarnings("deprecation") // setTerminalOverride: JLine's hook for a nested application
  private Session shell(EmbedderSource embedders, String typed, String... globalOptions)
      throws IOException {
    return shell(embedders, typed, terminal -> {}, globalOptions);
  }

  @SuppressWarnings("deprecation") // setTerminalOverride: JLine's hook for a nested application
  private Session shell(
      EmbedderSource embedders,
      String typed,
      java.util.function.Consumer<org.jline.terminal.Terminal> ready,
      String... globalOptions)
      throws IOException {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    var screen = new ByteArrayOutputStream();
    int code;
    try (var terminal =
        new ExternalTerminal(
            "shell-test",
            "xterm",
            new ByteArrayInputStream(typed.getBytes(StandardCharsets.UTF_8)),
            screen,
            StandardCharsets.UTF_8)) {
      TerminalBuilder.setTerminalOverride(terminal);
      ready.accept(terminal);
      try {
        var args = new java.util.ArrayList<String>(List.of(globalOptions));
        args.add("shell");
        code = MemoryCli.run(env(out, err, embedders), args.toArray(String[]::new));
      } finally {
        TerminalBuilder.setTerminalOverride(null);
      }
    }
    return new Session(
        code,
        out.toString(StandardCharsets.UTF_8),
        err.toString(StandardCharsets.UTF_8),
        screen.toString(StandardCharsets.UTF_8));
  }

  private Session shell(String typed) throws IOException {
    return shell(STUB_EMBEDDER, typed);
  }

  /** A single-shot command in the same home, as a second terminal would run it. */
  private Session once(String... args) {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    int code = MemoryCli.run(env(out, err), args);
    return new Session(
        code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8), "");
  }

  @Test
  void shellCommandListedInHelp() {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();

    int code = MemoryCli.run(env(out, err), "--help");
    assertThat(code).isZero();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("shell");
  }

  @Test
  void shellHelpShowsDescription() {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();

    int code = MemoryCli.run(env(out, err), "shell", "--help");
    assertThat(code).isZero();
    var text = out.toString(StandardCharsets.UTF_8);
    assertThat(text).contains("interactive");
    assertThat(text).contains("exit");
    // Backslash is the line parser's escape character: a Windows path needs quoting or doubling.
    assertThat(text).contains("backslash");
  }

  @Test
  void exitLeavesTheShellWithZero() throws IOException {
    var session = shell("exit\nremember never-run\n");

    assertThat(session.code()).isZero();
    assertThat(session.out()).doesNotContain("never-run");
  }

  @Test
  void explicitExitAndQuitSucceedAfterRecoverableErrors() throws IOException {
    for (var exit : List.of("exit", "quit")) {
      var session = shell("unknown-command\n" + exit + "\nremember never-run\n");

      assertThat(session.code()).as(exit).isZero();
      assertThat(session.err()).contains("unknown-command");
      assertThat(session.out()).contains("goodbye").doesNotContain("never-run");
    }
  }

  @Test
  void remembersAndRecallsQuotedTextInOneSession() throws IOException {
    var session =
        shell(
            "remember \"the deploy key rotates on Fridays\"\n"
                + "remember 'two words'\n"
                + "recall deploy\n"
                + "exit\n");

    assertThat(session.err()).isEmpty();
    assertThat(session.code()).isZero();
    // The recall's numbered result line carries the whole remembered text, quotes removed.
    assertThat(session.out()).contains("current  semantic  the deploy key rotates on Fridays");
    assertThat(session.out()).contains("current  semantic  two words");
    assertThat(session.out()).doesNotContain("\"the deploy").doesNotContain("'two");
  }

  @Test
  void emptyShellAndLogOnlyCommandsDoNotOpenAModel() throws IOException {
    var opens = new AtomicInteger();
    var unopened =
        new EmbedderSource(
            EmbedderSource.DEFAULT_COORDINATE,
            () -> {
              opens.incrementAndGet();
              throw new AssertionError("Shell readiness must not open a model");
            },
            true,
            EmbedderSource.modelJars().identity());
    var session = shell(unopened, "help\nconfig\nlist\nexit\n");
    assertThat(session.code()).isZero();
    assertThat(session.err()).isEmpty();
    assertThat(session.out()).contains("goodbye");
    assertThat(home.resolve("store")).isDirectory();
    assertThat(opens).hasValue(0);
  }

  @Test
  void opensTheBackendOnceForTheWholeSession() throws IOException {
    var opened = new AtomicInteger();
    var counting =
        new EmbedderSource(
            "counting-stub",
            () -> {
              opened.incrementAndGet();
              return STUB;
            },
            false);

    var session = shell(counting, "remember alpha\nrecall alpha\nrecall beta\nremember gamma\n");

    assertThat(session.err()).isEmpty();
    assertThat(session.out()).contains("alpha").contains("gamma");
    // Four commands that embed; the shell's one backend opened the embedder once.
    assertThat(opened).as("embedder opens in one shell session").hasValue(1);
  }

  @Test
  void refusesALineThatNamesAnotherBackend() throws IOException {
    var other = home.resolve("other-store");

    var session =
        shell("remember alpha\n--store " + other + " remember beta\n--user someone recall a\n");

    assertThat(session.err())
        .contains("cannot change that inside the shell")
        .contains("--store")
        .doesNotContain("Exception");
    assertThat(other).doesNotExist();
    assertThat(session.out()).contains("alpha").doesNotContain("beta");
    // A refused line fails the session: the shell exits with the usage code, not 0.
    assertThat(session.code()).isEqualTo(ExitCode.USAGE.code());
  }

  /**
   * #468's retrieval options are global options like {@code --store}: a shell started with one runs
   * every line under it, and a line naming another value is refused, since the held backend was
   * opened with the shell's.
   */
  @Test
  void aShellStartedWithARetrievalSettingRunsEveryLineUnderItAndRefusesAnother()
      throws IOException {
    var session =
        shell(
            STUB_EMBEDDER,
            "remember alpha\nrecall alpha\nconfig\n--fusion rrf recall alpha\n",
            "--fusion",
            "additive");

    assertThat(session.out()).contains("current  semantic  alpha").contains("additive");
    assertThat(session.err())
        .contains("cannot change that inside the shell")
        .contains("--fusion")
        .doesNotContain("Exception");
    assertThat(session.code()).isEqualTo(ExitCode.USAGE.code());
  }

  /**
   * #626 item 4: every retrieval option, not only {@code --fusion}, is inherited by a line. Were
   * one not inherited, the line would resolve its default, differ from the shell's, and be refused:
   * the first two lines would fail and the session would print no recall.
   */
  @Test
  void everyRetrievalOptionTheShellWasStartedWithIsInheritedByALine() throws IOException {
    record Case(List<String> globals, String other) {}
    var cases =
        List.of(
            new Case(List.of("--rerank"), "--rerank=false"),
            new Case(
                List.of("--rerank", "--rerank-difficulty-gate", "0.5"),
                "--rerank-difficulty-gate 0.25"),
            new Case(List.of("--rerank", "--intent-gate", "heuristic"), "--intent-gate off"));
    for (var c : cases) {
      var session =
          shell(
              STUB_EMBEDDER,
              "remember alpha\nrecall alpha\nconfig\n" + c.other() + " recall alpha\n",
              c.globals().toArray(String[]::new));

      assertThat(session.out()).as(c.toString()).contains("current  semantic  alpha");
      assertThat(session.err().split("cannot change that inside the shell", -1))
          .as(c + ": only the line naming another value is refused: " + session.err())
          .hasSize(2);
      assertThat(session.err()).as(c.toString()).contains(c.globals().getFirst());
      assertThat(session.code()).as(c.toString()).isEqualTo(ExitCode.USAGE.code());
    }
  }

  @Test
  void aShellStartedWithStoreRunsEveryLineOnThatStore() throws IOException {
    var custom = home.resolve("custom-store");

    var session =
        shell(STUB_EMBEDDER, "remember alpha\nrecall alpha\n", "--store", custom.toString());

    assertThat(session.err()).isEmpty();
    assertThat(session.code()).isZero();
    assertThat(session.out()).contains("current  semantic  alpha");
    assertThat(once("--store", custom.toString(), "list").out()).contains("alpha");
    assertThat(once("list").out()).doesNotContain("alpha");
  }

  @Test
  void aShellStartedWithUserRunsEveryLineAsThatUser() throws IOException {
    var session = shell(STUB_EMBEDDER, "remember alpha\nrecall alpha\n", "--user", "jordan");

    assertThat(session.err()).isEmpty();
    assertThat(session.code()).isZero();
    assertThat(session.out()).contains("current  semantic  alpha");
    assertThat(once("--user", "jordan", "list").out()).contains("alpha");
    assertThat(once("list").out()).doesNotContain("alpha");
  }

  @Test
  void aShellStartedWithServerHoldsTheRemoteBackend() throws IOException {
    var paths = new java.util.concurrent.CopyOnWriteArrayList<String>();
    var server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/",
        exchange -> {
          paths.add(exchange.getRequestURI().getRawPath());
          var bytes =
              "{\"success\":true,\"data\":{\"build\":\"0.0.1-shell\",\"persistence\":\"off\"}}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          try (var body = exchange.getResponseBody()) {
            body.write(bytes);
          }
        });
    server.start();
    try {
      var url = "http://127.0.0.1:" + server.getAddress().getPort();

      var session = shell(STUB_EMBEDDER, "config -o json\n", "--server", url);

      assertThat(session.err()).isEmpty();
      assertThat(session.code()).isZero();
      assertThat(session.out()).contains("\"mode\" : \"remote\"").contains("0.0.1-shell");
      assertThat(paths).contains("/api/v1/config");
      // Nothing was opened embedded.
      assertThat(home.resolve("store")).doesNotExist();
    } finally {
      server.stop(0);
    }
  }

  @Test
  void anEmptyQuotedArgumentReachesTheCommandAsInASingleShot() throws IOException {
    var single = once("remember", "--subject", "", "--predicate", "likes", "tea");

    var session = shell("remember --subject \"\" --predicate likes tea\n");

    // The shell hands the command the same arguments, so it answers as the single shot did.
    assertThat(session.err()).isEqualTo(single.err());
    assertThat(session.err()).doesNotContain("Missing required");
  }

  @Test
  void splitsLikeAPosixShell() {
    assertThat(ShellCommand.split("remember 'it''s' \"a \\\"b\\\" c\" d\\ e \"\""))
        .containsExactly("remember", "its", "a \"b\" c", "d e", "");
    // A Windows path: quoted (double quotes keep a backslash before other characters) or doubled.
    assertThat(ShellCommand.split("import \"C:\\Users\\me\""))
        .containsExactly("import", "C:\\Users\\me");
    assertThat(ShellCommand.split("import 'C:\\Users\\me'"))
        .containsExactly("import", "C:\\Users\\me");
    assertThat(ShellCommand.split("import C:\\\\Users")).containsExactly("import", "C:\\Users");
    assertThat(ShellCommand.split("   ")).isEmpty();
  }

  @Test
  void anUnclosedQuoteIsAnErrorAndStoresNothing() throws IOException {
    var session = shell("remember \"unclosed text\nremember closed\n");

    assertThat(session.err()).contains("missing closing quote");
    assertThat(session.code()).isNotZero();
    var listed = once("list").out();
    assertThat(listed).contains("closed").doesNotContain("unclosed");
  }

  @Test
  void refusesAShellInsideTheShell() throws IOException {
    var session = shell("shell\nremember alpha\n");

    assertThat(session.err()).contains("already in the shell");
    assertThat(session.out()).contains("alpha");
  }

  @Test
  void releasesTheStoreWhenTheShellExits() throws IOException {
    shell("remember alpha\nexit\n");

    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    int code = MemoryCli.run(env(out, err), "list");

    assertThat(err.toString(StandardCharsets.UTF_8)).isEmpty();
    assertThat(code).isZero();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("alpha");
  }

  @Test
  void tabCompletesCommandsAndTheirOptions() throws IOException {
    // "rec<TAB>" completes the command, "--li<TAB>" that command's own option.
    var session = shell("remember alpha\nrec\t--li\t1 alpha\nexit\n");

    assertThat(session.err()).isEmpty();
    assertThat(session.screen()).contains("recall --limit 1 alpha");
    assertThat(session.out()).contains("1. ").contains("current  semantic  alpha");
  }

  @Test
  void tabCompletesAnOptionsValues() throws IOException {
    // "--authority VERI<TAB>" completes from the option's candidates (the write authorities).
    var session = shell("remember beta --authority VERI\t\nexit\n");

    assertThat(session.err()).isEmpty();
    assertThat(session.screen()).contains("remember beta --authority VERIFIER");
  }

  @Test
  void historySurvivesARestart() throws IOException {
    var first = shell("remember alpha\nrecall alpha\n");
    assertThat(first.err()).isEmpty();
    assertThat(home.resolve("shell-history")).exists();

    // A new shell on the same home: the up arrow brings back the first shell's last line.
    var second = shell(upArrow() + "\n");

    assertThat(second.err()).isEmpty();
    assertThat(second.screen()).contains("recall alpha");
    assertThat(second.out()).contains("1. ").contains("current  semantic  alpha");
  }

  @Test
  void completesMemoryIdsFromSuccessfulResultsInThisSession() throws IOException {
    var seeded = once("remember", "alpha", "-o", "json");
    var id =
        tools.jackson.databind.json.JsonMapper.builder()
            .build()
            .readTree(seeded.out())
            .path("memory")
            .path("id")
            .asString();
    var session = shell("list\nget " + id.substring(0, 8) + "\t\nexit\n");

    assertThat(session.err()).isEmpty();
    assertThat(session.code()).isZero();
    assertThat(session.screen()).contains("get " + id);
    assertThat(session.out()).contains("content", "alpha");
  }

  @Test
  void completesExistingProfileNamesForFlagsAndProfileCommands() throws IOException {
    assertThat(once("profile", "create", "work-local").code()).isZero();
    var session =
        shell("profile show work-\t\n--profile work-\tconfig\nconfig --profile work-\t\nexit\n");

    assertThat(session.err()).isEmpty();
    assertThat(session.code()).isZero();
    assertThat(session.screen())
        .contains(
            "profile show work-local",
            "--profile work-local config",
            "config --profile work-local");
  }

  @Test
  void promptNamesTheHeldStore() throws IOException {
    var session = shell("exit\n");

    assertThat(session.screen())
        .contains("default/test-user", "embedded:", home.resolve("store").toString());
  }

  @Test
  void promptOmitsUrlSecretsAndEscapesTerminalControls() {
    var parser =
        MemoryCli.commandLine(env(new ByteArrayOutputStream(), new ByteArrayOutputStream()));
    parser.parseArgs(
        "--server",
        "https://alice:password@example.org/api?token=secret#fragment",
        "--tenant",
        "tenant\u001b[31m\n\u202e",
        "shell");
    var invocation = ((MemoryCommand) parser.getCommandSpec().userObject()).invocation();

    assertThat(ShellCommand.buildPrompt(invocation))
        .contains("tenant?[31m??", "remote:https://example.org/api")
        .doesNotContain(
            "alice", "password", "token", "secret", "fragment", "\u001b", "\n", "\u202e");
  }

  @Test
  void anUnrecoverableBackendErrorStopsBeforeTheNextCommand() throws IOException {
    var calls = new AtomicInteger();
    var server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          calls.incrementAndGet();
          var bytes = "unavailable".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(500, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    try {
      var url = "http://127.0.0.1:" + server.getAddress().getPort();
      var session = shell(STUB_EMBEDDER, "get first\nget second\nexit\n", "--server", url);

      assertThat(session.code()).isEqualTo(1);
      assertThat(calls).hasValue(1);
      assertThat(session.screen()).contains("remote:" + url);
    } finally {
      server.stop(0);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"human", "json"})
  void ctrlCCancelsTheActiveRemoteCommandAndAllowsTheNextOne(String format) throws Exception {
    var terminal = new java.util.concurrent.atomic.AtomicReference<org.jline.terminal.Terminal>();
    var calls = new AtomicInteger();
    var nextCommand = new java.util.concurrent.CountDownLatch(1);
    var cancelledBeforeResponse = new java.util.concurrent.atomic.AtomicBoolean();
    var firstUnblocked = new java.util.concurrent.CountDownLatch(1);
    var server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      server.setExecutor(workers);
      server.createContext(
          "/",
          exchange -> {
            var first = calls.incrementAndGet() == 1;
            if (first) {
              terminal.get().raise(org.jline.terminal.Terminal.Signal.INT);
              try {
                cancelledBeforeResponse.set(
                    nextCommand.await(5, java.util.concurrent.TimeUnit.SECONDS));
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                firstUnblocked.countDown();
              }
            } else {
              nextCommand.countDown();
            }
            var bytes =
                "{\"success\":true,\"data\":{\"build\":\"0.0.1-shell\",\"persistence\":\"off\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            try (exchange) {
              exchange.sendResponseHeaders(first ? 500 : 200, bytes.length);
              exchange.getResponseBody().write(bytes);
            }
          });
      server.start();
      try {
        var url = "http://127.0.0.1:" + server.getAddress().getPort();
        var session =
            shell(
                STUB_EMBEDDER,
                "config\nconfig\nexit\n",
                terminal::set,
                "--server",
                url,
                "--output",
                format);

        assertThat(session.code()).isZero();
        assertThat(calls).hasValue(2);
        assertThat(firstUnblocked.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(cancelledBeforeResponse).isTrue();
        assertThat(session.out()).contains("0.0.1-shell");
        if (format.equals("human")) {
          assertThat(session.out()).contains("^C", "goodbye");
        } else {
          assertThat(session.out())
              .contains("\"kind\" : \"interrupted\"", "\"exited\" : true")
              .doesNotContain("^C");
        }
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
      } finally {
        nextCommand.countDown();
        server.stop(0);
      }
    }
  }
}
