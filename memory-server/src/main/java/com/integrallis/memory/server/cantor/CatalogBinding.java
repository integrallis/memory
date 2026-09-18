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
package com.integrallis.memory.server.cantor;

import com.integrallis.memory.core.codec.StructuredCodec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Binds deployment aliases and inverse directions to the journal's existing physical directory. */
public final class CatalogBinding {
  private CatalogBinding() {}

  /**
   * Requires the caller to hold the guarded journal's process lease for this existing directory. An
   * exact existing binding is read without rewrite; malformed or changed bindings stop startup. The
   * digest detects configuration drift, not malicious replacement of the protected store.
   */
  public static synchronized String bind(Path directory, CantorCatalog catalog) {
    Objects.requireNonNull(directory, "directory");
    Objects.requireNonNull(catalog, "catalog");
    if (!directory.isAbsolute() || !Files.isDirectory(directory))
      throw new IllegalArgumentException(
          "Catalog binding requires the existing absolute journal directory");
    String digest = schemaSha256(catalog);
    String expected =
        "{\"format\":\"cantor-catalog-binding-v1\",\"schema_sha256\":\"" + digest + "\"}\n";
    Path file = directory.resolve("cantor-catalog.json");
    try {
      if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
            || !Files.readString(file, StandardCharsets.UTF_8).equals(expected))
          throw new IllegalStateException(
              "Persisted catalog binding is malformed or differs; explicit migration required");
        return digest;
      }
      // The directory may have just been created by GuardedSessions. Persist its own entry before
      // acknowledging the binding, then persist the new marker's directory entry after its bytes.
      forceDirectory(directory);
      if (directory.getParent() != null) forceDirectory(directory.getParent());
      try (var output =
          FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        var bytes = ByteBuffer.wrap(expected.getBytes(StandardCharsets.UTF_8));
        while (bytes.hasRemaining()) output.write(bytes);
        output.force(true);
      }
      forceDirectory(directory);
      return digest;
    } catch (IOException error) {
      throw new UncheckedIOException(
          "Catalog binding could not be persisted; inspect before restart", error);
    }
  }

  public static String schemaSha256(CantorCatalog catalog) {
    return digest(StructuredCodec.encode(catalog.schema()));
  }

  private static void forceDirectory(Path directory) throws IOException {
    try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
      channel.force(true);
    }
  }

  private static String digest(String source) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("JVM lacks SHA-256", error);
    }
  }
}
