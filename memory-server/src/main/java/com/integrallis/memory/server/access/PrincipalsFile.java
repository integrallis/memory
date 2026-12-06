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
 * The file is re-read whenever its modification time or size changes, checked on every
 * authentication: a revocation applies to the next request, without a restart. A change that does
 * not load (it does not parse, or its permissions widened) keeps the previous table and is logged;
 * it never falls back to admitting.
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
  private static final JsonMapper JSON = JsonMapper.builder().build();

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
  }

  /** What the file held at one reading, and the stamp of that reading. */
  private record Table(Map<String, Entry> entries, FileTime modified, long size) {}

  private final Path file;
  private final Clock clock;
  private volatile Table table;

  private PrincipalsFile(Path file, Clock clock, Table table) {
    this.file = file;
    this.clock = clock;
    this.table = table;
  }

  /**
   * Reads the file at start.
   *
   * @throws IllegalStateException when it is missing, readable by others, or does not parse
   */
  public static PrincipalsFile open(Path file, Clock clock) {
    try {
      return new PrincipalsFile(file, clock, read(file));
    } catch (IOException e) {
      throw new IllegalStateException(
          "memory.server.principals.file " + file + " cannot be read: " + e, e);
    }
  }

  /** The file this table is read from. */
  public Path file() {
    return file;
  }

  /** How many entries the current table holds, revoked and expired ones included. */
  public int size() {
    return table.entries().size();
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

  /** Re-reads the file when its modification time or size changed since the last reading. */
  private void reloadIfChanged() {
    var current = table;
    FileTime modified;
    long size;
    try {
      modified = Files.getLastModifiedTime(file);
      size = Files.size(file);
    } catch (IOException e) {
      // A file moved aside mid-replacement, or deleted: the table read last stays.
      return;
    }
    if (modified.equals(current.modified()) && size == current.size()) {
      return;
    }
    synchronized (this) {
      if (table != current) {
        return;
      }
      try {
        table = read(file);
        log.info("principals file {} reloaded: {} entries", file, table.entries().size());
      } catch (IOException | RuntimeException e) {
        // Keep the table read last, and do not try again until the file changes once more.
        table = new Table(current.entries(), modified, size);
        log.error(
            "principals file {} changed but does not load; the previous {} entries stay in force: {}",
            file,
            current.entries().size(),
            e.getMessage());
      }
    }
  }

  private static Table read(Path file) throws IOException {
    if (!Files.isRegularFile(file)) {
      throw new IllegalStateException(
          "memory.server.principals.file " + file + " does not exist or is not a file");
    }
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
    var modified = Files.getLastModifiedTime(file);
    var size = Files.size(file);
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
    return new Table(Map.copyOf(entries), modified, size);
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
        node.path("revoked").asBoolean(false));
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

  private static Optional<Instant> instant(JsonNode node, String field, String where) {
    var value = node.get(field);
    if (value == null || value.isNull()) {
      return Optional.empty();
    }
    try {
      return Optional.of(Instant.parse(value.asString()));
    } catch (java.time.format.DateTimeParseException e) {
      throw new IllegalStateException(where + ": " + field + " is an ISO-8601 instant", e);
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
