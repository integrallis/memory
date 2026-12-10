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
import java.util.List;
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
 * <p>Every construction of {@code AdmissionJournal.Entry} in a {@code src/main/java} tree of the
 * repository is followed by {@code .naming(...)}, or is in {@link #COPIES} with why it does not
 * build a new line. A construction is found under every spelling Java allows (#701): qualified
 * ({@code new AdmissionJournal.Entry(}, with or without its package), and the simple {@code new
 * Entry(} in a file that imports the type, or its enclosing type's members, or declares it.
 * Comments are removed by a scanner that knows string, character and text-block literals, so a
 * {@code //} inside a string does not hide the code after it. {@code
 * JournalDetailIdsConformanceTest} checks that what each names is right.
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

  private static final Pattern QUALIFIED =
      Pattern.compile(
          "new\\s+(?:com\\.integrallis\\.memory\\.api\\.admission\\.)?AdmissionJournal\\.Entry\\s*\\(");

  private static final Pattern SIMPLE = Pattern.compile("new\\s+Entry\\s*\\(");

  /** An import that makes the simple name {@code Entry} mean {@code AdmissionJournal.Entry}. */
  private static final Pattern IMPORTS_ENTRY =
      Pattern.compile(
          "import\\s+com\\.integrallis\\.memory\\.api\\.admission\\.AdmissionJournal\\s*\\.\\s*(?:Entry|\\*)\\s*;");

  private static final String DECLARING_FILE =
      "memory-api/src/main/java/com/integrallis/memory/api/admission/AdmissionJournal.java";

  /**
   * Constructions that copy or read back a line already built, keeping its {@code namedIds}, by
   * file, with the text each file must still contain to pass them on.
   */
  private static final Map<String, Copy> COPIES =
      Map.of(
          "memory-facade/src/main/java/com/integrallis/memory/facade/Memory.java",
          new Copy(
              "withoutUnreadableOther copies a stored line for one reader, passing its namedIds on",
              "entry.namedIds()"),
          DECLARING_FILE,
          new Copy(
              "the record's own naming, withEpoch and parse set or carry namedIds",
              "agent, value, namedIds"));

  private record Copy(String why, String passesOn) {}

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
                var file = relative(root, path);
                for (var line : unstatedConstructions(read(path), file.equals(DECLARING_FILE))) {
                  unstated.add(file + ":" + line);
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
    for (var copy : COPIES.entrySet()) {
      assertThat(code(read(root.resolve(copy.getKey()))))
          .as(copy.getKey() + ": " + copy.getValue().why())
          .contains(copy.getValue().passesOn());
    }
    for (var copy : ITEM_COPIES.keySet()) {
      assertThat(code(read(root.resolve(copy)))).as(copy).contains("namedIds");
    }
  }

  /**
   * #701: the scan finds a construction under each spelling, and a string holding {@code //} or a
   * parenthesis neither hides the code after it nor ends the construction early.
   */
  @Test
  void theScanSeesEverySpellingAndReadsLiteralsAsLiterals() {
    var imports = "import com.integrallis.memory.api.admission.AdmissionJournal.Entry;\n";
    assertThat(
            unstatedConstructions(imports + "class A { Object a = new Entry(1, \"x\"); }", false))
        .as("the simple name, imported")
        .containsExactly(2);
    assertThat(
            unstatedConstructions(
                "import com.integrallis.memory.api.admission.AdmissionJournal.*;\n"
                    + "class A { Object a = new Entry(1); }",
                false))
        .as("the simple name, imported on demand")
        .containsExactly(2);
    assertThat(unstatedConstructions("class A { Object a = new Entry(1); }", true))
        .as("the simple name, in the file declaring it")
        .containsExactly(1);
    assertThat(unstatedConstructions("class A { Object a = new Entry(1); }", false))
        .as("another type named Entry")
        .isEmpty();
    assertThat(
            unstatedConstructions(
                "class A {\n String u = \"http://x\"; Object a = new AdmissionJournal.Entry(1);\n}",
                false))
        .as("code after a string holding //")
        .containsExactly(2);
    assertThat(
            unstatedConstructions(
                imports
                    + "class A { Object a = new Entry(\"a)//b\", \'\"\', \"\"\"\n"
                    + "  ) \" //\n  \"\"\").naming(List.of()); }",
                false))
        .as("literals holding ), // and quotes inside the construction")
        .isEmpty();
    assertThat(
            unstatedConstructions(
                "class A { /* new AdmissionJournal.Entry(1) */ // new AdmissionJournal.Entry(2)\n}",
                false))
        .as("comments are not code")
        .isEmpty();
  }

  /** The lines, counted from 1, of each construction in {@code source} not followed by naming. */
  private static List<Integer> unstatedConstructions(String source, boolean declaresEntry) {
    var code = code(source);
    var patterns = new ArrayList<Pattern>(List.of(QUALIFIED));
    if (declaresEntry || IMPORTS_ENTRY.matcher(code).find()) {
      patterns.add(SIMPLE);
    }
    var lines = new ArrayList<Integer>();
    for (var pattern : patterns) {
      var matcher = pattern.matcher(code);
      while (matcher.find()) {
        var end = closing(code, matcher.end());
        if (!code.substring(end).stripLeading().startsWith(".naming(")) {
          lines.add(code.substring(0, matcher.start()).split("\n", -1).length);
        }
      }
    }
    return lines.stream().sorted().toList();
  }

  /**
   * The index just past the parenthesis that closes the one opened before {@code from}. Literals
   * are blanked by {@link #code}, so every parenthesis left is code.
   */
  private static int closing(String code, int from) {
    var depth = 1;
    var at = from;
    while (depth > 0) {
      var c = code.charAt(at++);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
      }
    }
    return at;
  }

  /**
   * {@code source} with comments removed and the contents of string, character and text-block
   * literals blanked (their delimiters kept, newlines kept so line numbers hold), so neither a
   * comment nor a literal reads as code.
   */
  private static String code(String source) {
    var out = new StringBuilder(source.length());
    var i = 0;
    var n = source.length();
    while (i < n) {
      var c = source.charAt(i);
      if (source.startsWith("//", i)) {
        while (i < n && source.charAt(i) != '\n') {
          i++;
        }
      } else if (source.startsWith("/*", i)) {
        var end = source.indexOf("*/", i + 2);
        end = end < 0 ? n : end + 2;
        keepNewlines(out, source, i, end);
        out.append(' ');
        i = end;
      } else if (source.startsWith("\"\"\"", i)) {
        var end = i + 3;
        while (end < n && !source.startsWith("\"\"\"", end)) {
          end += source.charAt(end) == '\\' ? 2 : 1;
        }
        end = Math.min(n, end + 3);
        out.append("\"\"\"");
        keepNewlines(out, source, i + 3, end);
        out.append("\"\"\"");
        i = end;
      } else if (c == '"' || c == '\'') {
        var end = i + 1;
        while (end < n && source.charAt(end) != c && source.charAt(end) != '\n') {
          end += source.charAt(end) == '\\' ? 2 : 1;
        }
        end = Math.min(n, end + 1);
        out.append(c).append(c);
        i = end;
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  private static void keepNewlines(StringBuilder out, String source, int from, int to) {
    for (var k = from; k < to && k < source.length(); k++) {
      if (source.charAt(k) == '\n') {
        out.append('\n');
      }
    }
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

  private static String read(Path path) {
    try {
      return Files.readString(path, StandardCharsets.UTF_8);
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
