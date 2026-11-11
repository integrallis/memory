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

import com.integrallis.memory.store.embedded.StoreDirectoryLock;
import java.nio.file.Path;

/** Adapts the shared directory lock's refusal to the CLI's BUSY exit status. */
final class StoreLock implements AutoCloseable {
  static final String FILE = StoreDirectoryLock.FILE;
  private final StoreDirectoryLock delegate;

  private StoreLock(StoreDirectoryLock delegate) {
    this.delegate = delegate;
  }

  static StoreLock acquire(Path store) {
    try {
      return new StoreLock(StoreDirectoryLock.acquire(store));
    } catch (StoreDirectoryLock.BusyException busy) {
      throw new CliException(ExitCode.BUSY, busy.getMessage(), busy);
    }
  }

  @Override
  public void close() {
    delegate.close();
  }
}
