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

import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClasspathRoots;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Which test classes carry the real-weights tag, as JUnit itself resolves it: inherited from a
 * superclass, carried by a {@code @Nested} class's enclosing class, through a meta-annotation, or
 * spelled with {@code value =} or a constant. {@code realWeightsTest} builds its class filter from
 * this list, and {@code test} excludes the same tag through the same engine, so the two tasks
 * cannot disagree about a class.
 *
 * <p>Usage: {@code RealWeightsDiscovery <out-file> <test-classes-dir>...}; writes one binary class
 * name per line, sorted.
 */
public final class RealWeightsDiscovery {

  public static final String TAG = "real-weights";

  private RealWeightsDiscovery() {}

  public static void main(String[] args) throws IOException {
    var roots = Arrays.stream(args).skip(1).map(Path::of).collect(Collectors.toSet());
    var classes = discover(roots);
    Files.write(Path.of(args[0]), classes);
  }

  /** Every class JUnit runs at least one real-weights test from, under the given roots. */
  public static Set<String> discover(Set<Path> roots) {
    var request =
        LauncherDiscoveryRequestBuilder.request()
            .selectors(selectClasspathRoots(roots))
            .filters(TagFilter.includeTags(TAG))
            .build();
    var plan = LauncherFactory.create().discover(request);
    var classes = new TreeSet<String>();
    for (var root : plan.getRoots()) {
      for (var identifier : plan.getDescendants(root)) {
        if (identifier.isTest()) {
          classes.add(owner(plan, identifier));
        }
      }
    }
    return classes;
  }

  /** The class a test method belongs to, as the test's source names it. */
  private static String owner(TestPlan plan, TestIdentifier test) {
    var source = test.getSource().orElse(null);
    if (source instanceof MethodSource method) {
      return method.getClassName();
    }
    if (source instanceof ClassSource type) {
      return type.getClassName();
    }
    return plan.getParent(test).map(parent -> owner(plan, parent)).orElse(test.getUniqueId());
  }
}
