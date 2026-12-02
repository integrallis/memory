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

/*
 * End-to-end coverage gate: every server setting is exercised by an end-to-end scenario.
 *
 * The reachability gate proves a library feature is reachable from a surface. This one proves the
 * surface itself is exercised the way an operator reaches it: every memory.server.* property the
 * server reads (an @Value in memory-server's main sources, or a key in application.yml) must be
 * set by at least one memory-e2e scenario's server.env, either through the alias application.yml
 * gives it (memory.server.facts.enabled <- MEMORY_FACTS) or through Spring's relaxed binding
 * (MEMORY_SERVER_FACTS_ENABLED). A scenario that boots the real bootJar with the setting changed
 * is the only test that sees what an operator sees.
 *
 * Usage: java tools/reachability/E2eCoverage.java <application.yml> <server main java dir>
 *        <scenarios dir> <allowlist>
 * The allowlist holds "<property>  <reason>" lines; entries naming a covered or unknown property,
 * and entries without a reason, fail, so it only shrinks.
 */

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class E2eCoverage {

  private static final Pattern VALUE = Pattern.compile("\\$\\{(memory\\.server\\.[a-z0-9.-]+)[:}]");
  private static final Pattern YAML_KEY = Pattern.compile("^(\\s*)([a-z0-9-]+):\\s*(.*)$");
  private static final Pattern ALIAS = Pattern.compile("\\$\\{([A-Z0-9_]+):");
  private static final Pattern ENV_KEY = Pattern.compile("^\\s+([A-Z][A-Z0-9_]+):");

  public static void main(String[] args) throws IOException {
    if (args.length != 4) {
      System.err.println(
          "usage: E2eCoverage <application.yml> <server main java dir> <scenarios dir> <allowlist>");
      System.exit(2);
    }
    var aliases = new TreeMap<String, String>(); // property -> env alias from application.yml
    var properties = new TreeSet<String>();
    readYaml(Path.of(args[0]), properties, aliases);
    readJava(Path.of(args[1]), properties);
    var envSet = readScenarioEnv(Path.of(args[2]));
    // RunningServer sets the data directory for every start (RunningServer.java, "MEMORY_DATA_DIR").
    envSet.add("MEMORY_DATA_DIR");
    var allow = readAllowlist(Path.of(args[3]));

    var problems = new ArrayList<String>();
    var used = new TreeSet<String>();
    var covered = 0;
    for (var property : properties) {
      var relaxed = property.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
      var alias = aliases.get(property);
      var hit = envSet.contains(relaxed) || (alias != null && envSet.contains(alias));
      if (hit) {
        covered++;
        continue;
      }
      if (allow.containsKey(property)) {
        used.add(property);
      } else {
        problems.add(
            "NOT EXERCISED END TO END  "
                + property
                + " (set it in a scenario's server.env as "
                + (alias != null ? alias + " or " : "")
                + relaxed
                + ")");
      }
    }
    for (var entry : allow.entrySet()) {
      if (entry.getValue().isBlank()) {
        problems.add("ALLOWLIST ENTRY WITHOUT A REASON " + entry.getKey());
      } else if (!used.contains(entry.getKey())) {
        problems.add(
            "STALE ALLOWLIST ENTRY (a scenario covers it now, or no such property) "
                + entry.getKey());
      }
    }
    System.out.printf(
        "e2e coverage: %d server properties, %d set by a scenario, %d allowlisted%n",
        properties.size(), covered, used.size());
    if (problems.isEmpty()) {
      System.out.println("e2e coverage: every server property is exercised by a scenario");
      System.exit(0);
    }
    problems.forEach(System.out::println);
    System.out.printf(
        "e2e coverage: %d problem(s). Add a memory-e2e scenario that boots the server with the"
            + " setting changed and asserts what changes, or allowlist it in %s with the reason.%n",
        problems.size(), args[3]);
    System.exit(1);
  }

  /** Every key under memory.server in application.yml, with its ${ALIAS:...} when it has one. */
  private static void readYaml(Path yml, Set<String> properties, Map<String, String> aliases)
      throws IOException {
    var path = new ArrayList<String>();
    var indents = new ArrayList<Integer>();
    for (var raw : Files.readAllLines(yml)) {
      var line = raw.replaceAll("\\s+#.*$", "");
      if (line.isBlank() || line.strip().startsWith("#")) {
        continue;
      }
      var m = YAML_KEY.matcher(line);
      if (!m.matches()) {
        continue;
      }
      var indent = m.group(1).length();
      while (!indents.isEmpty() && indents.getLast() >= indent) {
        indents.removeLast();
        path.removeLast();
      }
      path.add(m.group(2));
      indents.add(indent);
      var value = m.group(3).strip();
      var key = String.join(".", path);
      if (!value.isEmpty() && key.startsWith("memory.server.")) {
        properties.add(key);
        var alias = ALIAS.matcher(value);
        if (alias.find()) {
          aliases.put(key, alias.group(1));
        }
      }
    }
  }

  private static void readJava(Path dir, Set<String> properties) throws IOException {
    try (Stream<Path> files = Files.walk(dir)) {
      for (var file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
        var m = VALUE.matcher(Files.readString(file));
        while (m.find()) {
          properties.add(m.group(1));
        }
      }
    }
  }

  /** The environment variable names any scenario sets under server.env. */
  private static Set<String> readScenarioEnv(Path dir) throws IOException {
    var out = new TreeSet<String>();
    try (Stream<Path> files = Files.list(dir)) {
      for (var file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".yaml"))::iterator) {
        var inEnv = false;
        var envIndent = -1;
        for (var raw : Files.readAllLines(file)) {
          if (raw.isBlank()) {
            continue;
          }
          var indent = raw.length() - raw.stripLeading().length();
          var stripped = raw.strip();
          if (stripped.equals("env:")) {
            inEnv = true;
            envIndent = indent;
            continue;
          }
          if (inEnv && indent <= envIndent) {
            inEnv = false;
          }
          if (inEnv) {
            var m = ENV_KEY.matcher(raw);
            if (m.find()) {
              out.add(m.group(1));
            }
          }
        }
      }
    }
    return out;
  }

  private static Map<String, String> readAllowlist(Path file) throws IOException {
    var out = new LinkedHashMap<String, String>();
    if (!Files.exists(file)) {
      return out;
    }
    for (var raw : Files.readAllLines(file)) {
      var line = raw.strip();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      var split = line.split("\\s+", 2);
      out.put(split[0], split.length > 1 ? split[1].strip() : "");
    }
    return out;
  }

  private E2eCoverage() {}
}
