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
package com.integrallis.memory.core.okf;

import com.integrallis.memory.api.model.AuthoredStatus;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.StaleAfter;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.projection.Projection;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Exports a scope as an OKF v0.2 bundle (#20): the anti-lock-in path out of the store.
 *
 * <p>OKF keys come first and are what any OKF reader sees. A concept imported by {@link OkfImport}
 * goes back to its original path with its original keys rebuilt from the {@code okf.*} metadata, so
 * importing the export reproduces the same records. This library's own keys follow under the {@code
 * memory.} namespace (id, content hash, both validity windows, invalidations, remaining metadata).
 * Generic OKF readers ignore them, so bi-temporal validity survives only for this library's reader;
 * that lossiness is the format's, and {@code docs/okf-import.md} states it.
 *
 * <p>Closed readings go under {@code history/} with {@code status: deprecated}. A root {@code
 * MEMORY.md} concept of type {@code memory-index} links every concept, so the bundle has no orphans
 * under {@code okf validate --strict}; every directory gets an {@code index.md} listing its
 * concepts, so it passes {@code --drift}. Index prose of an imported bundle is not kept: indexes
 * are regenerated.
 */
public final class OkfExport {

  private static final String META = "okf.";
  private static final Set<String> OKF_OWN =
      Set.of(
          "type",
          "title",
          "description",
          "resource",
          "tags",
          "status",
          "governance",
          "stale_after",
          "code_refs",
          "sources",
          "generated.by",
          "generated.at",
          "links",
          "attestation",
          "path");

  /** A key name written as it is: letters, digits, '_', '.', '-', not starting with '-' or '.'. */
  private static final java.util.regex.Pattern SAFE_KEY =
      java.util.regex.Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]*");

  private static final Set<String> NOT_RENDERED =
      Set.of(WriteAuthority.KEY, Verification.VERIFIED_KEY);

  private OkfExport() {}

  /**
   * Writes the scope's bundle into {@code dir}, which must be empty or absent, reading the store
   * without access control. Package-private, for this package's tests: callers export through
   * {@code Memory.exportOkf}, as a principal, or render {@link #renderTree} and {@link #writeTree}.
   */
  static SortedMap<String, String> exportScope(
      MemoryStore store, com.integrallis.memory.api.model.MemoryScope scope, Path dir)
      throws IOException {
    Objects.requireNonNull(dir, "dir");
    requireEmpty(dir);
    var tree = renderTree(store.records(scope));
    writeTree(tree, dir);
    return tree;
  }

  /**
   * Writes a rendered bundle ({@link #renderTree}) into {@code dir}, which must be empty or absent:
   * an export never overwrites. Every path must be relative and stay inside {@code dir}, so a tree
   * that arrived from elsewhere (a memory-server's export, read by the command line) cannot write
   * outside it.
   *
   * @throws IllegalStateException when {@code dir} holds anything
   * @throws IllegalArgumentException when a path is absolute, climbs out, or is not a {@code .md}
   *     file
   */
  public static void writeTree(SortedMap<String, String> tree, Path dir) throws IOException {
    Objects.requireNonNull(tree, "tree");
    Objects.requireNonNull(dir, "dir");
    requireEmpty(dir);
    var root = dir.toAbsolutePath().normalize();
    for (var file : tree.keySet()) {
      requireBundlePath(root, file);
    }
    requireNoCollisions(tree.keySet());
    for (var file : tree.entrySet()) {
      var target = root.resolve(file.getKey()).normalize();
      var parent = target.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.writeString(target, file.getValue(), StandardCharsets.UTF_8);
    }
  }

  /** Refuses a bundle path that is not a relative {@code .md} file inside {@code root}. */
  static void requireBundlePath(Path root, String file) {
    if (file == null
        || file.isBlank()
        || file.startsWith("/")
        || file.indexOf('\\') >= 0
        || file.indexOf('\0') >= 0
        || file.matches("^[A-Za-z]:.*")
        || !file.endsWith(".md")) {
      throw new IllegalArgumentException("not a relative .md bundle path: " + file);
    }
    for (var segment : file.split("/", -1)) {
      if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        throw new IllegalArgumentException("a bundle path stays inside the bundle: " + file);
      }
    }
    if (!root.resolve(file).normalize().startsWith(root)) {
      throw new IllegalArgumentException("a bundle path stays inside the bundle: " + file);
    }
  }

  /**
   * Refuses paths that cannot all be written (#454 review): a file that is also a directory of
   * another ({@code a.md} and {@code a.md/b.md}), and names that differ only in case, which a
   * case-insensitive file system would write over one another.
   */
  static void requireNoCollisions(java.util.Set<String> files) {
    var folded = new java.util.HashMap<String, String>();
    for (var file : files) {
      var key = fold(file);
      var other = folded.putIfAbsent(key, file);
      if (other != null) {
        throw new IllegalArgumentException(
            "bundle paths differ only in case: " + other + " and " + file);
      }
    }
    for (var file : files) {
      var cut = file.indexOf('/');
      while (cut > 0) {
        var ancestor = fold(file.substring(0, cut));
        if (folded.containsKey(ancestor)) {
          throw new IllegalArgumentException(
              "bundle path " + folded.get(ancestor) + " is a file and a directory of " + file);
        }
        cut = file.indexOf('/', cut + 1);
      }
    }
  }

  /**
   * A path as a file system that ignores case and Unicode normalisation sees it (#469 review): NFC,
   * then case-folded. APFS and NTFS treat "café" in NFC and in NFD as one name, and both ignore
   * case by default.
   */
  private static String fold(String path) {
    return java.text.Normalizer.normalize(path, java.text.Normalizer.Form.NFC)
        .toUpperCase(java.util.Locale.ROOT)
        .toLowerCase(java.util.Locale.ROOT);
  }

  private static void requireEmpty(Path dir) throws IOException {
    if (Files.isDirectory(dir)) {
      try (var entries = Files.list(dir)) {
        if (entries.findAny().isPresent()) {
          throw new IllegalStateException(dir + " is not empty; an export never overwrites");
        }
      }
    } else if (Files.exists(dir)) {
      throw new IllegalStateException(dir + " is not a directory; an export never overwrites");
    }
  }

  /** The bundle's files, relative path to content. Pure: the same records give the same files. */
  public static SortedMap<String, String> renderTree(List<MemoryRecord> records) {
    var byId = new TreeMap<String, MemoryRecord>();
    records.forEach(r -> byId.put(r.id(), r));
    var paths = new TreeMap<String, MemoryRecord>();
    for (var record : byId.values()) {
      var path = pathOf(record);
      if (paths.containsKey(path)) {
        path =
            (Projection.isClosed(record) ? "history/" : "")
                + Projection.fileStem(record.id())
                + ".md";
      }
      paths.put(path, record);
    }
    var tree = new TreeMap<String, String>();
    paths.forEach((path, record) -> tree.put(path, conceptFile(record)));

    var memoryIndex = new StringBuilder();
    memoryIndex
        .append("---\n")
        .append("type: \"memory-index\"\n")
        .append("title: \"Memory export\"\n")
        .append("description: \"Every concept in this export.\"\n")
        .append("---\n");
    paths.forEach(
        (path, record) ->
            memoryIndex
                .append("- [")
                .append(titleOf(record))
                .append("](")
                .append(path)
                .append(") - ")
                .append(descriptionOf(record))
                .append('\n'));
    tree.put("MEMORY.md", memoryIndex.toString());

    var dirs = new TreeMap<String, List<String>>();
    for (var path : tree.keySet()) {
      var slash = path.lastIndexOf('/');
      dirs.computeIfAbsent(slash < 0 ? "" : path.substring(0, slash), d -> new ArrayList<>())
          .add(path);
    }
    // Every ancestor of a concept directory needs an index too, even when it holds no concept.
    for (var dir : new ArrayList<>(dirs.keySet())) {
      var parent = dir;
      while (parent.contains("/")) {
        parent = parent.substring(0, parent.lastIndexOf('/'));
        dirs.computeIfAbsent(parent, d -> new ArrayList<>());
      }
      dirs.computeIfAbsent("", d -> new ArrayList<>());
    }
    for (var entry : dirs.entrySet()) {
      var dir = entry.getKey();
      var index = new StringBuilder();
      if (dir.isEmpty()) {
        index.append("---\nokf_version: \"0.2\"\nmemory.export: 1\n---\n# Memory export\n\n");
      } else {
        index.append("# ").append(dir).append("\n\n");
      }
      for (var path : entry.getValue()) {
        var name = dir.isEmpty() ? path : path.substring(dir.length() + 1);
        var description =
            path.equals("MEMORY.md")
                ? "Every concept in this export."
                : descriptionOf(paths.get(path));
        var title = path.equals("MEMORY.md") ? "Memory export" : titleOf(paths.get(path));
        index
            .append("- [")
            .append(title)
            .append("](")
            .append(name)
            .append(") - ")
            .append(description)
            .append('\n');
      }
      for (var child : new TreeSet<>(dirs.keySet())) {
        if (!child.isEmpty() && parentOf(child).equals(dir)) {
          var name = dir.isEmpty() ? child : child.substring(dir.length() + 1);
          index.append("- ").append(name).append("/: see `").append(name).append("/index.md`\n");
        }
      }
      tree.put(dir.isEmpty() ? "index.md" : dir + "/index.md", index.toString());
    }
    return tree;
  }

  private static String parentOf(String dir) {
    var slash = dir.lastIndexOf('/');
    return slash < 0 ? "" : dir.substring(0, slash);
  }

  static String pathOf(MemoryRecord record) {
    var prefix = Projection.isClosed(record) ? "history/" : "";
    var original = record.metadata().get(META + "path");
    if (original != null
        && original.endsWith(".md")
        && !original.contains("..")
        && !original.startsWith("/")) {
      return prefix + original;
    }
    return prefix + Projection.fileStem(record.id()) + ".md";
  }

  private static String titleOf(MemoryRecord record) {
    var title = record.metadata().get(META + "title");
    return (title == null ? record.id() : title).replace("]", "\\]");
  }

  private static String descriptionOf(MemoryRecord record) {
    var description = record.metadata().get(META + "description");
    return description == null ? Projection.description(record.content()) : description;
  }

  private static String conceptFile(MemoryRecord record) {
    var meta = record.metadata();
    var imported = meta.containsKey(META + "path");
    var out = new StringBuilder("---\n");
    scalar(out, "type", meta.getOrDefault(META + "type", record.typeId()));
    optional(out, "title", meta.get(META + "title"));
    if (meta.containsKey(META + "description")) {
      scalar(out, "description", meta.get(META + "description"));
    } else if (!imported) {
      scalar(out, "description", Projection.description(record.content()));
    }
    optional(out, "resource", meta.get(META + "resource"));
    list(out, "tags", meta.get(META + "tags"));
    // The authored lifecycle (#58) from its first-class keys; okf.* only for a value the import
    // could not read, or a record stored before #58. A closed reading is deprecated whatever its
    // author said, as in the projection; the authored value stays in memory.metadata.
    var status =
        Projection.isClosed(record)
            ? AuthoredStatus.DEPRECATED.declared()
            : AuthoredStatus.of(meta)
                .map(AuthoredStatus::declared)
                .orElse(meta.get(META + "status"));
    optional(out, "status", status);
    optional(out, "governance", meta.get(META + "governance"));
    optional(out, "stale_after", StaleAfter.declared(meta).orElse(meta.get(META + "stale_after")));
    list(out, "code_refs", meta.get(META + "code_refs"));
    var by = meta.get(META + "generated.by");
    if (by != null || !imported || meta.containsKey(META + "generated.at")) {
      out.append("generated:\n");
      scalar(
          out,
          "  by",
          by != null
              ? by
              : "authority:" + WriteAuthority.of(meta).map(Enum::name).orElse("UNKNOWN"));
      scalar(out, "  at", record.validity().validFrom().toString());
    }
    var verifications = Verification.allOf(meta);
    if (!verifications.isEmpty()) {
      out.append("verified:\n");
      for (var v : verifications) {
        // OKF requires an actor (prefix:id); a plain writer id gets the projection's prefix.
        scalar(out, "  - by", OkfValidator.isValidActor(v.by()) ? v.by() : "writer:" + v.by());
        scalar(out, "    at", v.at().toString());
      }
    }
    var sources = meta.get(META + "sources");
    if (sources != null) {
      out.append("sources:\n");
      for (var source : parseSources(sources)) {
        var first = true;
        for (var entry : source.entrySet()) {
          scalar(out, (first ? "  - " : "    ") + entry.getKey(), entry.getValue());
          first = false;
        }
      }
    }
    // An attested computation (#59) from its first-class keys, in OKF's block shape; okf.* only
    // for a block the import could not read, written back verbatim as it came in.
    var attestation = com.integrallis.memory.api.provenance.Attestation.of(meta);
    if (attestation.isPresent()) {
      OkfAttestation.write(out, attestation.get());
    } else if (meta.containsKey(META + "attestation")) {
      verbatim(out, "attestation", meta.get(META + "attestation"));
    }
    // The normative text's Attested Computation contract (#367), at the top level where the spec
    // puts it; a contract the import could not read went back key by key as okf.*, below.
    com.integrallis.memory.api.provenance.ComputationContract.of(meta)
        .ifPresent(contract -> OkfComputationContract.write(out, contract));
    var unexported = new ArrayList<String>();
    for (var entry : new TreeMap<>(meta).entrySet()) {
      var key = entry.getKey();
      if (!key.startsWith(META) || OKF_OWN.contains(key.substring(META.length()))) {
        continue;
      }
      var name = key.substring(META.length());
      if (name.isEmpty()
          || name.indexOf('\n') >= 0
          || name.indexOf('\r') >= 0
          || name.startsWith(OkfImport.MEMORY_NAMESPACE)) {
        // A name holding a line break would write front-matter lines of its choosing, and one
        // under memory. would pose as this library's own key (#367). It is not written, and the
        // concept says which keys were left out.
        unexported.add(key);
        continue;
      }
      // Any other name the spec allows is preserved (SPEC.md:205-206): a plain one as it is, any
      // other ('$schema', 'owner team', 'a:b') as a quoted YAML key, which the import reads back.
      verbatim(
          out, SAFE_KEY.matcher(name).matches() ? name : Projection.quote(name), entry.getValue());
    }

    var validity = record.validity();
    scalar(out, "memory.id", record.id());
    if (!unexported.isEmpty()) {
      list(out, "memory.unexportedKeys", String.join(",", unexported));
    }
    scalar(out, "memory.type", record.typeId());
    scalar(out, "memory.contentHash", record.contentHash());
    scalar(out, "memory.validFrom", validity.validFrom().toString());
    if (!validity.isOpenValidity()) {
      scalar(out, "memory.validTo", validity.validTo().toString());
    }
    scalar(out, "memory.recordedAt", validity.recordedAt().toString());
    if (!validity.isCurrentRecord()) {
      scalar(out, "memory.expiredAt", validity.expiredAt().toString());
    }
    if (!validity.isOpenValidity()) {
      out.append("memory.invalidations:\n");
      for (var claim :
          validity.invalidations().stream()
              .sorted(
                  Comparator.comparing(InvalidationClaim::at)
                      .thenComparing(InvalidationClaim::recordedAt)
                      .thenComparing(c -> c.reason().name())
                      .thenComparing(InvalidationClaim::writerId))
              .toList()) {
        scalar(out, "  - at", claim.at().toString());
        scalar(out, "    reason", claim.reason().name());
        scalar(out, "    by", "writer:" + claim.writerId());
        scalar(out, "    recordedAt", claim.recordedAt().toString());
      }
    }
    var rest = new TreeMap<String, String>();
    meta.forEach(
        (k, v) -> {
          if (!k.startsWith(META) && !NOT_RENDERED.contains(k)) {
            rest.put(k, v);
          }
        });
    if (!rest.isEmpty()) {
      out.append("memory.metadata:\n");
      rest.forEach(
          (k, v) ->
              out.append("  ")
                  .append(Projection.quote(k))
                  .append(": ")
                  .append(Projection.quote(v))
                  .append('\n'));
    }
    out.append("---\n").append(record.content()).append('\n');
    return out.toString();
  }

  /**
   * A key kept verbatim as the import read it: its block lines, or its inline value. {@link
   * OkfBundle} trims an inline value, so a value that starts with indentation, or with a list dash,
   * was block lines, even when there was only one: written inline it would read back as a different
   * value ({@code attester: resource: x}), so it goes back as a block (#367).
   */
  private static void verbatim(StringBuilder out, String name, String value) {
    if (!value.contains("\n")
        && (OkfBundle.decodeJsonString(value) != null || !value.equals(value.stripTrailing()))) {
      // A one-line value that a reader would take for a quoted string ('"C:\\new"', '""') is
      // quoted once more, so the import's reading of quoted strings gives it back unchanged.
      out.append(name).append(": ").append(Projection.quote(value)).append('\n');
      return;
    }
    if (!blockSafe(value)) {
      // A line after the first that is neither indented nor a list item would be read as a key of
      // its own, or end the front matter ("---"): written as it is, a value could inject keys
      // (#367). Such a value never came from the import, which keeps block lines indented; it is
      // written as one quoted string instead, which reads back as the same text.
      out.append(name).append(": ").append(Projection.quote(value)).append('\n');
      return;
    }
    var firstLine = value.contains("\n") ? value.substring(0, value.indexOf('\n')) : value;
    if (value.contains("\n")
        && !firstLine.isEmpty()
        && !firstLine.startsWith(" ")
        && !firstLine.startsWith("\t")
        && !firstLine.startsWith("- ")) {
      // An inline part followed by block lines (a block-scalar indicator, an anchor), as the
      // import keeps it: the inline part goes back on the key's own line.
      out.append(name).append(": ").append(value).append('\n');
      return;
    }
    if (value.contains("\n")
        || value.startsWith(" ")
        || value.startsWith("\t")
        || value.startsWith("- ")) {
      out.append(name).append(":\n").append(value).append('\n');
    } else {
      out.append(name).append(": ").append(value).append('\n');
    }
  }

  /** Whether every line after the first is blank, indented, or a list item. */
  private static boolean blockSafe(String value) {
    var lines = value.split("\n", -1);
    for (var i = 1; i < lines.length; i++) {
      var line = lines[i];
      if (!(line.isBlank()
          || line.startsWith(" ")
          || line.startsWith("\t")
          || line.startsWith("- ")
          || line.equals("-"))) {
        return false;
      }
    }
    return true;
  }

  private static void scalar(StringBuilder out, String key, String value) {
    out.append(key).append(": ").append(Projection.quote(value)).append('\n');
  }

  private static void optional(StringBuilder out, String key, String value) {
    if (value != null && !value.isBlank()) {
      scalar(out, key, value);
    }
  }

  private static void list(StringBuilder out, String key, String joined) {
    if (joined == null || joined.isBlank()) {
      return;
    }
    out.append(key).append(": [");
    var first = true;
    for (var item : joined.split(",", -1)) {
      if (!first) {
        out.append(", ");
      }
      first = false;
      out.append(Projection.quote(item));
    }
    out.append("]\n");
  }

  /**
   * Reads back the flat JSON {@link OkfImport} writes for {@code sources}: an array of string maps.
   */
  static List<Map<String, String>> parseSources(String json) {
    var out = new ArrayList<Map<String, String>>();
    var i = skip(json, 0);
    expect(json, i++, '[');
    i = skip(json, i);
    if (json.charAt(i) == ']') {
      return out;
    }
    while (true) {
      i = skip(json, i);
      expect(json, i++, '{');
      var map = new LinkedHashMap<String, String>();
      i = skip(json, i);
      if (json.charAt(i) != '}') {
        while (true) {
          var key = new StringBuilder();
          i = string(json, skip(json, i), key);
          i = skip(json, i);
          expect(json, i++, ':');
          var value = new StringBuilder();
          i = string(json, skip(json, i), value);
          map.put(key.toString(), value.toString());
          i = skip(json, i);
          if (json.charAt(i) == ',') {
            i++;
            continue;
          }
          break;
        }
      }
      expect(json, i++, '}');
      out.add(map);
      i = skip(json, i);
      if (json.charAt(i) == ',') {
        i++;
        continue;
      }
      expect(json, i, ']');
      return out;
    }
  }

  private static int skip(String s, int i) {
    while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
      i++;
    }
    return i;
  }

  private static void expect(String s, int i, char c) {
    if (i >= s.length() || s.charAt(i) != c) {
      throw new IllegalArgumentException("malformed okf.sources at " + i + ": " + s);
    }
  }

  private static int string(String s, int i, StringBuilder out) {
    expect(s, i++, '"');
    while (s.charAt(i) != '"') {
      var c = s.charAt(i++);
      if (c != '\\') {
        out.append(c);
        continue;
      }
      var e = s.charAt(i++);
      switch (e) {
        case 'n' -> out.append('\n');
        case 'r' -> out.append('\r');
        case 't' -> out.append('\t');
        case 'u' -> {
          out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
          i += 4;
        }
        default -> out.append(e);
      }
    }
    return i + 1;
  }
}
