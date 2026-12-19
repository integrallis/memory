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

import org.jline.terminal.Terminal;

/** Interrupts a running command on its own thread; never leaves work running behind the prompt. */
final class ShellInterrupts implements AutoCloseable {
  private final Terminal terminal;
  private final Thread owner = Thread.currentThread();
  private final Terminal.SignalHandler previous;
  private boolean active;
  private boolean requested;

  ShellInterrupts(Terminal terminal) {
    this.terminal = terminal;
    previous = terminal.handle(Terminal.Signal.INT, this::interrupt);
  }

  synchronized void begin() {
    active = true;
    requested = false;
  }

  synchronized boolean end() {
    active = false;
    var cancelled = requested;
    requested = false;
    if (cancelled) {
      // Only consume the interrupt this handler sent, after the command has unwound.
      Thread.interrupted();
    }
    return cancelled;
  }

  private void interrupt(Terminal.Signal signal) {
    synchronized (this) {
      if (active) {
        requested = true;
        owner.interrupt();
        return;
      }
    }
    previous.handle(signal);
  }

  @Override
  public void close() {
    terminal.handle(Terminal.Signal.INT, previous);
  }
}
