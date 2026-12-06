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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * A projection directory on this machine, as {@code memory sync} reads and writes it in remote mode
 * (#15): the files a projection holds are the {@code .md} files at its root and under {@code
 * history/}, not starting with {@code .} (a render's temporary files). Anything else in the
 * directory is refused, as the embedded write path refuses it, so the two modes agree on what a
 * projection is.
 */
final class ProjectionFiles {

  private ProjectionFiles() {}

  /**
   * The projection's files, relative path to text; empty when {@code dir} does not exist.
   *
   * @throws CliException conflict when {@code dir} holds a file or directory a projection does not
   */
  static SortedMap<String, String> read(Path dir) {
    var out = new TreeMap<String, String>();
    if (!Files.exists(dir)) {
      return out;
    }
    if (!Files.isDirectory(dir)) {
      throw new CliException(ExitCode.CONFLICT, dir + " is not a directory");
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      for (var file : walk.filter(p -> !p.equals(dir)).sorted().toList()) {
        var rel = dir.relativize(file).toString().replace('\\', '/');
        if (Files.isDirectory(file)) {
          if (!rel.equals("history")) {
            throw notAProjection(dir, "a directory", rel);
          }
          continue;
        }
        var name = rel.substring(rel.lastIndexOf('/') + 1);
        var depthOk = !rel.contains("/") || (rel.startsWith("history/") && rel.indexOf('/', 8) < 0);
        if (depthOk && name.startsWith(".") && name.endsWith(".md.tmp")) {
          continue;
        }
        if (!depthOk || !name.endsWith(".md") || name.startsWith(".")) {
          throw notAProjection(dir, "a file", rel);
        }
        out.put(rel, Files.readString(file, StandardCharsets.UTF_8));
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the projection at " + dir, e);
    }
    return out;
  }

  /**
   * Makes {@code dir} hold exactly {@code files}: each written where its bytes differ, and every
   * projection file not among them removed.
   */
  static void mirror(Path dir, SortedMap<String, String> files) {
    try {
      Files.createDirectories(dir.resolve("history"));
      for (var stale : read(dir).keySet()) {
        if (!files.containsKey(stale)) {
          Files.delete(dir.resolve(stale));
        }
      }
      for (var file : files.entrySet()) {
        var target = dir.resolve(file.getKey()).normalize();
        if (!target.startsWith(dir.normalize())) {
          throw new CliException(
              ExitCode.ERROR,
              "the server answered a path outside the projection: " + file.getKey());
        }
        var bytes = file.getValue().getBytes(StandardCharsets.UTF_8);
        if (Files.exists(target) && java.util.Arrays.equals(Files.readAllBytes(target), bytes)) {
          continue;
        }
        var parent = target.getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }
        Files.write(target, bytes);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write the projection at " + dir, e);
    }
  }

  /**
   * A digest of the projection's files, the state a watcher compares: it changes when a file is
   * added, removed or edited, and not when nothing did. Empty text for a directory not there.
   */
  static String state(Path dir) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var file : read(dir).entrySet()) {
        digest.update(file.getKey().getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(file.getValue().getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required of every JVM", e);
    }
  }

  private static CliException notAProjection(Path dir, String what, String rel) {
    return new CliException(
        ExitCode.CONFLICT, dir + " holds " + what + " a projection does not write: " + rel);
  }
}
