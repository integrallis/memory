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
package com.integrallis.memory.langchain4j;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

/**
 * #349 review r9 (P3): the adapter starts no thread of its own. A JVM-wide sweeper thread kept the
 * class loader of every application that built a provider reachable after it was undeployed (a web
 * application, a development-time restart); sweeps are now driven by the application's operations
 * and, optionally, by its own scheduler.
 */
class NoSweeperThreadTest {

  @Test
  void anUndeployedApplicationsClassLoaderIsCollectedAndNoThreadIsStarted() throws Exception {
    var threadsBefore = Thread.getAllStackTraces().keySet();
    var urls = new ArrayList<URL>();
    for (var entry : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
      urls.add(Path.of(entry).toUri().toURL());
    }
    var refs = new ArrayList<WeakReference<ClassLoader>>();
    for (var i = 0; i < 3; i++) {
      refs.add(deployAndUndeploy(urls));
    }
    for (var i = 0; i < 100 && refs.stream().anyMatch(r -> r.get() != null); i++) {
      System.gc();
      Thread.sleep(50);
    }

    assertThat(refs).allMatch(r -> r.get() == null);
    assertThat(Thread.getAllStackTraces().keySet())
        .filteredOn(thread -> !threadsBefore.contains(thread))
        .noneMatch(thread -> thread.getName().startsWith("memory-"));
  }

  private static WeakReference<ClassLoader> deployAndUndeploy(ArrayList<URL> urls)
      throws Exception {
    var loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
    var previous = Thread.currentThread().getContextClassLoader();
    Thread.currentThread().setContextClassLoader(loader); // as a servlet container does
    try {
      var app =
          (Runnable)
              loader
                  .loadClass(UndeployedApplication.class.getName())
                  .getConstructor()
                  .newInstance();
      app.run();
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
    loader.close();
    return new WeakReference<>(loader);
  }
}
