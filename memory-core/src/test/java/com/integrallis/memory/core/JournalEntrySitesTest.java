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
import java.util.ArrayList;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * #686: every journal line a writer builds states the records its detail names ({@code
 * AdmissionJournal.Entry.naming}), so a journal read checks ids and never reads the detail. A line
 * built without {@code naming} reads as one from before #686, whose detail is withheld from every
 * reader who may not read the whole segment: safe, but a writer that forgot is caught here rather
 * than by a reader finding its details withheld.
 *
 * <p>Every {@code new ...AdmissionJournal.Entry(...)} in a {@code src/main/java} tree of the
 * repository is followed by {@code .naming(...)}, or is in {@link #COPIES} with why it does not
 * build a new line. {@code JournalDetailIdsConformanceTest} checks that what each names is right.
 */
class JournalEntrySitesTest {

  private static final Pattern NEW_ITEM =
      Pattern.compile("new\\s+(?:com\\.integrallis\\.memory\\.api\\.review\\.)?ReviewItem\\s*\\(");

  /** Review items built from one already stored or shown, keeping its {@code namedIds}, by file. */
  private static final Map<String, String> ITEM_COPIES =
      Map.of(
          "memory-api/src/main/java/com/integrallis/memory/api/review/ReviewItem.java",
          "the record's own constructors, naming and resolvedBy, which pass namedIds on",
          "memory-core/src/main/java/com/integrallis/memory/core/ReviewItemCodec.java",
          "decode reads a stored item back, namedIds included",
          "memory-facade/src/main/java/com/integrallis/memory/facade/Memory.java",
          "shownItem copies a stored item for one reader, passing its namedIds on");

  private static final Pattern NEW_ENTRY =
      Pattern.compile(
          "new\\s+(?:com\\.integrallis\\.memory\\.api\\.admission\\.)?AdmissionJournal\\.Entry\\s*\\(");

  private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
  private static final Pattern LINE_COMMENT = Pattern.compile("//[^\\n]*");

  /** Constructions that copy a line already built, keeping its {@code namedIds}, by file. */
  private static final Map<String, String> COPIES =
      Map.of(
          "memory-facade/src/main/java/com/integrallis/memory/facade/Memory.java",
          "withoutUnreadableOther copies a stored line for one reader, passing its namedIds on");

  @Test
  void everyLineAWriterBuildsStatesWhatItsDetailNames() throws IOException {
    var root = repositoryRoot();
    var unstated = new ArrayList<String>();
    try (Stream<Path> files = Files.walk(root)) {
      files
          .filter(path -> path.toString().endsWith(".java"))
          .filter(path -> !excluded(root.relativize(path)))
          .filter(path -> relative(root, path).contains("src/main/java/"))
          .filter(path -> !COPIES.containsKey(relative(root, path)))
          .forEach(
              path -> {
                var code = code(path);
                var matcher = NEW_ENTRY.matcher(code);
                while (matcher.find()) {
                  var end = closing(code, matcher.end());
                  var after = code.substring(end).stripLeading();
                  if (!after.startsWith(".naming(")) {
                    unstated.add(
                        relative(root, path)
                            + ":"
                            + (code.substring(0, matcher.start()).split("\n", -1).length));
                  }
                }
              });
    }
    assertThat(unstated)
        .as(
            "journal lines built without .naming(ids): state the records each detail names, or"
                + " List.of() when it names none")
        .isEmpty();
  }

  /**
   * #685: every review item a writer raises states the records its evidence names ({@code
   * ReviewItem.naming}), as a journal line does; an item without them reads as one raised before,
   * whose evidence is withheld from every reader who may not read the whole segment.
   */
  @Test
  void everyReviewItemAWriterRaisesStatesWhatItsEvidenceNames() throws IOException {
    assertThat(unstated(NEW_ITEM, ITEM_COPIES))
        .as(
            "review items raised without .naming(ids): state the records each evidence names, or"
                + " List.of() when it names none")
        .isEmpty();
  }

  private static java.util.List<String> unstated(Pattern construction, Map<String, String> copies)
      throws IOException {
    var root = repositoryRoot();
    var unstated = new ArrayList<String>();
    try (Stream<Path> files = Files.walk(root)) {
      files
          .filter(path -> path.toString().endsWith(".java"))
          .filter(path -> !excluded(root.relativize(path)))
          .filter(path -> relative(root, path).contains("src/main/java/"))
          .filter(path -> !copies.containsKey(relative(root, path)))
          .forEach(
              path -> {
                var code = code(path);
                var matcher = construction.matcher(code);
                while (matcher.find()) {
                  var after = code.substring(closing(code, matcher.end())).stripLeading();
                  if (!after.startsWith(".naming(")) {
                    unstated.add(
                        relative(root, path)
                            + ":"
                            + code.substring(0, matcher.start()).split("\n", -1).length);
                  }
                }
              });
    }
    return unstated;
  }

  @Test
  void eachCopyStillPassesNamedIdsOn() throws IOException {
    var root = repositoryRoot();
    for (var copy : COPIES.keySet()) {
      assertThat(code(root.resolve(copy))).as(copy).contains("entry.namedIds()");
    }
    for (var copy : ITEM_COPIES.keySet()) {
      assertThat(code(root.resolve(copy))).as(copy).contains("namedIds");
    }
  }

  /** The index just past the parenthesis that closes the one opened before {@code from}. */
  private static int closing(String code, int from) {
    var depth = 1;
    var at = from;
    while (depth > 0) {
      var c = code.charAt(at++);
      if (c == '"') {
        while (code.charAt(at) != '"') {
          at += code.charAt(at) == '\\' ? 2 : 1;
        }
        at++;
      } else if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
      }
    }
    return at;
  }

  private static String relative(Path root, Path path) {
    return root.relativize(path).toString().replace('\\', '/');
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

  /** The file's source with comments removed, so documentation is not a construction. */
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
