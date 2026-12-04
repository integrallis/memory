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

import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * A leaf command: produces one document, which is written in the invocation's output format. A
 * failure is thrown, never printed here, so every command reports errors and exit codes the same
 * way ({@link MemoryCli}).
 *
 * <p>Annotated {@code @Command} with no attributes so picocli's annotation processor, which writes
 * the native image's reflection configuration (#409), accepts the {@code @Spec} field here; a
 * subclass's own {@code @Command} sets every attribute it uses.
 */
@Command
abstract class SubCommand implements Callable<Integer> {

  @Spec CommandSpec spec;

  /** The invocation, held by the root command. */
  Invocation invocation() {
    return ((MemoryCommand) spec.root().userObject()).invocation();
  }

  @Override
  public final Integer call() {
    var invocation = invocation();
    // An invalid format is a usage error before anything runs, not after a command has acted.
    invocation.outputFormat();
    invocation.write(execute(invocation));
    return ExitCode.OK.code();
  }

  /**
   * Runs the command.
   *
   * @param invocation the invocation
   * @return the document to write
   */
  abstract CliDocument execute(Invocation invocation);
}
