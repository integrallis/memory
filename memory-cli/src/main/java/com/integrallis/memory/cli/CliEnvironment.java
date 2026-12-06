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

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * Everything the CLI reads from the process it runs in, passed in rather than reached for, so an
 * in-process test and the real entry point run the same code.
 *
 * @param variables the environment variables
 * @param userHome the user's home directory, under which {@code .memory} is the default home
 * @param osUser the operating-system user name, the default memory user
 * @param out where documents go
 * @param err where errors and diagnostics go
 * @param embedders the embedder an embedded store embeds with
 * @param rerankers the reranker an embedded store reranks with when rerank is on (#468)
 */
public record CliEnvironment(
    Map<String, String> variables,
    Path userHome,
    String osUser,
    PrintStream out,
    PrintStream err,
    EmbedderSource embedders,
    RerankerSource rerankers) {

  /** The variable naming the CLI's home directory: profiles, and the default store. */
  public static final String HOME_VARIABLE = "MEMORY_HOME";

  public CliEnvironment {
    variables = Map.copyOf(variables);
    Objects.requireNonNull(userHome, "userHome");
    Objects.requireNonNull(osUser, "osUser");
    Objects.requireNonNull(out, "out");
    Objects.requireNonNull(err, "err");
    Objects.requireNonNull(embedders, "embedders");
    Objects.requireNonNull(rerankers, "rerankers");
  }

  /**
   * An environment whose embedded store reranks, when rerank is on, with the shipped default model.
   *
   * @param variables the environment variables
   * @param userHome the user's home directory
   * @param osUser the operating-system user name
   * @param out where documents go
   * @param err where errors and diagnostics go
   * @param embedders the embedder an embedded store embeds with
   */
  public CliEnvironment(
      Map<String, String> variables,
      Path userHome,
      String osUser,
      PrintStream out,
      PrintStream err,
      EmbedderSource embedders) {
    this(variables, userHome, osUser, out, err, embedders, RerankerSource.modelJars());
  }

  /**
   * An environment whose embedded store embeds, and reranks when rerank is on, with the shipped
   * default models.
   *
   * @param variables the environment variables
   * @param userHome the user's home directory
   * @param osUser the operating-system user name
   * @param out where documents go
   * @param err where errors and diagnostics go
   */
  public CliEnvironment(
      Map<String, String> variables,
      Path userHome,
      String osUser,
      PrintStream out,
      PrintStream err) {
    this(variables, userHome, osUser, out, err, EmbedderSource.modelJars());
  }

  /** The running process's environment, home, user and standard streams. */
  public static CliEnvironment system() {
    return new CliEnvironment(
        System.getenv(),
        Path.of(System.getProperty("user.home")),
        System.getProperty("user.name", "user"),
        System.out,
        System.err);
  }

  /**
   * The CLI's home: {@code $MEMORY_HOME} when set, else {@code ~/.memory}. Profiles live under it,
   * and so does the default store.
   */
  public Path home() {
    var named = variables.get(HOME_VARIABLE);
    return named == null || named.isBlank()
        ? userHome.resolve(".memory")
        : Path.of(named).toAbsolutePath();
  }
}
