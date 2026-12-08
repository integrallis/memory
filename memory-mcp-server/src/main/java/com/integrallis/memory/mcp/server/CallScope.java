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
package com.integrallis.memory.mcp.server;

import io.modelcontextprotocol.common.McpTransportContext;

/**
 * What {@link McpMemoryServer} puts in force around each tool call and resource read (#46). The SDK
 * may run a handler on a thread other than the one that received the request, and hands it the
 * request's {@link McpTransportContext}; a host whose caller resolution reads the current request
 * (memory-server's credential identity) re-establishes that request here for the length of the
 * call.
 */
@FunctionalInterface
public interface CallScope {

  /** Nothing to put in force: a stdio process is bound to its one user. */
  CallScope NONE = context -> () -> {};

  /**
   * Puts the call's context in force on this thread.
   *
   * @param context the transport context the SDK handed the handler
   * @return what restores the thread when the call ends
   */
  Entered enter(McpTransportContext context);

  /** The scope of one call; closing it restores the thread. */
  @FunctionalInterface
  interface Entered {
    /** Restores the thread. */
    void close();
  }
}
