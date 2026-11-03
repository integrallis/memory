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
package com.integrallis.memory.core.projection;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.StaleWriteException;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The projection's write path (#15): edits to a rendered directory become admissions.
 *
 * <p>A coding agent that can edit the tree must not get a second, unguarded store. So every change
 * goes through {@link MemoryStore} with the authority {@link WriteAuthority#FILE_EDIT}, the scope's
 * write policy, dedup and contradiction detection, and the content hash the file was rendered from:
 *
 * <ul>
 *   <li>an edited record body or {@code memory.metadata} supersedes the record, never overwrites
 *       it: the old reading moves to {@code history/} on the next render;
 *   <li>an edit that changes nothing the content hash covers is a no-op;
 *   <li>a deleted record file retires the record as {@code RETRACTED}; nothing is hard-deleted;
 *   <li>malformed front matter, a changed store-owned key, an edit under {@code history/}, and a
 *       file the store does not know are refused with a message naming the cause, and the file is
 *       left exactly as the editor left it;
 *   <li>a file rendered from a version that is no longer current is a conflict, not a write.
 * </ul>
 *
 * <p>Every write carries {@code file:<path>} as its writer, so the admission journal records the
 * file a change came from. Navigation files ({@code index.md}, {@code MEMORY.md}, {@code log.md},
 * {@code history/index.md}, {@code history/CLOSED.md}) are regenerated, never read: they are views.
 */
public final class ProjectionWriteBack {

  /** What happened to one file. */
  public enum Kind {
    /** The record was superseded by the edited reading. */
    SUPERSEDED,
    /** The file changed, but nothing the content hash covers did. */
    UNCHANGED,
    /** The file was deleted, and the record retired as retracted. */
    RETRACTED,
    /** The edit was not admitted; the file is left as it is. */
    REFUSED,
    /** The file was rendered from a version that is no longer current; nothing was written. */
    CONFLICT
  }

  /**
   * One file's outcome.
   *
   * @param path relative to the projection root
   * @param recordId the record the file renders, or empty for a file the store does not know
   * @param kind what happened
   * @param detail the new reading's id, or why nothing was written
   */
  public record Change(String path, String recordId, Kind kind, String detail) {}

  /**
   * The outcome of one {@link #apply}.
   *
   * @param changes one entry per file that differed from the render, in path order
   * @param render the re-render that followed, which kept every refused or conflicting file
   */
  public record Report(List<Change> changes, Projection.Report render) {
    public Report {
      changes = List.copyOf(changes);
    }

    /** The changes of one kind. */
    public List<Change> of(Kind kind) {
      return changes.stream().filter(c -> c.kind() == kind).toList();
    }
  }

  /** Keys an editor may change: the rest are the store's and must match the render. */
  private static final Set<String> EDITABLE = Set.of("description", "memory.metadata");

  /**
   * Metadata a new reading does not inherit: links the store maintains, and trust conferred by
   * verifying the old reading's content, which the edit replaced.
   */
  private static final Set<String> NOT_INHERITED =
      Set.of(
          MemoryStore.SUPERSEDED_BY_KEY,
          MemoryStore.SUPERSEDES_KEY,
          Trust.TRUST_KEY,
          WriteAuthority.KEY);

  private static final Pattern READING_SUFFIX = Pattern.compile("--[0-9a-f]{12}$");
  private static final String LINKS_MARKER = "\n\n<!-- memory:links -->\n";
  private static final Set<String> NAVIGATION =
      Set.of(
          Projection.INDEX,
          Projection.MEMORY_INDEX,
          Projection.LOG,
          Projection.HISTORY + Projection.INDEX,
          Projection.HISTORY + Projection.CLOSED);

  private ProjectionWriteBack() {}

  /**
   * Admits every change made to {@code dir} since it was rendered from {@code scope}, then
   * re-renders it, keeping the files that were refused or conflicted.
   */
  public static Report apply(
      MemoryStore store,
      MemoryScope scope,
      Path dir,
      Embedder embedder,
      AdmissionSettings settings,
      Instant now)
      throws IOException {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(dir, "dir");
    Objects.requireNonNull(embedder, "embedder");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(now, "now");

    var records = store.records(scope);
    var expected = Projection.renderTree(records, store.journalEntries(scope));
    var byPath = new TreeMap<String, MemoryRecord>();
    for (var record : records) {
      byPath.put(Projection.pathOf(record), record);
    }
    var onDisk = files(dir);

    var changes = new ArrayList<Change>();
    var keep = new HashSet<String>();
    var paths = new TreeMap<String, Boolean>();
    expected.keySet().forEach(p -> paths.put(p, Boolean.TRUE));
    onDisk.forEach(p -> paths.put(p, Boolean.TRUE));
    for (var path : paths.keySet()) {
      if (NAVIGATION.contains(path)) {
        continue;
      }
      var record = byPath.get(path);
      var present = onDisk.contains(path);
      if (record == null) {
        changes.add(unknown(dir, path, records));
        keep.add(path);
        continue;
      }
      if (!present) {
        changes.add(retract(store, scope, record, path, now));
        continue;
      }
      var text = Files.readString(dir.resolve(path), StandardCharsets.UTF_8);
      if (text.equals(expected.get(path))) {
        continue;
      }
      if (Projection.isClosed(record)) {
        changes.add(
            new Change(
                path,
                record.id(),
                Kind.REFUSED,
                "history/ is read-only: closed readings are kept"));
        keep.add(path);
        continue;
      }
      var change =
          edit(store, scope, record, path, text, expected.get(path), embedder, settings, now);
      changes.add(change);
      if (change.kind() == Kind.REFUSED || change.kind() == Kind.CONFLICT) {
        keep.add(path);
      }
    }
    var render = Projection.render(store, scope, dir, keep);
    return new Report(changes, render);
  }

  /**
   * A file no current render produces: a stale copy of a record that has since moved (a conflict),
   * or a file the store never wrote (refused; creating memories from files is #16's).
   */
  private static Change unknown(Path dir, String path, List<MemoryRecord> records)
      throws IOException {
    try {
      var parsed = FrontMatter.parse(Files.readString(dir.resolve(path), StandardCharsets.UTF_8));
      if (parsed.values().get("memory.id") instanceof String id) {
        for (var record : records) {
          if (record.id().equals(id)) {
            return new Change(
                path,
                id,
                Kind.CONFLICT,
                "memory "
                    + id
                    + " is no longer current at this path (it renders to "
                    + Projection.pathOf(record)
                    + "); re-render and edit again");
          }
        }
      }
    } catch (FrontMatter.Malformed ignored) {
      // Not a file the renderer wrote, so not a record's stale copy either.
    }
    return new Change(
        path,
        "",
        Kind.REFUSED,
        "no memory renders to this path; creating memories from files is not supported");
  }

  private static Change retract(
      MemoryStore store, MemoryScope scope, MemoryRecord record, String path, Instant now) {
    if (Projection.isClosed(record)) {
      // A deleted history file is restored by the re-render: closed readings are not the editor's.
      return new Change(path, record.id(), Kind.REFUSED, "history/ is read-only; restored");
    }
    try {
      store.invalidate(
          scope,
          record.id(),
          record.contentHash(),
          InvalidationReason.RETRACTED,
          "file:" + path,
          now);
      return new Change(path, record.id(), Kind.RETRACTED, "retired as RETRACTED");
    } catch (StaleWriteException e) {
      return new Change(path, record.id(), Kind.CONFLICT, e.getMessage());
    }
  }

  private static Change edit(
      MemoryStore store,
      MemoryScope scope,
      MemoryRecord record,
      String path,
      String text,
      String rendered,
      Embedder embedder,
      AdmissionSettings settings,
      Instant now) {
    FrontMatter.Parsed edited;
    FrontMatter.Parsed original;
    try {
      edited = FrontMatter.parse(text);
    } catch (FrontMatter.Malformed e) {
      return new Change(
          path, record.id(), Kind.REFUSED, "malformed front matter: " + e.getMessage());
    }
    try {
      original = FrontMatter.parse(rendered);
    } catch (FrontMatter.Malformed e) {
      throw new IllegalStateException("the renderer wrote front matter it cannot read: " + e, e);
    }
    var hash = edited.values().get("memory.contentHash");
    if (!record.contentHash().equals(hash)) {
      return new Change(
          path,
          record.id(),
          Kind.CONFLICT,
          "the file was rendered from version "
              + hash
              + " and the memory is now "
              + record.contentHash()
              + "; re-render and edit again");
    }
    var keys = new java.util.TreeSet<String>();
    keys.addAll(edited.values().keySet());
    keys.addAll(original.values().keySet());
    for (var key : keys) {
      if (!EDITABLE.contains(key)
          && !Objects.equals(edited.values().get(key), original.values().get(key))) {
        return new Change(
            path,
            record.id(),
            Kind.REFUSED,
            "'" + key + "' is the store's, not the editor's: edit the body or memory.metadata");
      }
    }
    var metadata = new LinkedHashMap<String, String>();
    var declared = edited.values().get("memory.metadata");
    if (declared instanceof Map<?, ?> map) {
      for (var entry : map.entrySet()) {
        if (!NOT_INHERITED.contains((String) entry.getKey())) {
          metadata.put((String) entry.getKey(), (String) entry.getValue());
        }
      }
    } else if (declared != null) {
      return new Change(path, record.id(), Kind.REFUSED, "'memory.metadata' must be a mapping");
    }
    metadata.put(WriteAuthority.KEY, WriteAuthority.FILE_EDIT.name());
    var content = content(edited.body());
    var candidate =
        MemoryRecord.create(
            readingId(record.id(), content, metadata),
            record.scope(),
            record.typeId(),
            content,
            metadata,
            now);
    var unchanged = new LinkedHashMap<>(record.metadata());
    NOT_INHERITED.forEach(unchanged::remove);
    unchanged.remove(com.integrallis.memory.api.provenance.Verification.VERIFIED_KEY);
    var probe = new LinkedHashMap<>(metadata);
    probe.remove(WriteAuthority.KEY);
    if (content.equals(record.content()) && probe.equals(unchanged)) {
      return new Change(
          path, record.id(), Kind.UNCHANGED, "only derived or store-owned text changed");
    }
    try {
      var decision =
          store.supersede(
              scope,
              record.id(),
              record.contentHash(),
              candidate,
              embedder.embed(content),
              settings,
              d -> {},
              now,
              "file:" + path);
      return switch (decision) {
        case AdmissionDecision.Refused refused ->
            new Change(path, record.id(), Kind.REFUSED, refused.reason());
        case AdmissionDecision.ExactDuplicate duplicate
            when duplicate.existingId().equals(record.id()) ->
            new Change(path, record.id(), Kind.UNCHANGED, "content hash unchanged");
        case AdmissionDecision.ExactDuplicate duplicate ->
            new Change(path, record.id(), Kind.SUPERSEDED, duplicate.existingId());
        default -> new Change(path, record.id(), Kind.SUPERSEDED, candidate.id());
      };
    } catch (StaleWriteException e) {
      return new Change(path, record.id(), Kind.CONFLICT, e.getMessage());
    }
  }

  /** The body up to the links trailer, without the newline the renderer adds. */
  static String content(String body) {
    var trailer = body.indexOf(LINKS_MARKER);
    var content = trailer >= 0 ? body.substring(0, trailer + 1) : body;
    return content.endsWith("\n") ? content.substring(0, content.length() - 1) : content;
  }

  /**
   * The new reading's id: the record's base id and a digest of what the edit says, so applying the
   * same edit twice names the same reading.
   */
  static String readingId(String id, String content, Map<String, String> metadata) {
    var base = READING_SUFFIX.matcher(id).replaceFirst("");
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      digest.update(content.getBytes(StandardCharsets.UTF_8));
      for (var entry : new TreeMap<>(metadata).entrySet()) {
        digest.update((byte) 0x1F);
        digest.update(entry.getKey().getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0x1F);
        digest.update(entry.getValue().getBytes(StandardCharsets.UTF_8));
      }
      return base + "--" + HexFormat.of().formatHex(digest.digest()).substring(0, 12);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required of every JVM", e);
    }
  }

  private static Set<String> files(Path dir) throws IOException {
    var out = new HashSet<String>();
    if (!Files.isDirectory(dir)) {
      return out;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      for (var file : walk.filter(Files::isRegularFile).toList()) {
        var rel = dir.relativize(file).toString().replace('\\', '/');
        var name = rel.substring(rel.lastIndexOf('/') + 1);
        if (rel.endsWith(".md") && !name.startsWith(".")) {
          out.add(rel);
        }
      }
    }
    return out;
  }
}
