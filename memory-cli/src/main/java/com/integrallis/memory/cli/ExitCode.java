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

import com.integrallis.memory.api.admission.StaleWriteException;
import com.integrallis.memory.api.review.ResolutionRefusedException;
import com.integrallis.memory.security.SecuredMemoryStore;
import picocli.CommandLine;

/**
 * The process exit codes, part of the machine contract: a script branches on these, so they are
 * fixed, listed by {@code memory schema}, and tested.
 */
public enum ExitCode {
  /** The command did what it was asked. */
  OK(0, "success"),
  /** Anything not covered below, including a server that cannot be reached. */
  ERROR(1, "error, including a server that cannot be reached"),
  /** The command line is invalid: an unknown command or option, a bad value, two backends. */
  USAGE(2, "usage: unknown command or option, invalid value, two backends"),
  /** Refused by policy: access, a read-only attachment, agent isolation, write authority. */
  REFUSED(3, "refused by policy: access, read-only attachment, isolation, authority"),
  /** A stale content hash, or a target that already exists. */
  CONFLICT(4, "conflict: stale content hash, or the target already exists"),
  /** A quality gate failed. Reserved for the gate commands; nothing returns it yet. */
  GATE_FAILED(5, "a quality gate failed (reserved; no command returns it yet)"),
  /** The named memory, profile or resource does not exist. */
  NOT_FOUND(6, "not found: no such memory, profile or resource"),
  /**
   * The embedded store is locked by another writer (#199). Nothing was done; the same command can
   * be retried once that writer finishes. Distinct from {@link #ERROR} so a script can tell "busy,
   * retry" from a failure.
   */
  BUSY(7, "busy: the store is locked by another writer; retry when it finishes"),
  /**
   * The API token would have gone over plain {@code http://} to a server that is not on this
   * machine's loopback interface (#253). Nothing was sent. Distinct from {@link #REFUSED}, which is
   * the store's policy, so a script can tell "fix the URL or the transport" from an access refusal.
   */
  INSECURE_TRANSPORT(
      8,
      "insecure transport: the API token would go over plain http to a non-loopback server;"
          + " nothing was sent");

  private final int code;
  private final String meaning;

  ExitCode(int code, String meaning) {
    this.code = code;
    this.meaning = meaning;
  }

  /** The process exit status. */
  public int code() {
    return code;
  }

  /** A short description, as the help and the schema print it. */
  public String meaning() {
    return meaning;
  }

  /**
   * The exit code a failure maps to. The library's policy refusals and stale-write conflicts are
   * recognised by type, so a refusal from the facade can never surface as a generic error.
   *
   * @param failure what was thrown
   * @return its exit code
   */
  public static ExitCode of(Throwable failure) {
    return switch (failure) {
      case CliException cli -> cli.exitCode();
      case CommandLine.ParameterException ignored -> USAGE;
      case SecuredMemoryStore.AccessDeniedException ignored -> REFUSED;
      case SecuredMemoryStore.ReadOnlyAttachmentException ignored -> REFUSED;
      case SecuredMemoryStore.AttachmentWideningException ignored -> REFUSED;
      case SecuredMemoryStore.MissingWriteAuthorityException ignored -> REFUSED;
      case SecuredMemoryStore.MissingScopeComponentException ignored -> REFUSED;
      case ResolutionRefusedException ignored -> REFUSED;
      case StaleWriteException ignored -> CONFLICT;
      default -> ERROR;
    };
  }
}
