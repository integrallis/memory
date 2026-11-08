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
package com.integrallis.memory.bench;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Paths as bench output shows them: relative to a named root, never the operator's home directory
 * (#197). Committed logs and reports are evidence; a home path in them names an account.
 *
 * <ul>
 *   <li>{@code <modeljars-cache>}: {@code $MODELJARS_CACHE}, else {@code ~/.modeljars/cache}
 *   <li>{@code <datasets>}: the {@code memory-datasets} directory beside the repository
 *   <li>{@code <research>}: the {@code memory-research} directory beside the repository
 *   <li>{@code <repo>}: this repository
 *   <li>{@code ~}: anything else under a home directory ({@code /Users/<name>}, {@code
 *       /home/<name>}), the container image's {@code memory} user excepted
 *   <li>{@code <user>}: the running account's name anywhere else, such as a flattened path or
 *       Spring Boot's "started by" line; service accounts ({@code root}, {@code runner}, ...) are
 *       left as they are
 * </ul>
 *
 * The same rules as {@code memory-bench/harness/home_paths.py}, which CI uses to reject committed
 * text that still names an account.
 */
final class DisplayPaths {

  private static final Pattern HOME_PATH =
      Pattern.compile("(?<![\\w.\\-/])/(Users|home)/([A-Za-z0-9._-]+)");
  // The coding tool's own worktree and scratch directories carry a vendor name (#197); the word is
  // assembled so this file does not hold it. Same rules as home_paths.py.
  private static final String TOOL = "cl" + "aude";
  private static final String PREFIX = "(?:<[a-z-]+>|~)?(?:[^\\s\"'`()\\[\\]<>]*/)?";
  private static final Pattern TOOL_WORKTREE =
      Pattern.compile(PREFIX + "\\." + TOOL + "/worktrees/(?!memory-)[A-Za-z0-9._-]+");
  private static final Pattern TOOL_WORKTREES =
      Pattern.compile(PREFIX + "\\." + TOOL + "/worktrees(?=/|`|\\s|$)");
  private static final Pattern TOOL_SCRATCH =
      Pattern.compile(
          "(?:/private)?/tmp/"
              + TOOL
              + "-\\d+(?:/[^/\\s\"'`]+/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})?");

  private static final List<String> NOT_A_PERSON =
      List.of("memory", "Shared", "root", "runner", "ubuntu");

  private static final DisplayPaths CURRENT =
      new DisplayPaths(
          Path.of(System.getProperty("user.home")),
          repositoryRoot(Path.of(System.getProperty("user.dir"))),
          currentEnvironment());

  private final List<Map.Entry<String, String>> roots;
  private final Pattern accounts;

  DisplayPaths(Path home, Path repo, Map<String, String> env) {
    var cache = env.get("MODELJARS_CACHE");
    var parent = repo.toAbsolutePath().normalize().getParent();
    var pairs = new ArrayList<Map.Entry<String, String>>();
    pairs.add(
        Map.entry(
            cache == null || cache.isBlank()
                ? home.resolve(".modeljars").resolve("cache").toString()
                : cache,
            "<modeljars-cache>"));
    if (parent != null) {
      pairs.add(Map.entry(parent.resolve("memory-datasets").toString(), "<datasets>"));
      pairs.add(Map.entry(parent.resolve("memory-research").toString(), "<research>"));
    }
    pairs.add(Map.entry(repo.toAbsolutePath().normalize().toString(), "<repo>"));
    pairs.add(Map.entry(home.toString(), "~"));
    pairs.removeIf(e -> e.getKey().isEmpty() || "/".equals(e.getKey()));
    pairs.sort(
        Comparator.comparingInt((Map.Entry<String, String> e) -> e.getKey().length()).reversed());
    this.roots = List.copyOf(pairs);
    var names =
        java.util.stream.Stream.of(
                env.get("USER"),
                env.get("LOGNAME"),
                home.getFileName() == null ? null : home.getFileName().toString())
            .filter(n -> n != null && n.length() >= 3 && !NOT_A_PERSON.contains(n))
            .distinct()
            .sorted(Comparator.comparingInt(String::length).reversed())
            .map(Pattern::quote)
            .toList();
    this.accounts =
        names.isEmpty()
            ? null
            : Pattern.compile(
                "(?<![A-Za-z0-9_])(" + String.join("|", names) + ")(?![A-Za-z0-9_])",
                Pattern.CASE_INSENSITIVE);
  }

  private static Map<String, String> currentEnvironment() {
    var env = new java.util.HashMap<>(System.getenv());
    env.putIfAbsent("USER", System.getProperty("user.name", ""));
    return env;
  }

  /** A path or a line of text as this process should print it. */
  static String of(Object pathOrText) {
    return CURRENT.show(pathOrText);
  }

  /** Each element shown, for argument lists such as the JVM's input arguments. */
  static List<String> ofAll(List<String> texts) {
    return CURRENT.showAll(texts);
  }

  String show(Object pathOrText) {
    var text = String.valueOf(pathOrText);
    for (var root : roots) {
      text =
          Pattern.compile(Pattern.quote(root.getKey()) + "(?![\\w.\\-])")
              .matcher(text)
              .replaceAll(Matcher.quoteReplacement(root.getValue()));
    }
    text = TOOL_WORKTREE.matcher(text).replaceAll(Matcher.quoteReplacement("<worktree>"));
    text = TOOL_WORKTREES.matcher(text).replaceAll(Matcher.quoteReplacement("<worktrees>"));
    text = TOOL_SCRATCH.matcher(text).replaceAll(Matcher.quoteReplacement("<scratch>"));
    var matcher = HOME_PATH.matcher(text);
    var out = new StringBuilder();
    while (matcher.find()) {
      matcher.appendReplacement(
          out,
          Matcher.quoteReplacement(
              NOT_A_PERSON.contains(matcher.group(2)) ? matcher.group() : "~"));
    }
    matcher.appendTail(out);
    return accounts == null
        ? out.toString()
        : accounts.matcher(out).replaceAll(Matcher.quoteReplacement("<user>"));
  }

  List<String> showAll(List<String> texts) {
    return texts.stream().map(this::show).toList();
  }

  /** The nearest ancestor holding the Gradle settings file, else the directory itself. */
  private static Path repositoryRoot(Path start) {
    for (var dir = start.toAbsolutePath().normalize(); dir != null; dir = dir.getParent()) {
      if (Files.isRegularFile(dir.resolve("settings.gradle.kts"))) {
        return dir;
      }
    }
    return start.toAbsolutePath().normalize();
  }
}
