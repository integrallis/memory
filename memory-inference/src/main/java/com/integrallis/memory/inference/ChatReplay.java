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

import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Recorded-model replay for {@link ChatModel}: <b>test infrastructure</b>, so a test can run a
 * stage that needs a generation model without loading one, and still get exactly what a real model
 * said.
 *
 * <ul>
 *   <li>{@link Mode#RECORD} opens the real local model and writes every request and its response to
 *       a fixture file as it is served.
 *   <li>{@link Mode#REPLAY} serves responses from that file and never opens the model. A request
 *       nobody recorded is an {@link IllegalStateException} naming its key, never a guess.
 *   <li>{@link Mode#OFF} opens the model as if this class did not exist.
 * </ul>
 *
 * <p><b>Fixture format, version {@value #VERSION}.</b> One JSON file per model, {@code
 * <dir>/<coordinate with ':' as '_'>.json}:
 *
 * <pre>{@code
 * { "format": "memory-chat-replay", "version": 1,
 *   "model": { "id": "modeljars:<coordinate>", "coordinate": "<coordinate>",
 *              "artifactSha256": "<sha-256 of the weights>", "backend": "<backend>",
 *              "promptTemplate": "<chat template>" },
 *   "entries": [ { "key": "<sha-256>", "system": "...", "user": "...", "maxTokens": 0,
 *                  "response": "..." } ] }
 * }</pre>
 *
 * The model block is read from the ModelJars qualification the runtime was opened by ({@link
 * Provenance}). Entries are kept in key order, so a re-recording diffs line by line. The key is the
 * SHA-256 of {@code memory-chat-replay/1\n} followed by the model id, the prompt template, the
 * system text, the user text and the output cap, each written as its UTF-8 byte length, a colon,
 * the value and a newline ({@link #key}): two requests share a key only when every one of those is
 * equal. Opening a fixture recomputes every entry's key from its stored request and refuses the
 * file when one differs (an entry edited by hand, or a key scheme changed), refuses another format
 * version, and refuses a file recorded from another model id.
 *
 * <p>What replay does not check: it never opens the model, so it cannot notice that the artifact or
 * the chat template behind a coordinate changed since recording. The fixture records both, and
 * re-recording over a fixture made from another artifact is refused; a replayed answer is the
 * recorded artifact's answer, not today's.
 *
 * <p>memory-server reaches this only through {@code memory.server.testing.chat-replay.*}, which it
 * refuses unless {@code memory.server.testing.enabled=true}; it is never on by default.
 */
public final class ChatReplay {

  /** The fixture format this build reads and writes. */
  public static final int VERSION = 1;

  static final String FORMAT = "memory-chat-replay";

  private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

  private ChatReplay() {}

  /** What the replay layer does with a model it is asked to open. */
  public enum Mode {
    /** Open the model unchanged. */
    OFF,
    /** Open the real model and write each request and response to the fixture. */
    RECORD,
    /** Serve from the fixture; never open the model. */
    REPLAY;

    /**
     * {@code off}, {@code record} or {@code replay}, in any case; blank is {@code off}.
     *
     * @throws IllegalArgumentException for anything else
     */
    public static Mode parse(String value) {
      if (value == null || value.isBlank()) {
        return OFF;
      }
      return switch (value.strip().toLowerCase(Locale.ROOT)) {
        case "off" -> OFF;
        case "record" -> RECORD;
        case "replay" -> REPLAY;
        default ->
            throw new IllegalArgumentException(
                "chat replay mode is off, record or replay; not '" + value + "'");
      };
    }
  }

  /**
   * Which artifact answered, as a recording names it.
   *
   * @param coordinate the ModelJars marker coordinate
   * @param artifactSha256 the SHA-256 of the weights the runtime verified
   * @param backend the backend the qualification selected
   * @param promptTemplate the chat template the qualification proved, part of every key
   */
  public record Provenance(
      String coordinate, String artifactSha256, String backend, String promptTemplate) {

    public Provenance {
      Objects.requireNonNull(coordinate, "coordinate");
      Objects.requireNonNull(artifactSha256, "artifactSha256");
      Objects.requireNonNull(backend, "backend");
      Objects.requireNonNull(promptTemplate, "promptTemplate");
    }
  }

  /** A model that can name the artifact it runs, and so can be recorded. */
  public interface Recordable extends ChatModel {

    /** The artifact, backend and chat template this model runs. */
    Provenance provenance();
  }

  /** What a recording or replaying model has done, for {@code /api/v1/config}. */
  public interface Counted {

    /** The fixture file it reads or writes. */
    Path fixture();

    /** Responses served from the fixture. */
    int served();

    /** Responses recorded into the fixture. */
    int recorded();

    /** Requests the fixture had no response for. */
    int misses();
  }

  /**
   * Opens {@code configured} under {@code mode}.
   *
   * @param mode what to do
   * @param dir the fixture directory; unused when {@code mode} is {@link Mode#OFF}
   * @param configured the model id, {@code modeljars:<coordinate>}
   * @param opener opens the live model; never called under {@link Mode#REPLAY}
   * @return the live model ({@code OFF}), a recorder over it ({@code RECORD}) or a replay of the
   *     fixture ({@code REPLAY})
   * @throws IllegalStateException when the fixture is missing, unreadable, of another version or
   *     model, or inconsistent; or when a model to record cannot name its artifact
   */
  public static ChatModel open(
      Mode mode, Path dir, String configured, Function<String, ChatModel> opener) {
    Objects.requireNonNull(mode, "mode");
    Objects.requireNonNull(configured, "configured");
    Objects.requireNonNull(opener, "opener");
    if (mode == Mode.OFF) {
      return opener.apply(configured);
    }
    Objects.requireNonNull(dir, "dir");
    var file = fixtureFile(dir, configured);
    if (mode == Mode.REPLAY) {
      return new Replaying(id(configured), file, Fixture.read(file, id(configured)));
    }
    var live = opener.apply(configured);
    if (!(live instanceof Recordable recordable)) {
      closeQuietly(live);
      throw new IllegalStateException(
          "chat replay can record only a local ModelJars model, which names its artifact; "
              + configured
              + " opened as "
              + (live == null ? "null" : live.getClass().getName()));
    }
    try {
      return recording(recordable, recordable.provenance(), file);
    } catch (RuntimeException e) {
      closeQuietly(live);
      throw e;
    }
  }

  /** The fixture file for {@code configured} under {@code dir}. */
  static Path fixtureFile(Path dir, String configured) {
    var coordinate = coordinate(configured);
    return dir.resolve(coordinate.replace(':', '_').replace('/', '_') + ".json");
  }

  /** A recorder over {@code live}, which answers as the artifact {@code provenance} names. */
  static ChatModel recording(ChatModel live, Provenance provenance, Path file) {
    var id = id(live.id());
    Fixture fixture;
    if (Files.isRegularFile(file)) {
      fixture = Fixture.read(file, id);
      if (!fixture.provenance().equals(provenance)) {
        throw new IllegalStateException(
            "the chat replay fixture "
                + file
                + " was recorded from "
                + fixture.provenance()
                + "; this model is "
                + provenance
                + ". Delete the file to re-record it from this artifact.");
      }
    } else {
      fixture = new Fixture(id, provenance, new TreeMap<>());
    }
    return new Recording(live, file, fixture);
  }

  /**
   * The key a request is recorded under: SHA-256 over a length-prefixed encoding of every field, so
   * no two distinct requests can collide by moving text across a field boundary.
   */
  static String key(String id, String template, String system, String user, int maxTokens) {
    var canonical = new StringBuilder(FORMAT).append('/').append(VERSION).append('\n');
    for (var field : new String[] {id, template, system, user, Integer.toString(maxTokens)}) {
      canonical
          .append(field.getBytes(StandardCharsets.UTF_8).length)
          .append(':')
          .append(field)
          .append('\n');
    }
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String coordinate(String configured) {
    var coordinate =
        configured.startsWith(LocalChatModel.PREFIX)
            ? configured.substring(LocalChatModel.PREFIX.length())
            : configured;
    if (coordinate.isBlank()) {
      throw new IllegalArgumentException("chat replay needs a model coordinate: " + configured);
    }
    return coordinate;
  }

  private static String id(String configured) {
    return LocalChatModel.PREFIX + coordinate(configured);
  }

  private static void closeQuietly(Object model) {
    if (model instanceof AutoCloseable closeable) {
      try {
        closeable.close();
      } catch (Exception ignored) {
        // Closing a model this layer refused to wrap; the refusal is the error that matters.
      }
    }
  }

  private static String abbreviate(String text) {
    var flat = text.replace('\n', ' ');
    return flat.length() <= 80 ? flat : flat.substring(0, 80) + "...";
  }

  /** One recorded request and its response. */
  record Entry(String system, String user, int maxTokens, String response) {}

  /** A fixture file's content: its model and its entries by key. */
  record Fixture(String id, Provenance provenance, TreeMap<String, Entry> entries) {

    String keyOf(String system, String user, int maxTokens) {
      return key(id, provenance.promptTemplate(), system, user, maxTokens);
    }

    /** Reads and validates {@code file}, which must be a fixture recorded from {@code id}. */
    static Fixture read(Path file, String id) {
      if (!Files.isRegularFile(file)) {
        throw new IllegalStateException(
            "no chat replay fixture for " + id + " at " + file + "; record it with mode=record");
      }
      Map<String, Object> root;
      try {
        root = ReplayJson.readObject(Files.readString(file, StandardCharsets.UTF_8));
      } catch (IOException | RuntimeException e) {
        throw new IllegalStateException(
            "cannot read the chat replay fixture " + file + ": " + e, e);
      }
      var format = root.get("format");
      var version = root.get("version");
      if (!FORMAT.equals(format) || !(version instanceof Integer v) || v != VERSION) {
        throw new IllegalStateException(
            file
                + " is format "
                + format
                + " version "
                + version
                + "; this build reads "
                + FORMAT
                + " version "
                + VERSION);
      }
      var model = ReplayJson.object(root.get("model"), "model", file);
      var recordedId = ReplayJson.string(model, "id", file);
      if (!recordedId.equals(id)) {
        throw new IllegalStateException(
            file + " was recorded from " + recordedId + ", not " + id + "; refusing to replay it");
      }
      var provenance =
          new Provenance(
              ReplayJson.string(model, "coordinate", file),
              ReplayJson.string(model, "artifactSha256", file),
              ReplayJson.string(model, "backend", file),
              ReplayJson.string(model, "promptTemplate", file));
      if (!SHA256.matcher(provenance.artifactSha256()).matches()) {
        throw new IllegalStateException(
            file + " names no artifact SHA-256: '" + provenance.artifactSha256() + "'");
      }
      if (!ChatReplay.id(provenance.coordinate()).equals(id)) {
        throw new IllegalStateException(
            file + " names coordinate " + provenance.coordinate() + " for model " + id);
      }
      var fixture = new Fixture(id, provenance, new TreeMap<>());
      var index = 0;
      for (var item : ReplayJson.list(root.get("entries"), "entries", file)) {
        var entry = ReplayJson.object(item, "entries[" + index + "]", file);
        var stored = ReplayJson.string(entry, "key", file);
        if (!(entry.get("maxTokens") instanceof Integer maxTokens)) {
          throw new IllegalStateException(
              file + " entries[" + index + "] has no integer maxTokens");
        }
        var request =
            new Entry(
                ReplayJson.string(entry, "system", file),
                ReplayJson.string(entry, "user", file),
                maxTokens,
                ReplayJson.string(entry, "response", file));
        var computed = fixture.keyOf(request.system(), request.user(), request.maxTokens());
        if (!computed.equals(stored)) {
          throw new IllegalStateException(
              file
                  + " entries["
                  + index
                  + "] has key "
                  + stored
                  + ", which does not match its request (computed "
                  + computed
                  + "): the entry was edited or the key scheme changed; re-record it");
        }
        if (fixture.entries().put(stored, request) != null) {
          throw new IllegalStateException(file + " records key " + stored + " twice");
        }
        index++;
      }
      return fixture;
    }

    /** Writes the fixture to {@code file} atomically: a temporary file, then a move. */
    void write(Path file) {
      var out = new StringWriter();
      try {
        ReplayJson.writeFixture(out, this);
        var parent = file.toAbsolutePath().getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }
        var partial = file.resolveSibling(file.getFileName() + ".partial");
        Files.writeString(partial, out.toString(), StandardCharsets.UTF_8);
        Files.move(
            partial, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (IOException e) {
        throw new UncheckedIOException("cannot write the chat replay fixture " + file, e);
      }
    }
  }

  /** Serves a fixture; the live model is never opened. */
  private static final class Replaying implements ChatModel, Counted {
    private final String id;
    private final Path file;
    private final Fixture fixture;
    private final AtomicInteger served = new AtomicInteger();
    private final AtomicInteger misses = new AtomicInteger();

    Replaying(String id, Path file, Fixture fixture) {
      this.id = id;
      this.file = file;
      this.fixture = fixture;
    }

    @Override
    public String id() {
      return id;
    }

    /** {@code replay modeljars/<backend> template=<t> fixture=<file name>}. */
    @Override
    public String route() {
      return "replay modeljars/"
          + fixture.provenance().backend()
          + " template="
          + fixture.provenance().promptTemplate()
          + " fixture="
          + file.getFileName();
    }

    @Override
    public String complete(String system, String user, int maxTokens) {
      var key = fixture.keyOf(system, user, maxTokens);
      var entry = fixture.entries().get(key);
      if (entry == null) {
        misses.incrementAndGet();
        throw new IllegalStateException(
            "chat replay miss: "
                + file
                + " has no response recorded for key "
                + key
                + " (model "
                + id
                + ", template "
                + fixture.provenance().promptTemplate()
                + ", maxTokens "
                + maxTokens
                + ", user '"
                + abbreviate(user)
                + "'). The prompt changed or was never recorded; re-record with mode=record.");
      }
      served.incrementAndGet();
      return entry.response();
    }

    @Override
    public Path fixture() {
      return file;
    }

    @Override
    public int served() {
      return served.get();
    }

    @Override
    public int recorded() {
      return 0;
    }

    @Override
    public int misses() {
      return misses.get();
    }
  }

  /** Runs the live model and writes each answer to the fixture before returning it. */
  private static final class Recording implements ChatModel, Counted, AutoCloseable {
    private final ChatModel live;
    private final Path file;
    private final Fixture fixture;
    private final AtomicInteger recorded = new AtomicInteger();

    Recording(ChatModel live, Path file, Fixture fixture) {
      this.live = live;
      this.file = file;
      this.fixture = fixture;
    }

    @Override
    public String id() {
      return fixture.id();
    }

    @Override
    public String route() {
      return "record " + live.route();
    }

    @Override
    public String complete(String system, String user, int maxTokens) {
      var response = live.complete(system, user, maxTokens);
      synchronized (fixture) {
        fixture
            .entries()
            .put(
                fixture.keyOf(system, user, maxTokens),
                new Entry(system, user, maxTokens, response));
        fixture.write(file);
      }
      recorded.incrementAndGet();
      return response;
    }

    @Override
    public int tokenCount(String text) {
      return live.tokenCount(text);
    }

    @Override
    public Path fixture() {
      return file;
    }

    @Override
    public int served() {
      return 0;
    }

    @Override
    public int recorded() {
      return recorded.get();
    }

    @Override
    public int misses() {
      return 0;
    }

    @Override
    public void close() {
      closeQuietly(live);
    }
  }
}
