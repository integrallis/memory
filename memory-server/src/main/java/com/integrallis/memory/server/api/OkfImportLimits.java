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
package com.integrallis.memory.server.api;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * How large one OKF import may be (#454 review): {@code memory.server.okf.max-files} files and
 * {@code memory.server.okf.max-bytes} bytes of text (UTF-8, summed over the files). Every concept
 * is embedded and admitted under the store's write lock, so an unbounded request holds the store
 * for as long as its sender likes. Checked before anything is written; the import route answers 413
 * with the limit's name. One bean read by the route and by {@code /api/v1/config}, so the two
 * cannot disagree.
 */
@Component
public class OkfImportLimits {

  /** Thrown when a bundle exceeds a limit; the route answers 413. */
  public static final class TooLargeException extends RuntimeException {
    @java.io.Serial private static final long serialVersionUID = 1L;

    TooLargeException(String message) {
      super(message);
    }
  }

  private final int maxFiles;
  private final long maxBytes;

  public OkfImportLimits(
      @Value("${memory.server.okf.max-files:1000}") int maxFiles,
      @Value("${memory.server.okf.max-bytes:10000000}") long maxBytes) {
    if (maxFiles <= 0 || maxBytes <= 0) {
      throw new IllegalArgumentException(
          "memory.server.okf.max-files and max-bytes must be positive: "
              + maxFiles
              + ", "
              + maxBytes);
    }
    this.maxFiles = maxFiles;
    this.maxBytes = maxBytes;
  }

  public int maxFiles() {
    return maxFiles;
  }

  public long maxBytes() {
    return maxBytes;
  }

  /** Refuses a bundle over either limit, naming it; checked before anything is written. */
  void requireWithin(Map<String, String> files) {
    if (files.size() > maxFiles) {
      throw new TooLargeException(
          "the bundle has "
              + files.size()
              + " files, more than memory.server.okf.max-files ("
              + maxFiles
              + "); nothing was imported");
    }
    long bytes = 0;
    for (var file : files.entrySet()) {
      // A path's bytes count as its text's do (#469 review): names are what the request carries.
      bytes += file.getKey().getBytes(StandardCharsets.UTF_8).length;
      bytes +=
          file.getValue() == null ? 0 : file.getValue().getBytes(StandardCharsets.UTF_8).length;
      if (bytes > maxBytes) {
        throw new TooLargeException(
            "the bundle is larger than memory.server.okf.max-bytes ("
                + maxBytes
                + " bytes); nothing was imported");
      }
    }
  }
}
