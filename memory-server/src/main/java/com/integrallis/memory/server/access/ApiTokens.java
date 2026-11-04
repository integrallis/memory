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
package com.integrallis.memory.server.access;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.EnumSet;
import java.util.regex.Pattern;

/**
 * Where the server's API token comes from (#187): {@code memory.server.token} when set, otherwise a
 * file the server writes once and reads on every later start.
 *
 * <p>The file is {@code <data-dir>/token}, or {@code ~/.memory/token} when there is no data
 * directory. It holds 256 bits from {@link SecureRandom}, base64url without padding, and is created
 * {@code 0600} (its directory {@code 0700} when this creates it). A file that group or others can
 * read is refused rather than used or silently tightened, the way ssh treats a private key: the
 * token in it may already have been read. Nothing here logs or formats the token itself.
 */
public final class ApiTokens {

  /** The file name, in the data directory or in {@code ~/.memory}. */
  public static final String FILE_NAME = "token";

  /** Bytes of randomness in a generated token: 256 bits. */
  static final int TOKEN_BYTES = 32;

  /**
   * The shortest token accepted from {@code memory.server.token}. A generated one is 43 base64url
   * characters; 32 keeps a hand-supplied token from being the weak link without dictating a format.
   */
  public static final int MIN_EXPLICIT_LENGTH = 32;

  /** Visible ASCII without space: a valid header value that survives a shell and a file. */
  private static final Pattern TOKEN_CHARS = Pattern.compile("[\\x21-\\x7E]+");

  private static final SecureRandom RANDOM = new SecureRandom();

  private ApiTokens() {}

  /**
   * A token and where it came from.
   *
   * @param token the token itself; never formatted by {@link #toString()}
   * @param source {@code memory.server.token}, {@code generated <file>} or {@code file <file>}
   */
  public record Resolved(String token, String source) {
    @Override
    public String toString() {
      return "Resolved[source=" + source + "]";
    }
  }

  /**
   * The token file's location.
   *
   * @param dataDir {@code memory.server.data-dir}; blank or null when there is none
   * @param userHome the home directory, for {@code ~/.memory/token}
   * @return the file
   */
  public static Path location(String dataDir, Path userHome) {
    return dataDir == null || dataDir.isBlank()
        ? userHome.resolve(".memory").resolve(FILE_NAME)
        : Path.of(dataDir).resolve(FILE_NAME);
  }

  /**
   * The token to require.
   *
   * @param explicit {@code memory.server.token}; blank when not set
   * @param file the token file, read or created when {@code explicit} is blank
   * @return the token and its source
   * @throws IllegalArgumentException when the explicit token is too short or malformed
   * @throws IllegalStateException when the file is unusable: empty, malformed, or readable by
   *     others
   */
  public static Resolved resolve(String explicit, Path file) {
    if (explicit != null && !explicit.isBlank()) {
      var token = explicit.strip();
      if (token.length() < MIN_EXPLICIT_LENGTH || !TOKEN_CHARS.matcher(token).matches()) {
        throw new IllegalArgumentException(
            "memory.server.token must be at least "
                + MIN_EXPLICIT_LENGTH
                + " visible ASCII characters with no spaces (the value is not shown here)");
      }
      return new Resolved(token, "memory.server.token");
    }
    try {
      if (Files.exists(file)) {
        return new Resolved(read(file), "file " + file);
      }
      return create(file);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read or create the API token file " + file, e);
    }
  }

  private static String read(Path file) throws IOException {
    if (posix()) {
      var permissions = Files.getPosixFilePermissions(file);
      var open = EnumSet.copyOf(permissions);
      open.retainAll(
          EnumSet.complementOf(
              EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)));
      if (!open.isEmpty()) {
        throw new IllegalStateException(
            "the API token file "
                + file
                + " has permissions "
                + PosixFilePermissions.toString(permissions)
                + "; anyone those allow may already hold the token. Replace it (delete the file"
                + " and restart for a new one) or, if only you can have read it, chmod 600 it");
      }
    }
    var token = Files.readString(file, StandardCharsets.UTF_8).strip();
    if (token.isEmpty() || !TOKEN_CHARS.matcher(token).matches()) {
      throw new IllegalStateException(
          "the API token file " + file + " is empty or malformed; delete it to generate a new one");
    }
    return token;
  }

  private static Resolved create(Path file) throws IOException {
    var directory = file.toAbsolutePath().getParent();
    if (!Files.isDirectory(directory)) {
      if (posix()) {
        Files.createDirectories(
            directory,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      } else {
        Files.createDirectories(directory);
      }
    }
    var bytes = new byte[TOKEN_BYTES];
    RANDOM.nextBytes(bytes);
    var token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    // Written aside, owner-only from creation, and moved into place without replacing: a reader
    // never sees a half-written file, and two first starts racing keep whichever landed first.
    var partial =
        posix()
            ? Files.createTempFile(
                directory,
                ".token-",
                ".partial",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            : Files.createTempFile(directory, ".token-", ".partial");
    try {
      Files.writeString(partial, token + "\n", StandardCharsets.UTF_8);
      Files.move(partial, file);
      return new Resolved(token, "generated " + file);
    } catch (FileAlreadyExistsException raced) {
      return new Resolved(read(file), "file " + file);
    } finally {
      Files.deleteIfExists(partial);
    }
  }

  private static boolean posix() {
    return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
  }
}
