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
package com.integrallis.memory.facade;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.abort;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * The README's Java code compiles against the current modules, and its library quick start runs
 * (#185), so an API rename breaks the build rather than the reader.
 *
 * <p>Every {@code ```java} block in {@code README.md} follows a marker comment:
 *
 * <pre>
 * &lt;!-- readme-snippet name=NAME kind=body|members [run] [expect="TEXT"] [given="T a, U b"] --&gt;
 * </pre>
 *
 * <p>The block's {@code import} lines go to the top of a generated class. A {@code body} block is
 * the body of a static method whose parameters are {@code given} (variables the block uses without
 * declaring them); a {@code members} block is the class body. {@code run} executes a body block in
 * a class loader holding only the README's classpath and checks that what it printed contains
 * {@code expect}. A Java block without a marker fails, so no block escapes the check.
 *
 * <p>The classpath is {@code readmeSnippets} in this module's build: this module, memory-inference,
 * both framework adapters at the {@code gradle.properties} baselines, and the embedder marker the
 * library quick start opens. A run skips, as {@code RealEmbeddingRecallTest} does, when that model
 * cannot be loaded, so an offline build stays green; compilation never skips.
 */
class ReadmeSnippetsTest {

  private static final Pattern MARKER = Pattern.compile("<!--\\s*readme-snippet\\s+(.*?)\\s*-->");
  private static final Pattern ATTRIBUTE = Pattern.compile("([a-z]+)(?:=(?:\"([^\"]*)\"|(\\S+)))?");
  private static final Pattern MODEL = Pattern.compile("\"(org\\.modeljars\\.[^\"]+)\"");
  private static final String JAVA_FENCE = "```java";
  private static final String FENCE = "```";

  /** One marked block, with the README line its code starts on. */
  record Snippet(String name, Map<String, String> attributes, int line, String code) {

    String kind() {
      return attributes.getOrDefault("kind", "");
    }

    boolean runs() {
      return attributes.containsKey("run");
    }

    String className() {
      return "Readme_" + name.replaceAll("[^A-Za-z0-9]", "_");
    }

    /** The block as a compilation unit: imports on top, the rest inside the class. */
    String source() {
      var imports = new ArrayList<String>();
      var rest = new ArrayList<String>();
      for (var line : code.split("\n", -1)) {
        (line.startsWith("import ") ? imports : rest).add(line);
      }
      var body = String.join("\n", rest);
      var unit = new StringBuilder("package readme;\n");
      imports.forEach(i -> unit.append(i).append('\n'));
      switch (kind()) {
        case "body" ->
            unit.append("public final class ")
                .append(className())
                .append(" {\n  private ")
                .append(className())
                .append("() {}\n  public static void run(")
                .append(attributes.getOrDefault("given", ""))
                .append(") throws Exception {\n")
                .append(body)
                .append("\n  }\n}\n");
        case "members" ->
            unit.append("public class ")
                .append(className())
                .append(" {\n")
                .append(body)
                .append("\n}\n");
        default ->
            throw new IllegalArgumentException(
                "README line "
                    + line
                    + ": snippet "
                    + name
                    + " has kind '"
                    + kind()
                    + "'; it must be body or members");
      }
      return unit.toString();
    }
  }

  private static Path readme() {
    return Path.of(requiredProperty("memory.readme"));
  }

  private static String requiredProperty(String key) {
    var value = System.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(
          key + " is not set; memory-facade's build.gradle.kts passes it to the test task");
    }
    return value;
  }

  /** The marked blocks, in README order; fails on a Java block with no marker before it. */
  static List<Snippet> snippets(List<String> lines) {
    var snippets = new ArrayList<Snippet>();
    for (int i = 0; i < lines.size(); i++) {
      if (!lines.get(i).strip().equals(JAVA_FENCE)) {
        continue;
      }
      Matcher marker = i > 0 ? MARKER.matcher(lines.get(i - 1).strip()) : null;
      if (marker == null || !marker.matches()) {
        fail(
            "README line "
                + (i + 1)
                + ": a ```java block without a <!-- readme-snippet ... --> marker on the line"
                + " before it. Mark it so ReadmeSnippetsTest compiles it.");
      }
      var attributes = new LinkedHashMap<String, String>();
      Matcher attribute = ATTRIBUTE.matcher(marker.group(1));
      while (attribute.find()) {
        var value = attribute.group(2) != null ? attribute.group(2) : attribute.group(3);
        attributes.put(attribute.group(1), value == null ? "" : value);
      }
      int start = i + 1;
      int end = start;
      while (end < lines.size() && !lines.get(end).strip().equals(FENCE)) {
        end++;
      }
      if (end == lines.size()) {
        fail("README line " + (i + 1) + ": the ```java block is never closed");
      }
      var name = attributes.get("name");
      if (name == null || name.isBlank()) {
        fail("README line " + i + ": a readme-snippet marker without name=");
      }
      snippets.add(
          new Snippet(
              name,
              Map.copyOf(attributes),
              start + 1,
              String.join("\n", lines.subList(start, end))));
      i = end;
    }
    return snippets;
  }

  private static List<Snippet> readmeSnippets() throws IOException {
    return snippets(Files.readAllLines(readme(), UTF_8));
  }

  private static List<Path> classpath() {
    return Stream.of(requiredProperty("memory.readme.classpath").split(File.pathSeparator))
        .filter(entry -> !entry.isBlank())
        .map(Path::of)
        .toList();
  }

  /** Compiles one snippet into {@code out}; the failure message names the README line. */
  static void compile(Snippet snippet, Path out) throws IOException {
    var compiler = ToolProvider.getSystemJavaCompiler();
    var diagnostics = new DiagnosticCollector<JavaFileObject>();
    var source = snippet.source();
    var file =
        new SimpleJavaFileObject(
            URI.create("string:///readme/" + snippet.className() + ".java"),
            JavaFileObject.Kind.SOURCE) {
          @Override
          public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return source;
          }
        };
    Files.createDirectories(out);
    try (var files = compiler.getStandardFileManager(diagnostics, null, UTF_8)) {
      files.setLocation(StandardLocation.CLASS_OUTPUT, List.of(out.toFile()));
      var classpath =
          classpath().stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator));
      var options =
          List.of("-classpath", classpath, "-proc:none", "--add-modules", "jdk.incubator.vector");
      boolean compiled =
          compiler.getTask(null, files, diagnostics, options, null, List.of(file)).call();
      var errors =
          diagnostics.getDiagnostics().stream()
              .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
              .map(d -> d.getMessage(null) + "\n    at: " + sourceLine(source, d.getLineNumber()))
              .collect(Collectors.joining("\n  "));
      if (!compiled) {
        fail(
            "README snippet '"
                + snippet.name()
                + "' (README line "
                + snippet.line()
                + ") does not compile against the current modules:\n  "
                + errors);
      }
    }
  }

  private static String sourceLine(String source, long line) {
    var lines = source.split("\n", -1);
    return line >= 1 && line <= lines.length ? lines[(int) line - 1].strip() : "(no line)";
  }

  /** Class-level, so it outlives the factory method and serves the dynamic tests it returns. */
  @TempDir static Path out;

  @TestFactory
  Stream<DynamicTest> everyReadmeJavaBlockCompiles() throws IOException {
    return readmeSnippets().stream()
        .map(
            snippet ->
                DynamicTest.dynamicTest(
                    snippet.name() + " (README line " + snippet.line() + ")",
                    () -> compile(snippet, out.resolve("compile").resolve(snippet.className()))));
  }

  @Test
  void theQuickStartsAreMarkedAndTheLibraryOneRuns() throws IOException {
    var byName =
        readmeSnippets().stream().collect(Collectors.toMap(Snippet::name, snippet -> snippet));
    assertThat(byName).containsKeys("library", "spring-ai", "langchain4j");
    assertThat(byName.get("library").runs()).as("the library quick start is run").isTrue();
  }

  @Test
  void theLibraryQuickStartRemembersAndRecalls() throws Exception {
    for (var snippet : readmeSnippets()) {
      if (snippet.runs()) {
        run(snippet, out.resolve("run").resolve(snippet.className()));
      }
    }
  }

  private static void run(Snippet snippet, Path out) throws Exception {
    assertThat(snippet.kind()).as("only a body snippet can run").isEqualTo("body");
    assertThat(snippet.attributes().getOrDefault("given", ""))
        .as("a snippet that runs declares everything it uses")
        .isEmpty();
    compile(snippet, out);
    var urls = new ArrayList<URL>();
    urls.add(out.toUri().toURL());
    for (var entry : classpath()) {
      urls.add(toUrl(entry));
    }
    var thread = Thread.currentThread();
    var previousLoader = thread.getContextClassLoader();
    var previousOut = System.out;
    var printed = new ByteArrayOutputStream();
    try (var loader =
        new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
      thread.setContextClassLoader(loader);
      requireModels(snippet, loader);
      System.setOut(new PrintStream(printed, true, UTF_8));
      try {
        loader.loadClass("readme." + snippet.className()).getMethod("run").invoke(null);
      } catch (InvocationTargetException e) {
        throw new AssertionError(
            "README snippet '" + snippet.name() + "' threw when run", e.getCause());
      }
    } finally {
      System.setOut(previousOut);
      thread.setContextClassLoader(previousLoader);
    }
    var output = printed.toString(UTF_8);
    previousOut.print(output);
    assertThat(output)
        .as("what README snippet '%s' printed", snippet.name())
        .contains(snippet.attributes().getOrDefault("expect", ""));
  }

  /** Skips the run when a model the snippet opens cannot be loaded here (offline, no weights). */
  private static void requireModels(Snippet snippet, ClassLoader loader) throws Exception {
    Matcher model = MODEL.matcher(snippet.code());
    while (model.find()) {
      var embedder = loader.loadClass("com.integrallis.memory.inference.ModelJarsEmbedder");
      Object opened;
      try {
        opened = embedder.getMethod("open", String.class).invoke(null, model.group(1));
      } catch (InvocationTargetException e) {
        // CI restores the model-weights cache and may download on a miss, so there a missing
        // model is a broken build, not a skip (as S3FloorRestoreTest treats a missing Docker).
        if (System.getenv("CI") != null) {
          throw new IllegalStateException(
              "CI must run README snippet '"
                  + snippet.name()
                  + "', and "
                  + model.group(1)
                  + " did not load",
              e.getCause());
        }
        abort("model " + model.group(1) + " unavailable, skipping the run: " + e.getCause());
        return;
      }
      ((AutoCloseable) opened).close();
    }
  }

  private static URL toUrl(Path path) {
    try {
      return path.toUri().toURL();
    } catch (MalformedURLException e) {
      throw new IllegalArgumentException(path.toString(), e);
    }
  }

  @Test
  void readmeCoordinatesNameThisBuildsVersionAndModules() throws IOException {
    var version = requiredProperty("memory.readme.version");
    var text = Files.readString(readme(), UTF_8);
    var root = readme().getParent();
    var gradle =
        Pattern.compile("com\\.integrallis:(memory-[a-z0-9-]+):([^\"\\s)]+)").matcher(text);
    var maven =
        Pattern.compile(
                "<groupId>com\\.integrallis</groupId>\\s*<artifactId>(memory-[a-z0-9-]+)</artifactId>"
                    + "\\s*<version>([^<]+)</version>")
            .matcher(text);
    var jar = Pattern.compile("build/libs/(memory-[a-z0-9-]+?)-(\\d[^/\\s]*)\\.jar").matcher(text);
    int found = 0;
    for (var coordinates : List.of(gradle, maven, jar)) {
      while (coordinates.find()) {
        found++;
        assertThat(coordinates.group(2))
            .as("README names %s at a version this build does not have", coordinates.group(0))
            .isEqualTo(version);
        assertThat(root.resolve(coordinates.group(1)).resolve("build.gradle.kts"))
            .as("README names a module this build does not have: %s", coordinates.group(1))
            .exists();
      }
    }
    assertThat(found).as("coordinates found in the README").isPositive();
  }
}
