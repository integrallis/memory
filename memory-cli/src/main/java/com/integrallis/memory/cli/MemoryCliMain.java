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

/** The {@code memory} executable: runs {@link MemoryCli} on the process and exits with its code. */
public final class MemoryCliMain {

  private MemoryCliMain() {}

  /**
   * Runs the command line and exits with its {@link ExitCode}.
   *
   * @param args the command line
   */
  public static void main(String[] args) {
    System.exit(MemoryCli.run(CliEnvironment.system(), args));
  }
}
