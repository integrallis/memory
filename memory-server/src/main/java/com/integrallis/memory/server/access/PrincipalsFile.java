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

import com.integrallis.memory.api.security.PrincipalType;
import com.integrallis.memory.api.security.Sensitivity;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The principals file (#458 S1, docs/proposals/credential-identity.md section 3.1): static
 * per-principal tokens, operator-owned and never written from a request.
 *
 * <p>A token is {@code mem_<keyId>_<secret>}: {@code keyId} is 12 base64url characters naming the
 * entry, the secret is what follows the separator after it. An entry holds the key id, the
 * lowercase hex SHA-256 of the secret ({@code secretSha256}), the principal ({@code id}, {@code
 * type}: {@code user}, {@code agent} or {@code service}) and what it permits: {@code tenants}
 * (required), {@code partitions}, {@code agents}, {@code actsFor}, {@code capabilities}, {@code
 * sources}, {@code authorities}, {@code roles}, {@code groups}, {@code clearance} (default {@code
 * INTERNAL}), and its lifetime: {@code notBefore}, {@code notAfter} (ISO-8601 instants) and {@code
 * revoked}. A field not listed here is refused, so a misspelt {@code revokd: true} cannot read as a
 * live entry.
 *
 * <p>The key id selects the entry, so verifying a token is one lookup and one {@link
 * MessageDigest#isEqual}. The file must be readable by its owner only, as the token file is ({@link
 * ApiTokens}); at start a wider file, a missing one or one that does not parse stops the server.
 * The file is checked at most once per {@link #CHECK_INTERVAL}, on an authentication, with one read
 * of its attributes, and re-read when its inode, modification time, change time, size or
 * permissions differ from the last reading: a revocation applies within that interval, without a
 * restart, and a {@code chmod 600} that changes nothing else is seen too.
 *
 * <p>A change that does not load fails closed, and never falls back to admitting:
 *
 * <ul>
 *   <li>a file that parses but is refused (its permissions are wider than {@code 0600}, the usual
 *       result of an atomic swap under the default umask) can only take away: an entry stays live
 *       only if it is live now and the refused file holds it unchanged and live, so whatever the
 *       refused file revokes, removes or changes is denied and nothing it adds is admitted. Until a
 *       file loads the table only shrinks: a later refused file cannot restore what an earlier one
 *       took away;
 *   <li>a file that does not parse, or is gone, may hide any revocation, so every token is refused
 *       until a file that loads is in place.
 * </ul>
 *
 * <p>The refusal is logged and reported by {@link #reloadError()} ({@code identityReloadError} on
 * {@code /api/v1/config}) until a file loads.
 */
public final class PrincipalsFile {

  private static final Logger log = LoggerFactory.getLogger(PrincipalsFile.class);

  /** The token prefix. */
  public static final String PREFIX = "mem_";

  /** Characters in a key id. */
  public static final int KEY_ID_LENGTH = 12;

  private static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9_-]{" + KEY_ID_LENGTH + "}");
  private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
  private static final Set<String> FIELDS =
      Set.of(
          "keyId",
          "secretSha256",
          "id",
          "type",
          "tenants",
          "partitions",
          "agents",
          "actsFor",
          "capabilities",
          "sources",
          "authorities",
          "roles",
          "groups",
          "clearance",
          "notBefore",
          "notAfter",
          "revoked");

  /** Duplicate keys are refused: {@code "revoked":true,"revoked":false} must not read as live. */
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  /**
   * The longest a change to the file waits to be seen: the file's attributes are read at most once
   * per interval, on an authentication, so a busy server reads them once a second, not once per
   * request.
   */
  public static final java.time.Duration CHECK_INTERVAL = java.time.Duration.ofMillis(1_000);

  /** One entry: the binding it grants, the digest that unlocks it and when it is live. */
  record Entry(
      CallerBinding binding,
      byte[] digest,
      Optional<Instant> notBefore,
      Optional<Instant> notAfter,
      boolean revoked) {

    boolean liveAt(Instant now) {
      return !revoked
          && notBefore.map(t -> !now.isBefore(t)).orElse(true)
          && notAfter.map(now::isBefore).orElse(true);
    }

    /** The same grant, the same digest and the same lifetime. */
    boolean sameAs(Entry other) {
      return binding.equals(other.binding)
          && java.util.Arrays.equals(digest, other.digest)
          && notBefore.equals(other.notBefore)
          && notAfter.equals(other.notAfter)
          && revoked == other.revoked;
    }
  }

  /**
   * What identifies one version of the file: its inode, modification time, change time, size and
   * permissions. A rename changes the inode, an edit the times and size, a {@code chmod} the change
   * time and the permissions.
   */
  private record Stamp(
      Object fileKey, FileTime modified, Object changed, long size, Object permissions) {}

  /** The entries in force, the stamp of the file they were judged from, and the refusal, if any. */
  private record Table(Map<String, Entry> entries, Stamp stamp, Optional<String> error) {}

  private final Path file;
  private final Clock clock;
  private volatile Table table;
  private volatile long nextCheck;
  private final java.util.concurrent.atomic.AtomicLong generation =
      new java.util.concurrent.atomic.AtomicLong();

  private PrincipalsFile(Path file, Clock clock, Table table) {
    this.file = file;
    this.clock = clock;
    this.table = table;
    this.nextCheck = System.nanoTime() + CHECK_INTERVAL.toNanos();
  }

  /**
   * Reads the file at start.
   *
   * @throws IllegalStateException when it is missing, readable by others, or does not parse
   */
  public static PrincipalsFile open(Path file, Clock clock) {
    try {
      var stamp =
          stamp(file)
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "memory.server.principals.file "
                              + file
                              + " does not exist or is not a file"));
      requireOwnerOnly(file);
      var entries = parse(file);
      return new PrincipalsFile(file, clock, new Table(entries, stamp, Optional.empty()));
    } catch (IOException e) {
      throw new IllegalStateException(
          "memory.server.principals.file " + file + " cannot be read: " + e, e);
    }
  }

  /** The file this table is read from. */
  public Path file() {
    return file;
  }

  /**
   * How many times the table in force has been replaced since start: a holder of state derived from
   * a binding (the MCP endpoint's sessions, #46) drops it when this changes. Reading it re-reads a
   * changed file first, as {@link #authenticate} does.
   */
  public long generation() {
    reloadIfChanged();
    return generation.get();
  }

  /** How many entries the current table holds, revoked and expired ones included. */
  public int size() {
    return table.entries().size();
  }

  /** Why the last change to the file did not load, until a file loads; empty when it did. */
  public Optional<String> reloadError() {
    reloadIfChanged();
    return table.error();
  }

  /**
   * The binding a bearer value presents, when it is a live entry's token.
   *
   * @param bearer the value after {@code Bearer }, or null
   */
  public Optional<CallerBinding> authenticate(String bearer) {
    reloadIfChanged();
    if (bearer == null
        || bearer.length() <= PREFIX.length() + KEY_ID_LENGTH + 1
        || !bearer.startsWith(PREFIX)
        || bearer.charAt(PREFIX.length() + KEY_ID_LENGTH) != '_') {
      return Optional.empty();
    }
    var keyId = bearer.substring(PREFIX.length(), PREFIX.length() + KEY_ID_LENGTH);
    var secret = bearer.substring(PREFIX.length() + KEY_ID_LENGTH + 1);
    var entry = table.entries().get(keyId);
    // The digest is compared even for an unknown key id, so an absent entry costs what a present
    // one does.
    var presented = sha256(secret);
    var expected = entry == null ? new byte[presented.length] : entry.digest();
    var matches = MessageDigest.isEqual(expected, presented);
    if (entry == null || !matches || !entry.liveAt(clock.instant())) {
      return Optional.empty();
    }
    return Optional.of(entry.binding());
  }

  /**
   * The roles the live entries naming {@code principal} in {@code tenant} give it, together (#460,
   * proposal sections 7.1 and 7.2): what a connector's write acting for that user is attributed
   * with. Empty when no live entry names it, as for a speaker who holds no credential.
   */
  public java.util.Set<String> rolesOf(String principal, String tenant) {
    reloadIfChanged();
    var now = clock.instant();
    var roles = new java.util.TreeSet<String>();
    for (var entry : table.entries().values()) {
      var binding = entry.binding();
      if (entry.liveAt(now)
          && binding.principal().filter(principal::equals).isPresent()
          && CallerBinding.allows(binding.tenants(), tenant)) {
        roles.addAll(binding.roles());
      }
    }
    return java.util.Set.copyOf(roles);
  }

  /** Re-reads the file when its stamp changed, at most once per {@link #CHECK_INTERVAL}. */
  private void reloadIfChanged() {
    var now = System.nanoTime();
    if (now - nextCheck < 0) {
      return;
    }
    synchronized (this) {
      if (now - nextCheck < 0) {
        return;
      }
      nextCheck = now + CHECK_INTERVAL.toNanos();
      var current = table;
      Optional<Stamp> stamp;
      try {
        stamp = stamp(file);
      } catch (IOException e) {
        stamp = Optional.empty();
      }
      if (stamp.isPresent() && stamp.get().equals(current.stamp())) {
        return;
      }
      table = judge(current, stamp);
      generation.incrementAndGet();
    }
  }

  /** The table a changed file leaves in force; see the class description. */
  private Table judge(Table current, Optional<Stamp> stamp) {
    if (stamp.isEmpty()) {
      return refuseAll(null, "the file is gone or not a regular file");
    }
    Map<String, Entry> parsed;
    try {
      parsed = parse(file);
    } catch (IOException | RuntimeException e) {
      return refuseAll(stamp.get(), e.getMessage());
    }
    try {
      requireOwnerOnly(file);
    } catch (IOException | RuntimeException e) {
      // Parsed, but refused: it may only take away from what is in force now, so until a file
      // loads the table only shrinks.
      var kept = new HashMap<String, Entry>();
      var now = clock.instant();
      current
          .entries()
          .forEach(
              (keyId, old) -> {
                var proposed = parsed.get(keyId);
                if (proposed != null && proposed.sameAs(old) && proposed.liveAt(now)) {
                  kept.put(keyId, old);
                }
              });
      log.error(
          "principals file {} changed but is refused; {} of the {} entries in force stay live,"
              + " nothing it revokes, removes, changes or adds takes effect as a grant: {}",
          file,
          kept.size(),
          current.entries().size(),
          e.getMessage());
      return new Table(Map.copyOf(kept), stamp.get(), Optional.of(e.getMessage()));
    }
    log.info("principals file {} reloaded: {} entries", file, parsed.size());
    return new Table(parsed, stamp.get(), Optional.empty());
  }

  private Table refuseAll(Stamp stamp, String why) {
    log.error(
        "principals file {} changed and does not load; every token is refused until a file that"
            + " loads is in place: {}",
        file,
        why);
    return new Table(Map.of(), stamp, Optional.of(why));
  }

  /**
   * The file's stamp from one read of its attributes: the {@code unix} view, which carries the
   * change time, where the platform has it (Linux, macOS); else the POSIX view; else the basic one.
   */
  private static Optional<Stamp> stamp(Path file) throws IOException {
    try {
      var unix =
          Files.readAttributes(
              file, "unix:isRegularFile,fileKey,lastModifiedTime,ctime,size,permissions");
      if (!Boolean.TRUE.equals(unix.get("isRegularFile"))) {
        return Optional.empty();
      }
      return Optional.of(
          new Stamp(
              unix.get("fileKey"),
              (FileTime) unix.get("lastModifiedTime"),
              unix.get("ctime"),
              (Long) unix.get("size"),
              unix.get("permissions")));
    } catch (java.nio.file.NoSuchFileException e) {
      return Optional.empty();
    } catch (UnsupportedOperationException | IllegalArgumentException e) {
      if (posix()) {
        var attributes =
            Files.readAttributes(file, java.nio.file.attribute.PosixFileAttributes.class);
        return attributes.isRegularFile()
            ? Optional.of(
                new Stamp(
                    attributes.fileKey(),
                    attributes.lastModifiedTime(),
                    null,
                    attributes.size(),
                    attributes.permissions()))
            : Optional.empty();
      }
      var attributes =
          Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class);
      return attributes.isRegularFile()
          ? Optional.of(
              new Stamp(
                  attributes.fileKey(),
                  attributes.lastModifiedTime(),
                  null,
                  attributes.size(),
                  null))
          : Optional.empty();
    }
  }

  private static void requireOwnerOnly(Path file) throws IOException {
    if (posix()) {
      var permissions = Files.getPosixFilePermissions(file);
      var open = EnumSet.copyOf(permissions);
      open.retainAll(
          EnumSet.complementOf(
              EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)));
      if (!open.isEmpty()) {
        throw new IllegalStateException(
            "the principals file "
                + file
                + " has permissions "
                + PosixFilePermissions.toString(permissions)
                + "; it must be readable by its owner only (chmod 600)");
      }
    }
  }

  private static Map<String, Entry> parse(Path file) throws IOException {
    if (!Files.isRegularFile(file)) {
      throw new IllegalStateException(
          "memory.server.principals.file " + file + " does not exist or is not a file");
    }
    JsonNode root;
    try {
      root = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
    } catch (JacksonException e) {
      throw new IllegalStateException(
          "the principals file " + file + " is not JSON: " + e.getOriginalMessage(), e);
    }
    var list = root.path("principals");
    if (!list.isArray()) {
      throw new IllegalStateException(
          "the principals file " + file + " must be an object with a 'principals' array");
    }
    var entries = new HashMap<String, Entry>();
    var index = 0;
    for (var node : list) {
      index++;
      var where = file + " entry " + index;
      var entry = entry(node, where);
      var keyId = entry.binding().keyId().orElseThrow();
      if (entries.putIfAbsent(keyId, entry) != null) {
        throw new IllegalStateException(where + ": keyId " + keyId + " appears twice");
      }
    }
    return Map.copyOf(entries);
  }

  private static Entry entry(JsonNode node, String where) {
    if (!node.isObject()) {
      throw new IllegalStateException(where + " is not an object");
    }
    for (var name : node.propertyNames()) {
      if (!FIELDS.contains(name)) {
        throw new IllegalStateException(where + ": unknown field '" + name + "'");
      }
    }
    var keyId = text(node, "keyId", where);
    if (!KEY_ID.matcher(keyId).matches()) {
      throw new IllegalStateException(
          where + ": keyId must be " + KEY_ID_LENGTH + " base64url characters");
    }
    var digest = text(node, "secretSha256", where);
    if (!DIGEST.matcher(digest).matches()) {
      throw new IllegalStateException(
          where + ": secretSha256 must be 64 lowercase hex characters (the secret's SHA-256)");
    }
    var id = text(node, "id", where);
    var type =
        switch (text(node, "type", where).toLowerCase(Locale.ROOT)) {
          case "user" -> PrincipalType.USER;
          case "agent" -> PrincipalType.AGENT;
          case "service" -> PrincipalType.SERVICE;
          default -> throw new IllegalStateException(where + ": type is user, agent or service");
        };
    var tenants = strings(node, "tenants", where);
    if (tenants.isEmpty()) {
      throw new IllegalStateException(where + ": tenants must name at least one tenant");
    }
    var authorities = strings(node, "authorities", where);
    for (var authority : authorities) {
      if (!authority.equals(CallerBinding.ANY)) {
        try {
          com.integrallis.memory.api.provenance.WriteAuthority.parse(authority);
        } catch (IllegalArgumentException e) {
          throw new IllegalStateException(where + ": " + e.getMessage(), e);
        }
      }
    }
    var clearance = Sensitivity.INTERNAL;
    if (node.has("clearance")) {
      try {
        clearance = Sensitivity.valueOf(text(node, "clearance", where).toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException e) {
        throw new IllegalStateException(
            where + ": clearance is one of " + java.util.Arrays.toString(Sensitivity.values()), e);
      }
    }
    var binding =
        new CallerBinding(
            Optional.of(keyId),
            Optional.of(id),
            type,
            tenants,
            strings(node, "partitions", where),
            strings(node, "agents", where),
            strings(node, "actsFor", where),
            strings(node, "capabilities", where),
            strings(node, "sources", where),
            authorities,
            strings(node, "roles", where),
            strings(node, "groups", where),
            clearance,
            false);
    return new Entry(
        binding,
        HexFormat.of().parseHex(digest),
        instant(node, "notBefore", where),
        instant(node, "notAfter", where),
        revoked(node, where));
  }

  private static String text(JsonNode node, String field, String where) {
    var value = node.get(field);
    if (value == null || !value.isString() || value.asString().isBlank()) {
      throw new IllegalStateException(where + ": " + field + " is required text");
    }
    return value.asString().strip();
  }

  private static Set<String> strings(JsonNode node, String field, String where) {
    var value = node.get(field);
    if (value == null || value.isNull()) {
      return Set.of();
    }
    if (!value.isArray()) {
      throw new IllegalStateException(where + ": " + field + " is a list");
    }
    var out = new LinkedHashSet<String>();
    for (var item : value) {
      if (!item.isString() || item.asString().isBlank()) {
        throw new IllegalStateException(where + ": " + field + " holds non-blank text only");
      }
      out.add(item.asString().strip());
    }
    return out;
  }

  /** {@code revoked}: absent is false; present, it is a JSON boolean and nothing else. */
  private static boolean revoked(JsonNode node, String where) {
    var value = node.get("revoked");
    if (value == null) {
      return false;
    }
    if (!value.isBoolean()) {
      throw new IllegalStateException(
          where + ": revoked is the JSON boolean true or false, not " + value);
    }
    return value.booleanValue();
  }

  /** An instant: absent is none; present, a JSON string in ISO-8601 instant form. */
  private static Optional<Instant> instant(JsonNode node, String field, String where) {
    var value = node.get(field);
    if (value == null) {
      return Optional.empty();
    }
    if (!value.isString()) {
      throw new IllegalStateException(
          where + ": " + field + " is an ISO-8601 instant string, not " + value);
    }
    try {
      return Optional.of(Instant.parse(value.asString()));
    } catch (java.time.format.DateTimeParseException e) {
      throw new IllegalStateException(
          where + ": " + field + " is an ISO-8601 instant such as 2026-01-01T00:00:00Z", e);
    }
  }

  static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("this JVM lacks SHA-256", e);
    }
  }

  private static boolean posix() {
    return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
  }

  @Override
  public String toString() {
    return "PrincipalsFile[" + file + ", " + table.entries().size() + " entries]";
  }
}
