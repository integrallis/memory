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
package com.integrallis.memory.spring.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springaicommunity.agent.tools.AutoMemoryTools;
import org.springframework.ai.tool.annotation.Tool;

/**
 * #13: the projection fixture as Spring AI's {@code AutoMemoryTools} sees it.
 *
 * <p>{@code spring-ai-agent-utils} 0.13.0 has no parser for memory files: {@code MemoryView}
 * returns text, and the index line and front-matter shapes exist only as prose in its {@code @Tool}
 * descriptions. This test reads that prose from the pinned jar, so the shapes it holds the fixture
 * to are the library's, not a copy typed here, and a version that changes them fails the test.
 */
class AutoMemoryToolsProjectionTest {

  private static final Path FIXTURE =
      Path.of("..", "memory-core", "src", "test", "resources", "projection", "v1");
  private static final Pattern NUMBERED = Pattern.compile("^\\s*\\d+\\t(.*)$");

  @TempDir Path root;
  private AutoMemoryTools tools;

  @BeforeEach
  void setUp() throws IOException {
    assertThat(FIXTURE).isDirectory();
    try (Stream<Path> walk = Files.walk(FIXTURE)) {
      for (var source : walk.toList()) {
        var target = root.resolve(FIXTURE.relativize(source).toString());
        if (Files.isDirectory(source)) {
          Files.createDirectories(target);
        } else {
          Files.copy(source, target);
        }
      }
    }
    tools = AutoMemoryTools.builder().memoriesDir(root).build();
  }

  @Test
  void memoryMdHoldsToTheIndexLineShapeTheLibraryStates() throws Exception {
    var stated = statedIndexLine();
    assertThat(stated).isEqualTo("- [Title](filename.md) — one-line hook (≤150 chars)");
    var line = indexLinePattern(stated);

    var entries = view("MEMORY.md").stream().filter(l -> l.startsWith("- ")).toList();

    assertThat(entries).hasSize(4);
    for (var entry : entries) {
      var m = line.matcher(entry);
      assertThat(m.matches()).as(entry).isTrue();
      assertThat(tools.memoryView(m.group(2), null)).as(m.group(2)).doesNotStartWith("Error");
    }
  }

  @Test
  void everyLinkedMemoryCarriesTheFrontMatterKeysTheLibraryStates() throws Exception {
    var keys = statedFrontMatterKeys();
    assertThat(keys).containsExactly("name", "description", "type");
    var line = indexLinePattern(statedIndexLine());

    var files = new ArrayList<String>();
    for (var index : List.of("MEMORY.md", "history/CLOSED.md")) {
      var dir = index.contains("/") ? index.substring(0, index.lastIndexOf('/') + 1) : "";
      for (var entry : view(index)) {
        var m = line.matcher(entry);
        if (m.matches() && !m.group(2).endsWith("CLOSED.md")) {
          files.add(dir + m.group(2));
        }
      }
    }

    assertThat(files).hasSize(6);
    for (var file : files) {
      var text = view(file);
      assertThat(text.getFirst()).isEqualTo("---");
      var frontMatter = text.subList(1, text.subList(1, text.size()).indexOf("---") + 1);
      for (var key : keys) {
        assertThat(frontMatter)
            .as("%s carries %s", file, key)
            .anyMatch(l -> l.startsWith(key + ": "));
      }
    }
  }

  @Test
  void memoryViewListsTheWholeProjectionFromTheRoot() {
    var listing = tools.memoryView("", null);

    assertThat(listing)
        .contains("  MEMORY.md (")
        .contains("  index.md (")
        .contains("  log.md (")
        .contains("  build-before-pr.md (")
        .contains("  contact-preference-2.md (")
        .contains("  invoice-total.md (")
        .contains("  history/\n")
        .contains("    CLOSED.md (")
        .contains("    billing-deploy-freeze.md (")
        .contains("    contact-preference-1.md (")
        .contains("    office-address.md (");
  }

  /** {@code MemoryView} output for a file, with its line-number prefixes removed. */
  private List<String> view(String path) {
    var out = tools.memoryView(path, null);
    assertThat(out).as(path).doesNotStartWith("Error");
    return out.lines()
        .map(NUMBERED::matcher)
        .filter(java.util.regex.Matcher::matches)
        .map(m -> m.group(1))
        .toList();
  }

  private static String statedIndexLine() throws NoSuchMethodException {
    var description = toolDescription("memoryCreate");
    var m = Pattern.compile("MEMORY\\.md entry format: \"([^\"]+)\"").matcher(description);
    assertThat(m.find()).as("MemoryCreate states the MEMORY.md entry format").isTrue();
    return m.group(1);
  }

  /** The front-matter keys between the {@code ---} lines of {@code MemoryView}'s template. */
  private static List<String> statedFrontMatterKeys() throws NoSuchMethodException {
    var lines = toolDescription("memoryView").lines().map(String::strip).toList();
    var start = lines.indexOf("---");
    var end = lines.subList(start + 1, lines.size()).indexOf("---") + start + 1;
    return lines.subList(start + 1, end).stream().map(l -> l.substring(0, l.indexOf(':'))).toList();
  }

  /**
   * The stated line shape as a pattern: {@code Title} and {@code filename.md} are the variable
   * parts, and the hook is bounded by the stated {@code (≤N chars)}.
   */
  private static Pattern indexLinePattern(String stated) {
    var bound = Pattern.compile("^(.*)one-line hook \\(≤(\\d+) chars\\)$").matcher(stated);
    assertThat(bound.matches()).as(stated).isTrue();
    var head = bound.group(1);
    var title = head.indexOf("Title");
    var file = head.indexOf("filename.md");
    return Pattern.compile(
        "^"
            + Pattern.quote(head.substring(0, title))
            + "([^\\]]+)"
            + Pattern.quote(head.substring(title + "Title".length(), file))
            + "([^)\\s]+\\.md)"
            + Pattern.quote(head.substring(file + "filename.md".length()))
            + "(.{1,"
            + bound.group(2)
            + "})$");
  }

  private static String toolDescription(String method) throws NoSuchMethodException {
    for (var candidate : AutoMemoryTools.class.getMethods()) {
      if (candidate.getName().equals(method)) {
        return candidate.getAnnotation(Tool.class).description();
      }
    }
    throw new NoSuchMethodException(method);
  }
}
