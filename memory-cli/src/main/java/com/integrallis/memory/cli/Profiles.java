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
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Named connection and retrieval settings under {@code <home>/profiles/<name>.json}, and the
 * current profile's name in {@code <home>/current-profile}.
 *
 * <p>On a POSIX file system the directory is created {@code 0700} and every file is written {@code
 * 0600}: a profile names a server and an identity, and later ones will carry credentials. Writes go
 * to a temporary file in the same directory and are moved into place, so a crash never leaves a
 * half-written profile.
 */
final class Profiles {

  /**
   * The settings a profile may hold: where the memory is, who is asking, and the retrieval settings
   * (#468).
   */
  static final Set<String> KEYS =
      Set.of(
          "store",
          "server",
          "tenant",
          "user",
          "agent",
          RetrievalOptions.FUSION,
          RetrievalOptions.RERANK,
          RetrievalOptions.GATE,
          RetrievalOptions.INTENT,
          RetrievalOptions.MODEL,
          RetrievalOptions.OVER_FETCH);

  private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
  private static final JsonMapper JSON =
      JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

  private final Path home;

  Profiles(Path home) {
    this.home = Objects.requireNonNull(home, "home");
  }

  /** The directory holding the profile files. */
  Path directory() {
    return home.resolve("profiles");
  }

  /** The file a profile is stored in, after checking its name. */
  Path fileOf(String name) {
    requireName(name);
    return directory().resolve(name + ".json");
  }

  /**
   * Refuses a name that is not a plain file name: letters, digits, {@code . _ -}, starting with a
   * letter or digit, at most 64 characters. A name is never a path.
   */
  static void requireName(String name) {
    if (name == null || !NAME.matcher(name).matches()) {
      throw CliException.usage(
          "invalid profile name '"
              + name
              + "': use letters, digits, '.', '_' or '-', starting with a letter or digit");
    }
  }

  boolean exists(String name) {
    return Files.isRegularFile(fileOf(name));
  }

  /**
   * A profile's settings.
   *
   * @throws CliException not found when there is no such profile
   */
  SortedMap<String, String> read(String name) {
    var file = fileOf(name);
    if (!Files.isRegularFile(file)) {
      throw CliException.notFound("no profile named '" + name + "' in " + directory());
    }
    try {
      var tree = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
      if (!tree.isObject()) {
        throw new CliException(ExitCode.ERROR, "profile file " + file + " is not a JSON object");
      }
      var settings = new TreeMap<String, String>();
      for (var entry : tree.properties()) {
        // A hand-written profile may give a boolean or a number as JSON writes it (#626); it is
        // read as the same text a string would carry, and validated as any setting is.
        var value = entry.getValue();
        if (!KEYS.contains(entry.getKey())
            || !(value.isString() || value.isBoolean() || value.isNumber())) {
          throw new CliException(
              ExitCode.ERROR,
              "profile file "
                  + file
                  + " holds '"
                  + entry.getKey()
                  + "', which is not a setting a profile can hold (a string, boolean or number) "
                  + new TreeSet<>(KEYS));
        }
        settings.put(entry.getKey(), entry.getValue().asString());
      }
      return settings;
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read profile " + file, e);
    } catch (JacksonException e) {
      throw new CliException(ExitCode.ERROR, "profile file " + file + " is not valid JSON", e);
    }
  }

  /**
   * Writes a profile.
   *
   * @param name the profile's name
   * @param settings its settings, each key one of {@link #KEYS}
   * @param force whether to replace an existing profile
   * @throws CliException conflict when the profile exists and {@code force} is false
   */
  void write(String name, SortedMap<String, String> settings, boolean force) {
    var file = fileOf(name);
    if (!force && Files.exists(file)) {
      throw new CliException(
          ExitCode.CONFLICT, "profile '" + name + "' already exists; give --force to replace it");
    }
    writePrivately(file, JSON.writeValueAsString(settings) + "\n");
  }

  /** Every profile's name, sorted. */
  List<String> names() {
    if (!Files.isDirectory(directory())) {
      return List.of();
    }
    try (Stream<Path> files = Files.list(directory())) {
      var names = new ArrayList<String>();
      files
          .map(path -> path.getFileName().toString())
          .filter(file -> file.endsWith(".json"))
          .map(file -> file.substring(0, file.length() - ".json".length()))
          .filter(name -> NAME.matcher(name).matches())
          .sorted()
          .forEach(names::add);
      return names;
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list " + directory(), e);
    }
  }

  /** The current profile's name, if one was chosen with {@code profile use}. */
  Optional<String> current() {
    var file = home.resolve("current-profile");
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try {
      var name = Files.readString(file, StandardCharsets.UTF_8).strip();
      return name.isEmpty() ? Optional.empty() : Optional.of(name);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
    }
  }

  /**
   * Makes {@code name} the current profile.
   *
   * @throws CliException not found when there is no such profile
   */
  void use(String name) {
    if (!exists(name)) {
      throw CliException.notFound("no profile named '" + name + "' in " + directory());
    }
    writePrivately(home.resolve("current-profile"), name + "\n");
  }

  private void writePrivately(Path file, String content) {
    try {
      // Every file written here is a child of the home directory, so it always has a parent.
      var directory = Objects.requireNonNull(file.toAbsolutePath().getParent(), "parent");
      if (!Files.isDirectory(directory)) {
        Files.createDirectories(directory, ownerOnly(directory, "rwx------"));
      }
      var temporary =
          Files.createTempFile(directory, ".profile-", ".tmp", ownerOnly(directory, "rw-------"));
      try {
        Files.writeString(temporary, content, StandardCharsets.UTF_8);
        Files.move(
            temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } finally {
        Files.deleteIfExists(temporary);
      }
    } catch (FileAlreadyExistsException e) {
      throw new CliException(ExitCode.CONFLICT, file + " already exists", e);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write " + file, e);
    }
  }

  private static FileAttribute<?>[] ownerOnly(Path near, String permissions) {
    return near.getFileSystem().supportedFileAttributeViews().contains("posix")
        ? new FileAttribute<?>[] {
          PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions))
        }
        : new FileAttribute<?>[0];
  }
}
