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
 * JVM that tried to reach real model weights, whatever route it took and whatever it then did with
 * the failure.
 *
 * <p>The hook is the lowest point every ModelJars load passes: the weights cache root, which
 * ModelJars reads from the {@code modeljars.cache} system property on every resolution ({@code
 * ModelJarCache.CACHE_DIRECTORY_PROPERTY}, {@code ModelJarCache.defaultDirectory()}, modeljars-core
 * 0.1.86, ModelJarCache.java:25 and 41-42). In the shared JVM that property is read through {@link
 * TrappedProperties}, which records the test running at the time and answers with a path below a
 * regular file, so the load fails before any download ({@code ModelJarInstaller.install} creates
 * the bundle directory first, ModelJarInstaller.java:218).
 *
 * <p>Registered for the whole module through {@code META-INF/services}; inactive unless {@link
 * #TRAP_PROPERTY} is set, which only memory-server's {@code test} task does.
 */
public final class RealWeightsTrap implements TestExecutionListener {

  /** The cache path that cannot exist; set only by the shared {@code test} task. */
  public static final String TRAP_PROPERTY = "memory.test.realWeightsTrap";

  /** Where violations are appended, one line each. */
  public static final String VIOLATIONS_PROPERTY = "memory.test.realWeightsViolations";

  /** ModelJars' weights-cache property (ModelJarCache.CACHE_DIRECTORY_PROPERTY). */
  static final String CACHE_PROPERTY = "modeljars.cache";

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
    var seen = reads.remove(identifier);
    if (seen == null || seen.isEmpty() || violations == null) {
      return;
    }
    var line =
        identifier.getUniqueId()
            + " reached real model weights in the shared test JVM; tag it @Tag(\"real-weights\")"
            + " so it runs in realWeightsTest. First read of "
            + CACHE_PROPERTY
            + ": "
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
  public static int expectingTrap(Runnable action) {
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
  public static boolean installed() {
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
        reached(TrappedProperties::caller);
        return trap;
      }
      return super.getProperty(key);
    }

    @Override
    public String getProperty(String key, String defaultValue) {
      if (CACHE_PROPERTY.equals(key)) {
        return getProperty(key);
      }
      return super.getProperty(key, defaultValue);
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
