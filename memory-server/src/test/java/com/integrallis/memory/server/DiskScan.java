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
package com.integrallis.memory.server;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipInputStream;

/**
 * Finds a string in the raw bytes of every regular file under a directory (#317), whatever the file
 * is: logs, index segments, sidecars, temporary and backup files alike.
 *
 * <p>Searched as UTF-8 (which also covers the JSON and length-prefixed logs, since the test strings
 * hold nothing those formats escape), UTF-16 in both byte orders, Base64 at each of the three
 * alignments, and, for a file that is gzip or zip, its decompressed bytes in the same encodings.
 */
final class DiskScan {

  private DiskScan() {}

  /** Every regular file under {@code root}, relative to it, so a report names what was scanned. */
  static List<String> files(Path root) {
    for (var attempt = 1; ; attempt++) {
      try (var files = Files.walk(root)) {
        return files
            .filter(Files::isRegularFile)
            .map(file -> root.relativize(file).toString())
            .sorted()
            .toList();
      } catch (IOException | UncheckedIOException e) {
        if (attempt == ATTEMPTS) {
          throw e instanceof UncheckedIOException u ? u : new UncheckedIOException((IOException) e);
        }
        pause(attempt);
      }
    }
  }

  /**
   * How many times a walk is retried, and how long each retry waits. Ten back-to-back retries were
   * not enough: the pruner deletes a burst of retired generation directories, and ten walks started
   * inside the burst all met a vanished file (main run 43720651997, PR #423's run 45437482835). A
   * growing pause lets the burst end; the total wait is a few seconds, not minutes.
   */
  private static final int ATTEMPTS = 30;

  private static void pause(int attempt) {
    try {
      Thread.sleep(Math.min(500L, 25L * attempt));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while waiting for the data directory to settle");
    }
  }

  /**
   * Each hit as {@code <relative path> (<encoding>)}; empty when the string is nowhere.
   *
   * <p>A file can vanish while the directory is walked (vectors' pruner deletes retired generation
   * directories on its own thread), so a scan that meets one is run again from the start, up to ten
   * times: every scan that returns read every file that existed throughout it.
   */
  static List<String> find(Path root, String needle) {
    for (var attempt = 1; ; attempt++) {
      try {
        return findOnce(root, needle);
      } catch (UncheckedIOException e) {
        var vanished =
            e.getCause() instanceof java.nio.file.NoSuchFileException
                || e.getCause() instanceof java.nio.file.NotDirectoryException;
        if (!vanished || attempt == ATTEMPTS) {
          throw e;
        }
        pause(attempt);
      }
    }
  }

  private static List<String> findOnce(Path root, String needle) {
    var hits = new ArrayList<String>();
    if (!Files.exists(root)) {
      return hits;
    }
    try (var files = Files.walk(root)) {
      for (var file : files.filter(Files::isRegularFile).sorted().toList()) {
        var bytes = Files.readAllBytes(file);
        var name = root.relativize(file).toString();
        scan(bytes, needle, name, hits);
        if (bytes.length > 2 && (bytes[0] & 0xff) == 0x1f && (bytes[1] & 0xff) == 0x8b) {
          try (var in = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            scan(in.readAllBytes(), needle, name + " gunzipped", hits);
          } catch (IOException unreadable) {
            // Not gzip after all; the raw scan above stands.
          }
        }
        if (bytes.length > 2 && bytes[0] == 'P' && bytes[1] == 'K') {
          try (var in = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
              scan(in.readAllBytes(), needle, name + "!" + entry.getName(), hits);
            }
          } catch (IOException unreadable) {
            // Not a zip after all; the raw scan above stands.
          }
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return hits;
  }

  private static void scan(byte[] bytes, String needle, String name, List<String> hits) {
    for (var charset :
        List.<Charset>of(
            StandardCharsets.UTF_8, StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE)) {
      if (contains(bytes, needle.getBytes(charset))) {
        hits.add(name + " (" + charset.name() + ")");
      }
    }
    var utf8 = needle.getBytes(StandardCharsets.UTF_8);
    for (var shift = 0; shift < 3; shift++) {
      // Base64 of the needle preceded by `shift` bytes, minus the characters those bytes and the
      // final partial group touch: what any Base64 text containing the needle must contain.
      var padded = new byte[shift + utf8.length];
      System.arraycopy(utf8, 0, padded, shift, utf8.length);
      var encoded = Base64.getEncoder().withoutPadding().encodeToString(padded);
      var start = shift == 0 ? 0 : (shift * 8 + 5) / 6;
      var end = encoded.length() - 2;
      if (end - start > 8
          && contains(bytes, encoded.substring(start, end).getBytes(StandardCharsets.US_ASCII))) {
        hits.add(name + " (base64)");
        break;
      }
    }
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    outer:
    for (var i = 0; i + needle.length <= haystack.length; i++) {
      for (var j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }
}
