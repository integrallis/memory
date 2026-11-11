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
package com.integrallis.memory.store.embedded;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One writer at a time on an embedded store, shared by the facade and CLI (#249).
 *
 * <p>An operating-system lock on {@value #FILE} in the store directory, held for the whole of a
 * facade or embedded command, including reads whose startup maintenance can write. A second open,
 * in this process or another, is refused at once with a message naming the lock file; nothing
 * waits. The lock is the operating system's, so a writer that dies releases it and no stale lock
 * file has to be cleaned up. Nothing is written into the file, so a command that changes nothing in
 * the store (a recall without {@code --touch}) leaves every file in it byte-identical.
 *
 * <p>This is deliberately not a multi-writer design: the record log, the journal and the vector
 * index are each written by one process, and concurrent use belongs to memory-server.
 */
public final class StoreDirectoryLock implements AutoCloseable {

  /** The lock file, inside the store directory. */
  public static final String FILE = "writer.lock";

  /**
   * Lock files held by this process. Checked before a channel is opened, because on POSIX systems
   * closing any channel on a file releases every lock the process holds on it (the {@link FileLock}
   * documentation warns of this): a refused second writer in the same process closing its channel
   * would otherwise silently drop the first writer's lock.
   */
  private static final Set<Path> HELD = ConcurrentHashMap.newKeySet();

  private final Path file;
  private final FileChannel channel;
  private final FileLock lock;
  private final java.util.concurrent.atomic.AtomicBoolean closed =
      new java.util.concurrent.atomic.AtomicBoolean();

  private StoreDirectoryLock(Path file, FileChannel channel, FileLock lock) {
    this.file = file;
    this.channel = channel;
    this.lock = lock;
  }

  /**
   * Takes the store's writer lock.
   *
   * @param store the store directory, created when absent
   * @return the held lock; closing it releases the lock
   * @throws BusyException when another writer holds it
   */
  public static StoreDirectoryLock acquire(Path store) {
    final Path file;
    try {
      java.nio.file.Files.createDirectories(store);
      // Resolve directory aliases before HELD: opening and closing a second channel through a
      // symlink would release this process's original POSIX lock.
      file = store.toRealPath().resolve(FILE);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot resolve the store directory " + store, e);
    }
    if (!HELD.add(file)) {
      throw refusal(store, file);
    }
    try {
      return lock(store, file);
    } catch (RuntimeException e) {
      HELD.remove(file);
      throw e;
    }
  }

  private static StoreDirectoryLock lock(Path store, Path file) {
    FileChannel channel;
    try {
      channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot open the store lock " + file, e);
    }
    FileLock lock;
    try {
      lock = channel.tryLock();
    } catch (OverlappingFileLockException heldInThisProcess) {
      // HELD makes this unreachable through acquire; kept so the answer is the same if not.
      lock = null;
    } catch (IOException e) {
      closeQuietly(channel);
      throw new UncheckedIOException("cannot lock " + file, e);
    }
    if (lock == null) {
      closeQuietly(channel);
      throw refusal(store, file);
    }
    return new StoreDirectoryLock(file, channel, lock);
  }

  private static BusyException refusal(Path store, Path file) {
    return new BusyException(
        "the store "
            + store
            + " is open for writing by another memory process (it holds the lock on "
            + file
            + "). An embedded store takes one writer at a time: wait for that command to"
            + " finish, or serve the store from memory-server for concurrent use.");
  }

  /** Another writer owns the directory; retry after it closes, or use memory-server. */
  public static final class BusyException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private BusyException(String message) {
      super(message);
    }
  }

  private static void closeQuietly(FileChannel channel) {
    try {
      channel.close();
    } catch (IOException ignored) {
      // Nothing was locked through it.
    }
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    try {
      lock.release();
    } catch (IOException e) {
      // Closing the channel below releases it as well.
    } finally {
      closeQuietly(channel);
      HELD.remove(file);
    }
  }
}
