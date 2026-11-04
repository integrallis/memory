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
package com.integrallis.memory.cli;

/**
 * The {@code memory} entry point with the tests' stub embedder in place of the model, for
 * child-process tests of commands that embed: the process, its flags and its streams are real, and
 * no weights are loaded.
 */
public final class StubEmbedderMain {

  private StubEmbedderMain() {}

  /**
   * Runs the command line as {@link MemoryCliMain} does, embedding with {@link
   * CliRun#STUB_EMBEDDER}.
   *
   * @param args the command line
   */
  public static void main(String[] args) {
    var system = CliEnvironment.system();
    System.exit(
        MemoryCli.run(
            new CliEnvironment(
                system.variables(),
                system.userHome(),
                system.osUser(),
                system.out(),
                system.err(),
                CliRun.STUB_EMBEDDER),
            args));
  }
}
