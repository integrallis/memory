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
package com.integrallis.memory.server.realweights;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/**
 * Fails, through the {@code test} task's check of the file it writes, every test in the shared test
 * JVM that reached real model weights through ModelJars, whether its load then failed or succeeded
 * and whatever the test did with the outcome.
 *
 * <p>Two reads every ModelJars route to weights makes are answered by {@link TrappedProperties},
 * which records the test running at the time and answers with a path below a regular file. A load
 * that installs under that path fails before any download ({@code ModelJarInstaller.install}
 * creates the bundle directory first, ModelJarInstaller.java:218). A load given an explicit, real
 * cache directory does not use that path and can succeed; it is reported all the same, because
 * resolving its descriptor made the second read. Both reads are in modeljars-core 0.1.86:
 *
 * <ul>
 *   <li>the weights-cache root, {@code modeljars.cache}, read by {@code
 *       ModelJarCache.defaultDirectory()} (ModelJarCache.java:41-42) on every load that uses the
 *       default cache: {@code ModelJars.open*}, {@code ModelLoadOptions} built without a cache
 *       directory;
 *   <li>descriptor resolution: {@code ModelJarRegistry.fromClasspath()} is not cached
 *       (ModelJarRegistry.java:45-46) and re-parses every marker's {@code registry.properties} on
 *       each call, reading {@code user.home} and {@code modeljars.home} in {@code
 *       PropertiesModelJarRegistry.expandPath} (PropertiesModelJarRegistry.java:279-287). That
 *       covers the marker-path route ({@code ModelJarInstaller.install(ModelJar)} installing to the
 *       descriptor's {@code localPath()}, as {@code ModelTokenizer.open} and the server's
 *       projection tokenizer do), an explicit {@code ModelLoadOptions.cacheDirectory(Path)}, and
 *       {@code ModelJarInstaller.install(descriptor, root)} with a descriptor from the registry.
 * </ul>
 *
 * <p>Out of scope: a {@code ModelJarDescriptor} a test builds by hand and installs to a path of its
 * own, and a raw {@code GgufParser.parse(Path)} of a file the test already has, neither of which
 * resolves a ModelJar.
 *
 * <p>Registered for the whole module through {@code META-INF/services}; inactive unless {@link
 * #TRAP_PROPERTY} is set, which only memory-server's {@code test} task does. A test that replaces
 * the system properties ({@code System.setProperties}) and so removes the trap is itself reported.
 */
public final class RealWeightsTrap implements TestExecutionListener {

  /** The cache path that cannot exist; set only by the shared {@code test} task. */
  public static final String TRAP_PROPERTY = "memory.test.realWeightsTrap";

  /** Where violations are appended, one line each. */
  public static final String VIOLATIONS_PROPERTY = "memory.test.realWeightsViolations";

  /** ModelJars' weights-cache property (ModelJarCache.CACHE_DIRECTORY_PROPERTY). */
  static final String CACHE_PROPERTY = "modeljars.cache";

  /** The properties descriptor resolution expands marker paths with. */
  static final Set<String> MARKER_PATH_PROPERTIES = Set.of("user.home", "modeljars.home");

  /** Where descriptor resolution reads them (PropertiesModelJarRegistry.expandPath). */
  static final String RESOLVER = "org.modeljars.PropertiesModelJarRegistry";

  private static final ThreadLocal<List<String>> EXPECTED = new ThreadLocal<>();

  /** The listener the installed properties report to. */
  private static volatile RealWeightsTrap active;

  private final Set<TestIdentifier> running = ConcurrentHashMap.newKeySet();
  private final Map<TestIdentifier, List<String>> reads = new ConcurrentHashMap<>();

  private final String trap;
  private final Path violations;

  public RealWeightsTrap() {
    this(System.getProperty(TRAP_PROPERTY), System.getProperty(VIOLATIONS_PROPERTY));
  }

  RealWeightsTrap(String trap, String violations) {
    this.trap = trap == null || trap.isBlank() ? null : trap;
    this.violations = violations == null || violations.isBlank() ? null : Path.of(violations);
  }

  @Override
  public void testPlanExecutionStarted(TestPlan plan) {
    if (trap != null) {
      active = this;
      if (!(System.getProperties() instanceof TrappedProperties)) {
        System.setProperties(new TrappedProperties(System.getProperties(), trap));
      }
    }
  }

  @Override
  public void executionStarted(TestIdentifier identifier) {
    running.add(identifier);
  }

  @Override
  public void executionFinished(TestIdentifier identifier, TestExecutionResult result) {
    running.remove(identifier);
    if (trap != null && !installed()) {
      // Something replaced the system properties, and with them the trap.
      reads
          .computeIfAbsent(identifier, k -> new CopyOnWriteArrayList<>())
          .add("System.setProperties replaced the trapped system properties");
      System.setProperties(new TrappedProperties(System.getProperties(), trap));
    }
    var seen = reads.remove(identifier);
    if (seen == null || seen.isEmpty() || violations == null) {
      return;
    }
    var line =
        identifier.getUniqueId()
            + " reached real model weights in the shared test JVM; tag it @Tag(\"real-weights\")"
            + " so it runs in realWeightsTest. First: "
            + seen.getFirst()
            + System.lineSeparator();
    try {
      Files.writeString(
          violations,
          line,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Runs {@code action} with the trap's reads on this thread counted here instead of against the
   * running test, for the trap's own self-test.
   *
   * @return how many times the weights cache was reached
   */
  static int expectingTrap(Runnable action) {
    var seen = new ArrayList<String>();
    EXPECTED.set(seen);
    try {
      action.run();
    } catch (RuntimeException | LinkageError expected) {
      // The trap makes every load fail; what matters is that it was reached.
    } finally {
      EXPECTED.remove();
    }
    return seen.size();
  }

  /** Whether the shared JVM's property reads go through the trap. */
  static boolean installed() {
    return System.getProperties() instanceof TrappedProperties;
  }

  /** A read of the cache property, from the installed properties. */
  static void reached(Supplier<String> where) {
    var expected = EXPECTED.get();
    if (expected != null) {
      expected.add(where.get());
      return;
    }
    var listener = active;
    if (listener != null) {
      listener.recordRead(where.get());
    }
  }

  /** Charges a read to every test and container running now. */
  void recordRead(String site) {
    for (var identifier : running) {
      reads.computeIfAbsent(identifier, k -> new CopyOnWriteArrayList<>()).add(site);
    }
  }

  /** Reads recorded against a test and not yet reported, for the self-test. */
  List<String> readsFor(TestIdentifier identifier) {
    return reads.getOrDefault(identifier, List.of());
  }

  /** The system properties, with ModelJars' cache root answered by the trap and recorded. */
  static final class TrappedProperties extends Properties {
    private final String trap;

    TrappedProperties(Properties original, String trap) {
      this.trap = trap;
      putAll(original);
    }

    @Override
    public String getProperty(String key) {
      if (CACHE_PROPERTY.equals(key)) {
        reached(() -> key + " read at " + caller());
        return trap;
      }
      if (MARKER_PATH_PROPERTIES.contains(key) && resolvingDescriptor()) {
        reached(() -> key + " read resolving a ModelJar at " + caller());
        return trap;
      }
      return super.getProperty(key);
    }

    @Override
    public String getProperty(String key, String defaultValue) {
      if (CACHE_PROPERTY.equals(key)
          || (MARKER_PATH_PROPERTIES.contains(key) && resolvingDescriptor())) {
        return getProperty(key);
      }
      return super.getProperty(key, defaultValue);
    }

    /** Whether the read comes straight from ModelJars' descriptor resolution. */
    private static boolean resolvingDescriptor() {
      return StackWalker.getInstance()
          .walk(
              frames ->
                  frames
                      .dropWhile(
                          f ->
                              f.getClassName().equals(TrappedProperties.class.getName())
                                  || f.getClassName().startsWith("java."))
                      .findFirst()
                      .map(f -> f.getClassName().equals(RESOLVER))
                      .orElse(false));
    }

    private static String caller() {
      return StackWalker.getInstance()
          .walk(
              frames ->
                  frames
                      .dropWhile(f -> !f.getClassName().startsWith("org.modeljars"))
                      .limit(6)
                      .map(
                          f -> f.getClassName() + "." + f.getMethodName() + ":" + f.getLineNumber())
                      .collect(Collectors.joining(" <- ")));
    }
  }
}
