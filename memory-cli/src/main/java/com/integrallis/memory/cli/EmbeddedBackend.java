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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * A store directory in this process: no server, no daemon.
 *
 * <p>The memory verbs will open the {@code Memory} facade over this directory ({@code
 * Memory.builder().persistentIn(store)}) and call it with the settings' principal, as the MCP
 * server does. No C0 command reads or writes memories, so in this phase the backend only describes
 * the directory, and it never creates it: reading the configuration must not write.
 */
final class EmbeddedBackend implements Backend {

  private final Path store;

  EmbeddedBackend(Path store) {
    this.store = Objects.requireNonNull(store, "store");
  }

  @Override
  public String mode() {
    return "embedded";
  }

  @Override
  public String location() {
    return store.toString();
  }

  @Override
  public SortedMap<String, String> reported() {
    var reported = new TreeMap<String, String>();
    reported.put("build", MemoryCli.version());
    reported.put("persistence", store.toString());
    reported.put("storeExists", String.valueOf(Files.isDirectory(store)));
    return reported;
  }

  @Override
  public void close() {
    // Nothing is open in this phase.
  }
}
