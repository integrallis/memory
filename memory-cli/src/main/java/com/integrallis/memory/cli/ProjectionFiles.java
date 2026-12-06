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
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * A projection directory on this machine, as {@code memory sync} reads and writes it in remote mode
 * (#15), held to the rules the embedded write path holds it to ({@code Projection.scan}): the files
 * a projection holds are the {@code .md} files at its root and under {@code history/}; hidden
 * entries (a name starting with {@code .}, such as {@code .DS_Store} or a swap file) are ignored;
 * anything else refuses a sync. A symbolic link is never read, written through or followed (review
 * of #606): a sync with one is refused naming it, and a write lands only inside the directory.
 */
final class ProjectionFiles {

  private static final java.security.SecureRandom TOKENS = new java.security.SecureRandom();

  private ProjectionFiles() {}

  /**
   * What the directory holds, read without following a link.
   *
   * @param files the projection's files, relative path to text
   * @param links symbolic links, relative paths
   * @param strays entries a projection does not write, relative paths
   * @param hardLinks projection files with more than one name, relative paths
   * @param unreadable projection files that could not be read, relative paths with the reason
   */
  private record Listing(
      SortedMap<String, String> files,
      List<String> links,
      List<String> strays,
      List<String> hardLinks,
      List<String> unreadable) {}

  private static Listing list(Path dir) {
    var files = new TreeMap<String, String>();
    var links = new ArrayList<String>();
    var strays = new ArrayList<String>();
    var hardLinks = new ArrayList<String>();
    var unreadable = new ArrayList<String>();
    if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
      return new Listing(files, links, strays, hardLinks, unreadable);
    }
    try {
      var real = dir.toRealPath();
      if (!Files.isDirectory(real)) {
        throw new CliException(ExitCode.CONFLICT, dir + " is not a directory");
      }
      Files.walkFileTree(
          real,
          new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) {
              if (path.equals(real)) {
                return FileVisitResult.CONTINUE;
              }
              var rel = rel(real, path);
              if (name(rel).startsWith(".")) {
                return FileVisitResult.SKIP_SUBTREE;
              }
              if (!rel.equals("history")) {
                strays.add(rel);
                return FileVisitResult.SKIP_SUBTREE;
              }
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attributes)
                throws IOException {
              var rel = rel(real, path);
              var name = name(rel);
              if (name.startsWith(".")) {
                return FileVisitResult.CONTINUE;
              }
              if (attributes.isSymbolicLink()) {
                links.add(rel);
              } else if (!attributes.isRegularFile() || !inFormat(rel)) {
                strays.add(rel);
              } else if (linkCount(path) > 1) {
                hardLinks.add(rel);
              } else {
                try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                  files.put(rel, new String(in.readAllBytes(), StandardCharsets.UTF_8));
                } catch (java.nio.file.NoSuchFileException vanished) {
                  // Removed while the directory was walked (an editor's write probe): not there.
                } catch (IOException cannotRead) {
                  unreadable.add(rel + " (" + cannotRead.getClass().getSimpleName() + ")");
                }
              }
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path path, IOException failed) {
              // A file removed mid-walk is simply not there; anything else is reported, and the
              // walk goes on (review round 2 of #606: the watcher must not die on it).
              if (!(failed instanceof java.nio.file.NoSuchFileException)) {
                unreadable.add(rel(real, path) + " (" + failed.getClass().getSimpleName() + ")");
              }
              return FileVisitResult.CONTINUE;
            }
          });
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the projection at " + dir, e);
    }
    return new Listing(files, links, strays, hardLinks, unreadable);
  }

  /** How many names the file has; 1 where the file system does not say. */
  private static int linkCount(Path file) {
    try {
      return ((Number) Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS))
          .intValue();
    } catch (UnsupportedOperationException | IllegalArgumentException | IOException unknown) {
      return 1;
    }
  }

  /**
   * The projection's files, relative path to text; empty when {@code dir} does not exist.
   *
   * @throws CliException conflict when {@code dir} holds a symbolic link, or a file or directory a
   *     projection does not write
   */
  static SortedMap<String, String> read(Path dir) {
    var listing = list(dir);
    if (!listing.links().isEmpty()) {
      throw new CliException(
          ExitCode.CONFLICT,
          dir
              + " holds a symbolic link, which a projection never reads or follows: "
              + String.join(", ", listing.links()));
    }
    if (!listing.hardLinks().isEmpty()) {
      throw new CliException(
          ExitCode.CONFLICT,
          dir
              + " holds a hard link, whose contents are shared with another file: "
              + String.join(", ", listing.hardLinks()));
    }
    if (!listing.unreadable().isEmpty()) {
      throw new CliException(
          ExitCode.CONFLICT,
          dir + " holds files that cannot be read: " + String.join(", ", listing.unreadable()));
    }
    if (!listing.strays().isEmpty()) {
      throw new CliException(
          ExitCode.CONFLICT,
          dir + " holds what a projection does not write: " + String.join(", ", listing.strays()));
    }
    return listing.files();
  }

  /**
   * Makes {@code dir} hold the server's answer {@code files}, file by file, where nothing changed
   * locally since {@code sent} was read: a file is written, or a projection file the answer does
   * not hold removed, only while it still holds what was sent (absent if nothing was). A file
   * edited, added or removed during the request is left for the next sync. Nothing is written
   * through or onto a symbolic link, and nothing lands outside {@code dir}.
   *
   * @throws CliException conflict when {@code history} is a symbolic link or resolves elsewhere
   */
  static void mirror(Path dir, SortedMap<String, String> files, SortedMap<String, String> sent) {
    try {
      Files.createDirectories(dir);
      var real = dir.toRealPath();
      var history = real.resolve("history");
      if (Files.isSymbolicLink(history)) {
        throw new CliException(
            ExitCode.CONFLICT,
            dir + "/history is a symbolic link; a projection never writes through one");
      }
      Files.createDirectories(history);
      if (!history.toRealPath().equals(history)) {
        throw new CliException(ExitCode.CONFLICT, dir + "/history resolves outside the projection");
      }
      var local = list(dir).files();
      for (var stale : local.keySet()) {
        if (!files.containsKey(stale) && local.get(stale).equals(sent.get(stale))) {
          Files.delete(real.resolve(stale));
        }
      }
      for (var file : files.entrySet()) {
        var key = file.getKey();
        if (!inFormat(key)) {
          throw new CliException(
              ExitCode.ERROR, "the server answered a path outside the projection: " + key);
        }
        var target = real.resolve(key);
        if (Files.isSymbolicLink(target)) {
          continue;
        }
        var now =
            Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                ? Files.readString(target, StandardCharsets.UTF_8)
                : null;
        if (!Objects.equals(now, sent.get(key))) {
          // Changed (or created, or removed) while the request was in flight: the next sync's.
          continue;
        }
        if (file.getValue().equals(now)) {
          continue;
        }
        replace(target, key, file.getValue(), sent.get(key));
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write the projection at " + dir, e);
    }
  }

  /**
   * Writes {@code text} to a new temporary file beside {@code target} (created fresh under a random
   * name, never an existing file, link or FIFO) and moves it over {@code target}, after checking
   * once more that {@code target} is not a link and still holds {@code expected}. The check and the
   * move are not atomic together: a change landing between them, a window of a few system calls, is
   * overwritten.
   */
  private static void replace(Path target, String key, String text, String expected)
      throws IOException {
    var parent = target.getParent();
    if (parent == null) {
      throw new CliException(ExitCode.ERROR, "no directory to write " + key + " into");
    }
    var name = key.substring(key.lastIndexOf('/') + 1);
    java.util.Set<java.nio.file.attribute.PosixFilePermission> mode = null;
    if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
        && parent.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      mode = Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS);
    }
    // The name a render's temporary file has (Projection.temporaryName), created exclusively with
    // no explicit mode, so the umask decides for a new file (review round 3).
    Path temp = null;
    for (var attempt = 0; temp == null; attempt++) {
      var token = new byte[8];
      TOKENS.nextBytes(token);
      try {
        temp =
            Files.createFile(
                parent.resolve(
                    "." + name + ".~memory-" + HexFormat.of().formatHex(token) + ".tmp"));
      } catch (java.nio.file.FileAlreadyExistsException taken) {
        if (attempt > 16) {
          throw taken;
        }
      }
    }
    try {
      try (var out =
          Files.newOutputStream(
              temp,
              java.nio.file.StandardOpenOption.WRITE,
              java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
              LinkOption.NOFOLLOW_LINKS)) {
        out.write(text.getBytes(StandardCharsets.UTF_8));
      }
      if (mode != null) {
        Files.setPosixFilePermissions(temp, mode);
      }
      if (Files.isSymbolicLink(target) || !Objects.equals(current(target), expected)) {
        return;
      }
      Files.move(
          temp,
          target,
          java.nio.file.StandardCopyOption.REPLACE_EXISTING,
          java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  /** The text of a regular file, read without following a link; null otherwise. */
  private static String current(Path file) throws IOException {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      return null;
    }
    try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (java.nio.file.FileSystemException gone) {
      return null;
    }
  }

  /**
   * A digest of the directory, the state a watcher compares (#26): the projection's files with
   * their text, and the names of links and stray entries, so adding or removing either is a change
   * too. Never refuses: a stray file makes the next sync fail and be reported, it does not stop the
   * watcher. Hidden entries are not part of it.
   */
  static String state(Path dir) {
    var listing = list(dir);
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var file : listing.files().entrySet()) {
        update(digest, "f " + file.getKey());
        update(digest, file.getValue());
      }
      for (var link : listing.links()) {
        update(digest, "l " + link);
      }
      for (var stray : listing.strays()) {
        update(digest, "s " + stray);
      }
      for (var hard : listing.hardLinks()) {
        update(digest, "h " + hard);
      }
      for (var unread : listing.unreadable()) {
        update(digest, "u " + unread);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required of every JVM", e);
    }
  }

  private static void update(MessageDigest digest, String text) {
    digest.update(text.getBytes(StandardCharsets.UTF_8));
    digest.update((byte) 0);
  }

  /** A root {@code .md} file, or one directly under {@code history/}, not hidden. */
  private static boolean inFormat(String rel) {
    var parts = rel.split("/", -1);
    var name = parts[parts.length - 1];
    var placed = parts.length == 1 || (parts.length == 2 && parts[0].equals("history"));
    return placed
        && name.endsWith(".md")
        && !name.startsWith(".")
        && !name.equals(".md")
        && !List.of(parts).contains("..");
  }

  private static String rel(Path root, Path path) {
    return root.relativize(path).toString().replace('\\', '/');
  }

  private static String name(String rel) {
    return rel.substring(rel.lastIndexOf('/') + 1);
  }
}
