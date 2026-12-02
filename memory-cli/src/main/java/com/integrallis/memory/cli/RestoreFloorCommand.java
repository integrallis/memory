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

import com.integrallis.memory.store.vectors.ObjectStoreFloor;
import com.integrallis.vectors.storage.backend.LocalFileStorageBackend;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * {@code memory restore-floor}: a point-in-time copy of an object-store floor (#61). Without {@code
 * --generation} it lists the generations the floor retains; with {@code --generation} and {@code
 * --target} it writes that generation's records, sessions and attachments, with the newest erasure
 * ledger, into an empty directory, which {@code memory --store DIR} then reads as it reads any
 * store: a recall there answers as the scope stood at that generation, and the newest ledger's
 * restore guard re-erases anything erased since. The floor is only read: nothing in the bucket
 * changes and no writer is displaced.
 *
 * <p>Reads a {@code local-file} floor ({@code memory.server.storage.backend=local-file}). An S3
 * floor is read in code with {@code ObjectStoreFloor.restoreAt} over an {@code S3StorageBackend};
 * the CLI does not carry the AWS SDK.
 */
@Command(
    name = "restore-floor",
    mixinStandardHelpOptions = true,
    versionProvider = MemoryCli.Version.class,
    description = "List an object-store floor's generations, or copy one into an empty store.")
final class RestoreFloorCommand extends SubCommand {

  @Option(
      names = "--bucket-path",
      paramLabel = "DIR",
      required = true,
      description = "The local-file floor's root (memory.server.storage.path).")
  String bucketPath;

  @Option(
      names = "--prefix",
      paramLabel = "PREFIX",
      description = "The scope's key prefix (default: memory/, as memory.server.storage.prefix).")
  String prefix = "memory/";

  @Option(
      names = "--generation",
      paramLabel = "N",
      description = "The generation to copy; omitted, the retained generations are listed.")
  Long generation;

  @Option(
      names = "--target",
      paramLabel = "DIR",
      description = "An empty directory to copy the generation into, then read with --store.")
  String target;

  @Override
  CliDocument execute(Invocation invocation) {
    if (generation != null && target == null) {
      throw new CliException(ExitCode.USAGE, "--generation needs --target DIR");
    }
    LocalFileStorageBackend backend;
    try {
      backend = new LocalFileStorageBackend(Path.of(bucketPath));
    } catch (IOException e) {
      throw new CliException(ExitCode.ERROR, "cannot open " + bucketPath + ": " + e.getMessage());
    }
    var fields = new LinkedHashMap<String, Object>();
    fields.put("prefix", prefix);
    if (generation == null) {
      var generations = ObjectStoreFloor.retainedGenerations(backend, prefix);
      fields.put("generations", generations);
      return CliDocument.of(
          "floor",
          fields,
          generations.isEmpty()
              ? "no floor under " + prefix
              : "retained generations: " + generations);
    }
    try {
      var restored = ObjectStoreFloor.restoreAt(backend, prefix, generation, Path.of(target));
      fields.putAll(restored);
      fields.put("target", target);
      return CliDocument.of(
          "floor",
          fields,
          "generation "
              + generation
              + " copied into "
              + target
              + " (ledger from generation "
              + restored.get("ledgerGeneration")
              + "); read it with: memory --store "
              + target);
    } catch (IllegalArgumentException | IllegalStateException e) {
      throw new CliException(ExitCode.USAGE, e.getMessage());
    }
  }
}
