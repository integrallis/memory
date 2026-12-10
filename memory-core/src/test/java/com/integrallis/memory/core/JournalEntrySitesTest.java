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
import java.util.Set;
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
 * repository is followed by {@code .naming(...)}, or is inside a method {@link #COPIES} names, with
 * why that method does not build a new line; every other construction in the same file is held to
 * the rule. A construction is found under every spelling Java allows (#701): qualified ({@code new
 * AdmissionJournal.Entry(}, with or without its package), and the simple {@code new Entry(} in a
 * file that imports the type, or its enclosing type's members, or declares it. Comments are removed
 * by a scanner that knows string, character and text-block literals, so a {@code //} inside a
 * string does not hide the code after it. {@code JournalDetailIdsConformanceTest} checks that what
 * each names is right.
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
   * The methods whose constructions copy or read back a line already built, keeping its {@code
   * namedIds}, by file, with the text each file must still contain to pass them on.
   */
  private static final Map<String, Copy> COPIES =
      Map.of(
          "memory-facade/src/main/java/com/integrallis/memory/facade/Memory.java",
          new Copy(
              Set.of("withoutUnreadableOther"),
              "copies a stored line for one reader, passing its namedIds on",
              "entry.namedIds()"),
          DECLARING_FILE,
          new Copy(
              Set.of("naming", "withEpoch", "parse"),
              "naming sets namedIds; withEpoch and parse carry it",
              "agent, value, namedIds"));

  private record Copy(Set<String> methods, String why, String passesOn) {}

  private static final Set<String> KEYWORDS =
      Set.of("if", "for", "while", "switch", "catch", "synchronized", "try", "return", "new");

  /** A name followed by an opening parenthesis: a method declaration when its body follows. */
  private static final Pattern CALL_OR_DECLARATION =
      Pattern.compile("\\b([A-Za-z_$][\\w$]*)\\s*\\(");

  @Test
  void everyLineAWriterBuildsStatesWhatItsDetailNames() throws IOException {
    var root = repositoryRoot();
    var unstated = new ArrayList<String>();
    try (Stream<Path> files = Files.walk(root)) {
      files
          .filter(path -> path.toString().endsWith(".java"))
          .filter(path -> !excluded(root.relativize(path)))
          .filter(path -> relative(root, path).contains("src/main/java/"))
          .forEach(
              path -> {
                var file = relative(root, path);
                var copies =
                    COPIES.containsKey(file) ? COPIES.get(file).methods() : Set.<String>of();
                for (var line :
                    unstatedConstructions(read(path), file.equals(DECLARING_FILE), copies)) {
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
                var code = code(read(path));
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
      var source = read(root.resolve(copy.getKey()));
      assertThat(code(source))
          .as(copy.getKey() + ": " + copy.getValue().why())
          .contains(copy.getValue().passesOn());
      assertThat(
              unstatedConstructions(source, copy.getKey().equals(DECLARING_FILE), Set.of()).size())
          .as(copy.getKey() + ": each method named as a copy still holds a construction")
          .isGreaterThanOrEqualTo(copy.getValue().methods().size());
    }
    for (var copy : ITEM_COPIES.keySet()) {
      assertThat(code(read(root.resolve(copy)))).as(copy).contains("namedIds");
    }
  }

  /** #701 review: a copy method is allowed by name; another construction in its file is not. */
  @Test
  void onlyTheNamedCopyMethodsAreAllowed() {
    var source =
        "class AdmissionJournal { record Entry(int a) {\n"
            + "  public Entry naming(java.util.Collection<String> ids) {\n"
            + "    return new Entry(1);\n"
            + "  }\n"
            + "  public Entry withSomething(int v) {\n"
            + "    if (v > 0) {\n"
            + "      return new Entry(v);\n"
            + "    }\n"
            + "    return this;\n"
            + "  }\n"
            + "} }";
    assertThat(unstatedConstructions(source, true, Set.of("naming"))).containsExactly(7);
    assertThat(unstatedConstructions(source, true, Set.of())).containsExactly(3, 7);
    var fieldAfter =
        "class AdmissionJournal { record Entry(int a) {\n"
            + "  static Entry parse(String line) {\n"
            + "    return new Entry(1);\n"
            + "  }\n"
            + "  static final Entry EMPTY = new Entry(0);\n"
            + "} }";
    assertThat(unstatedConstructions(fieldAfter, true, Set.of("parse")))
        .as("a field after a copy method is not inside it")
        .containsExactly(5);
  }

  /**
   * #701: the scan finds a construction under each spelling, and a string holding {@code //} or a
   * parenthesis neither hides the code after it nor ends the construction early.
   */
  @Test
  void theScanSeesEverySpellingAndReadsLiteralsAsLiterals() {
    var imports = "import com.integrallis.memory.api.admission.AdmissionJournal.Entry;\n";
    assertThat(
            unstatedConstructions(
                imports + "class A { Object a = new Entry(1, \"x\"); }", false, Set.of()))
        .as("the simple name, imported")
        .containsExactly(2);
    assertThat(
            unstatedConstructions(
                "import com.integrallis.memory.api.admission.AdmissionJournal.*;\n"
                    + "class A { Object a = new Entry(1); }",
                false,
                Set.of()))
        .as("the simple name, imported on demand")
        .containsExactly(2);
    assertThat(unstatedConstructions("class A { Object a = new Entry(1); }", true, Set.of()))
        .as("the simple name, in the file declaring it")
        .containsExactly(1);
    assertThat(unstatedConstructions("class A { Object a = new Entry(1); }", false, Set.of()))
        .as("another type named Entry")
        .isEmpty();
    assertThat(
            unstatedConstructions(
                "class A {\n String u = \"http://x\"; Object a = new AdmissionJournal.Entry(1);\n}",
                false,
                Set.of()))
        .as("code after a string holding //")
        .containsExactly(2);
    assertThat(
            unstatedConstructions(
                imports
                    + "class A { Object a = new Entry(\"a)//b\", \'\"\', \"\"\"\n"
                    + "  ) \" //\n  \"\"\").naming(List.of()); }",
                false,
                Set.of()))
        .as("literals holding ), // and quotes inside the construction")
        .isEmpty();
    assertThat(
            unstatedConstructions(
                "class A { /* new AdmissionJournal.Entry(1) */ // new AdmissionJournal.Entry(2)\n}",
                false,
                Set.of()))
        .as("comments are not code")
        .isEmpty();
  }

  /**
   * The lines, counted from 1, of each construction in {@code source} not followed by naming and
   * not inside one of {@code copies}.
   */
  private static List<Integer> unstatedConstructions(
      String source, boolean declaresEntry, Set<String> copies) {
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
        if (!code.substring(end).stripLeading().startsWith(".naming(")
            && !copies.contains(enclosingMethod(code, matcher.start()))) {
          lines.add(code.substring(0, matcher.start()).split("\n", -1).length);
        }
      }
    }
    return lines.stream().sorted().toList();
  }

  /**
   * The name of the innermost method whose body contains {@code at}: a name, its parameter list, an
   * optional {@code throws} clause and a brace that opens before {@code at} and closes after it,
   * the name not a keyword. Empty when there is none (a field initializer, for one).
   */
  private static String enclosingMethod(String code, int at) {
    var name = "";
    var matcher = CALL_OR_DECLARATION.matcher(code);
    while (matcher.find() && matcher.start() < at) {
      if (KEYWORDS.contains(matcher.group(1))) {
        continue;
      }
      var end = closing(code, matcher.end());
      if (end > at) {
        continue;
      }
      var gap = code.substring(end);
      var rest = gap.stripLeading();
      var restAt = end + gap.length() - rest.length();
      if (rest.startsWith("throws")) {
        var brace = rest.indexOf('{');
        if (brace < 0) {
          continue;
        }
        restAt += brace;
        rest = rest.substring(brace);
      }
      if (rest.startsWith("{") && restAt < at && bodyEnd(code, restAt + 1) > at) {
        name = matcher.group(1);
      }
    }
    return name;
  }

  /**
   * The index just past the brace that closes the one opened before {@code from}. Literals are
   * blanked by {@link #code}, so every brace left is code.
   */
  private static int bodyEnd(String code, int from) {
    var depth = 1;
    var at = from;
    while (depth > 0 && at < code.length()) {
      var c = code.charAt(at++);
      if (c == '{') {
        depth++;
      } else if (c == '}') {
        depth--;
      }
    }
    return at;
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
