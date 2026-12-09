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
 *   <li>a deleted record file retires the record as {@code RETRACTED}, where the write policy lets
 *       the editor retire and the record is neither pinned nor above REPORTED trust (#490); nothing
 *       is hard-deleted. Only a file the last render wrote counts as deleted (#623): by default a
 *       file this machine's last render recorded in its {@link RenderState} file, so a committed or
 *       forged {@code index.md} line retracts nothing; a memory admitted since that render has no
 *       file yet, and the re-render writes it;
 *   <li>an edit of a pinned record, or of one above REPORTED trust, is refused as its deletion is
 *       (#549), and the re-render restores the file;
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

  /**
   * What a missing record file is checked against before it counts as deleted (#623).
   *
   * <p>{@link #RENDER_STATE} is the default, for a directory on this machine. {@link #INDEX} is for
   * a directory that is a temporary copy of someone else's, as {@code POST /api/v1/projection/sync}
   * writes one: it holds no local state, so the {@code index.md} it was sent is the only evidence,
   * and a remote {@code memory sync} sends an index restricted to its own state ({@link
   * RenderState#restrictIndexes}).
   */
  public enum DeletionEvidence {
    /**
     * The files both this machine's last render recorded ({@link RenderState}) and the {@code
     * index.md} on disk lists: the state rules out a forged or committed line, the index a file a
     * git checkout, reset or pull removed. With no state file, no missing file is a deletion until
     * the next render writes one.
     */
    RENDER_STATE,
    /** The record files {@code index.md} and {@code history/index.md} list. */
    INDEX
  }

  /** What happened to one file. */
  public enum Kind {
    /** A new file became a new memory (#16: an agent's MemoryCreate). */
    CREATED,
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

  /**
   * What the scope looks like to the caller: the records and journal lines it may read, which the
   * write path compares the directory with and renders back into it.
   *
   * @param records the scope's records as the caller is shown them
   * @param journal the journal lines the caller may read, or empty when none is readable
   * @param construction the scope's construction revision (#55), which {@code index.md} carries, so
   *     the write path's re-render writes the same index every other render writes
   * @param policy how MEMORY.md is capped (#135), so the write path compares with and renders the
   *     same files the caller's served projection holds
   */
  public record Snapshot(
      List<MemoryRecord> records,
      java.util.Optional<List<com.integrallis.memory.api.admission.AdmissionJournal.Entry>> journal,
      java.util.Optional<com.integrallis.memory.api.provenance.Construction.Revision> construction,
      ProjectionPolicy policy) {
    public Snapshot {
      records = List.copyOf(records);
      Objects.requireNonNull(journal, "journal");
      Objects.requireNonNull(construction, "construction");
      Objects.requireNonNull(policy, "policy");
    }
  }

  /**
   * Who applies the changes, as the surfaces reach this path (memory-facade's {@code
   * syncProjection}): the caller's checks, run before anything of a file is written, and the
   * caller's view of the scope. A check that throws refuses that file only, with the exception's
   * message, and the other files still apply.
   *
   * @param admissible the caller's admission checks on each new or edited reading: answers the
   *     record to store (the PII policy may rewrite it), or throws to refuse it
   * @param retirable the caller's check before a deleted file retires its record: throws to refuse
   * @param view whose reach every admission, supersession and retirement acts with
   * @param snapshot the scope as the caller may read it, taken before the changes are read and
   *     again for the re-render
   * @param governor what every admission and supersession a file makes is reported to, as every
   *     other admitting path reports (#561): a host's consolidation tier sees an edit or a
   *     contradicting new file this way (#267)
   */
  public record Caller(
      java.util.function.UnaryOperator<MemoryRecord> admissible,
      java.util.function.Consumer<MemoryRecord> retirable,
      com.integrallis.memory.core.MemoryStore.CandidateAccess view,
      java.util.function.Supplier<Snapshot> snapshot,
      com.integrallis.memory.api.admission.MemoryGovernor governor) {
    public Caller {
      Objects.requireNonNull(admissible, "admissible");
      Objects.requireNonNull(retirable, "retirable");
      Objects.requireNonNull(view, "view");
      Objects.requireNonNull(snapshot, "snapshot");
      Objects.requireNonNull(governor, "governor");
    }

    /** No checks beyond the engine's, the whole scope readable, acting with {@code view}. */
    static Caller unchecked(
        MemoryStore store,
        MemoryScope scope,
        com.integrallis.memory.core.MemoryStore.CandidateAccess view) {
      return new Caller(
          java.util.function.UnaryOperator.identity(),
          record -> {},
          view,
          () ->
              new Snapshot(
                  store.records(scope),
                  store.journalEntries(scope),
                  store.constructionOf(scope),
                  ProjectionPolicy.unlimited()),
          com.integrallis.memory.api.admission.MemoryGovernor.none());
    }
  }

  /** Keys an editor may change: the rest are the store's and must match the render. */
  private static final Set<String> EDITABLE = Set.of("description", "memory.metadata");

  /**
   * The PII notes the secured admission path writes ({@code SecuredMemoryStore.PII_METADATA_KEY},
   * {@code PII_SENSITIVITY_METADATA_KEY}; memory-security, which core does not depend on). They
   * describe the text the edit replaced, so a new reading never inherits them (#462). This path
   * runs on the unsecured engine, where no PII protector runs, so it cannot recompute them; it
   * keeps the old reading's access policy instead, so an edit never lowers a record's sensitivity.
   */
  private static final String PII_KEY = "pii";

  private static final String PII_SENSITIVITY_KEY = "piiSensitivity";

  /**
   * Metadata a new reading does not inherit: links the store maintains, and trust conferred by
   * verifying the old reading's content, which the edit replaced. Trust below REPORTED is put back
   * by {@code edit}: a held record stays held (#537).
   */
  private static final Set<String> NOT_INHERITED =
      Set.of(
          MemoryStore.SUPERSEDED_BY_KEY,
          MemoryStore.SUPERSEDES_KEY,
          Trust.TRUST_KEY,
          // What raised the old reading and who verified it describe that reading, not the edit
          // (#515 review).
          Trust.RAISED_BY_KEY,
          com.integrallis.memory.api.provenance.Verification.VERIFIED_KEY,
          WriteAuthority.KEY,
          PII_KEY,
          PII_SENSITIVITY_KEY);

  private static final Pattern LINK_LINE =
      Pattern.compile("^(?:Supersedes|Superseded by) \\[[^\\]]+\\]\\([^)\\s]+\\.md\\)$");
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
   * Whether {@code path} is navigation a render writes, never read back as a memory: the indexes
   * and the log always; a capped index's overflow page ({@code MORE-<n>.md}, #135) only when this
   * render writes it ({@code expected}) or this machine's last render did ({@code lastRender}), so
   * with the cap off a file of that name someone else wrote is read as any unknown file is (review
   * of #695).
   */
  private static boolean isNavigation(
      String path, java.util.Map<String, String> expected, Set<String> lastRender) {
    return NAVIGATION.contains(path)
        || (Projection.isOverflowPage(path)
            && (expected.containsKey(path) || lastRender.contains(path)));
  }

  /**
   * Admits every change made to {@code dir} since it was rendered from {@code scope} as {@link
   * WriteAuthority#FILE_EDIT}, then re-renders it, keeping the files that were refused or
   * conflicted.
   */
  public static Report apply(
      MemoryStore store,
      MemoryScope scope,
      Path dir,
      Embedder embedder,
      AdmissionSettings settings,
      Instant now,
      com.integrallis.memory.core.MemoryStore.CandidateAccess view)
      throws IOException {
    return apply(store, scope, dir, embedder, settings, now, WriteAuthority.FILE_EDIT, view);
  }

  /**
   * Admits every change as {@code authority}: the caller knows who edited the tree, for example
   * {@link WriteAuthority#AGENT_TOOL} after an agent's memory tool ran (#16).
   *
   * @throws IllegalArgumentException if {@code authority} is a system authority (#562), which only
   *     the engine states
   */
  public static Report apply(
      MemoryStore store,
      MemoryScope scope,
      Path dir,
      Embedder embedder,
      AdmissionSettings settings,
      Instant now,
      WriteAuthority authority,
      com.integrallis.memory.core.MemoryStore.CandidateAccess view)
      throws IOException {
    Objects.requireNonNull(view, "view");
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    return apply(
        store,
        scope,
        dir,
        embedder,
        settings,
        now,
        authority,
        Caller.unchecked(store, scope, view),
        DeletionEvidence.RENDER_STATE);
  }

  /**
   * Admits every change as {@code authority}, held to {@code caller}'s checks and read against
   * {@code caller}'s snapshot of the scope: what a surface applies for a principal. A record
   * outside the snapshot is never rendered into {@code dir}, and its absence there is never read as
   * a deletion. A missing file counts as deleted only as {@code evidence} vouches for it: on this
   * machine {@link DeletionEvidence#RENDER_STATE}.
   *
   * @throws IllegalArgumentException if {@code authority} is a system authority (#562)
   */
  public static Report apply(
      MemoryStore store,
      MemoryScope scope,
      Path dir,
      Embedder embedder,
      AdmissionSettings settings,
      Instant now,
      WriteAuthority authority,
      Caller caller,
      DeletionEvidence evidence)
      throws IOException {
    Objects.requireNonNull(caller, "caller");
    Objects.requireNonNull(evidence, "evidence");
    Objects.requireNonNull(authority, "authority");
    if (com.integrallis.memory.api.provenance.EngineProvenance.isSystemAuthority(authority)) {
      // Only the engine may state a system authority (#562): an edit admitted as CONSOLIDATION
      // would pass for the engine's own derivation.
      throw new IllegalArgumentException(
          "a projection edit may not be admitted as " + authority + ": only the engine states it");
    }
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(dir, "dir");
    Objects.requireNonNull(embedder, "embedder");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(now, "now");

    var snapshot = caller.snapshot().get();
    if (!Projection.isProjection(dir)) {
      // Nothing was rendered here, or the whole projection was removed: there are no edits to
      // read, and treating every memory's file as deleted would retract the entire scope. Render.
      return new Report(
          List.of(),
          Projection.render(
              dir,
              Set.of(),
              snapshot.records(),
              snapshot.journal(),
              snapshot.construction(),
              snapshot.policy(),
              null));
    }
    // The whole directory is read and checked before anything is admitted (review of #606): a
    // file outside the format refuses the sync here, not after some edits were already written.
    var listing = Projection.scan(dir);
    var onDisk = new HashSet<>(listing.files());
    var links = new HashSet<>(listing.links());
    var hardLinks = new HashSet<>(listing.hardLinks());
    // What each file held when it was read: the re-render replaces or deletes a file only while it
    // still holds this, so an edit made while the sync runs is left for the next one.
    var seen = new java.util.HashMap<String, String>();
    for (var file : onDisk) {
      // Never through a link (review round 2): a file swapped for one since the scan is refused
      // here, before anything is admitted, and every later parse reads this text, not the file.
      var text = Projection.readRegular(dir.resolve(file));
      if (text == null) {
        throw new IllegalStateException(
            dir + " changed while it was read: " + file + " is no longer a regular file");
      }
      seen.put(file, text);
    }
    var records = snapshot.records();
    var expected =
        Projection.renderTree(
            records, snapshot.journal(), snapshot.policy(), snapshot.construction());
    // What the last render wrote: a record whose file is absent was deleted only if it was there.
    // Locally that is the render's own record of it (#623), never the committed index.md.
    // Both must vouch for it (review of #650): the state alone would read a git checkout, reset
    // or pull that removed committed files (the ignored state file stays) as deletions, and the
    // index alone can be forged or committed. A line the state does not list counts nothing.
    var lastRender = RenderState.read(dir).orElse(Set.of());
    var rendered = new HashSet<>(RenderState.listed(seen));
    if (evidence == DeletionEvidence.RENDER_STATE) {
      rendered.retainAll(lastRender);
    }
    var byPath = new TreeMap<String, MemoryRecord>();
    for (var record : records) {
      byPath.put(Projection.pathOf(record), record);
    }

    var changes = new ArrayList<Change>();
    var keep = new HashSet<String>();
    var paths = new TreeMap<String, Boolean>();
    expected.keySet().forEach(p -> paths.put(p, Boolean.TRUE));
    onDisk.forEach(p -> paths.put(p, Boolean.TRUE));
    links.forEach(p -> paths.put(p, Boolean.TRUE));
    hardLinks.forEach(p -> paths.put(p, Boolean.TRUE));
    // A current record's file that is missing from its own path but present, intact, under
    // another name was renamed (an agent's MemoryRename), not deleted: the record is read from
    // the new name and the canonical name is restored on re-render.
    var moved = new TreeMap<String, String>();
    for (var path : onDisk) {
      if (expected.containsKey(path) || isNavigation(path, expected, lastRender)) {
        continue;
      }
      var id = idOf(seen, path);
      for (var record : records) {
        var canonical = Projection.pathOf(record);
        if (record.id().equals(id)
            && !Projection.isClosed(record)
            && !onDisk.contains(canonical)
            && !moved.containsKey(canonical)) {
          moved.put(canonical, path);
        }
      }
    }
    for (var path : paths.keySet()) {
      if (hardLinks.contains(path)) {
        // Its contents are shared with a file outside the projection (review round 2): reading it
        // could admit that file, and replacing it would be invisible to the other name.
        changes.add(
            new Change(
                path,
                byPath.containsKey(path) ? byPath.get(path).id() : "",
                Kind.REFUSED,
                "a hard link: its contents are shared with another file; left as it is"));
        keep.add(path);
        continue;
      }
      if (links.contains(path)) {
        // Never read, written through or deleted (review of #606): a link could point anywhere,
        // and reading it would admit whatever it points at.
        changes.add(
            new Change(
                path,
                byPath.containsKey(path) ? byPath.get(path).id() : "",
                Kind.REFUSED,
                "a symbolic link: projection files are regular files; left as it is"));
        keep.add(path);
        continue;
      }
      if (isNavigation(path, expected, lastRender) || moved.containsValue(path)) {
        continue;
      }
      var record = byPath.get(path);
      var source = moved.getOrDefault(path, path);
      var present = onDisk.contains(source);
      if (record == null) {
        var change =
            unknown(caller, store, scope, seen, path, records, embedder, settings, now, authority);
        changes.add(change);
        if (change.kind() != Kind.CREATED && change.kind() != Kind.UNCHANGED) {
          keep.add(path);
        }
        continue;
      }
      if (!present) {
        if (rendered.contains(path)) {
          changes.add(retract(caller, store, scope, record, path, now, authority, evidence));
        }
        // Otherwise the record is newer than the render (admitted, superseded or closed since): it
        // has no file yet, and the re-render writes it.
        continue;
      }
      var text = seen.get(source);
      if (!source.equals(path) && text.equals(expected.get(path))) {
        changes.add(
            new Change(
                source, record.id(), Kind.UNCHANGED, "renamed from " + path + "; name restored"));
        continue;
      }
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
          edit(
              caller,
              store,
              scope,
              record,
              source,
              text,
              expected.get(path),
              embedder,
              settings,
              now,
              authority);
      changes.add(change);
      if ((change.kind() == Kind.REFUSED && !change.detail().endsWith(RESTORED))
          || change.kind() == Kind.CONFLICT) {
        keep.add(source);
      }
    }
    var after = caller.snapshot().get();
    var render =
        Projection.render(
            dir,
            keep,
            after.records(),
            after.journal(),
            after.construction(),
            after.policy(),
            seen);
    return new Report(changes, render);
  }

  /**
   * A retraction's detail under {@link DeletionEvidence#INDEX}: what it rests on (owner decision
   * 2026-12-06, review of #606).
   */
  public static final String RETRACTED_DETAIL = "retracted: listed in index.md, file missing";

  /** A retraction's detail under {@link DeletionEvidence#RENDER_STATE} (#623). */
  public static final String RETRACTED_LOCAL_DETAIL =
      "retracted: written by the last local render and listed in index.md, file missing";

  /** The suffix of a refusal whose file the re-render restores rather than keeps. */
  private static final String RESTORED = "; restored";

  /**
   * A file no current render produces: a stale copy of a record that has since moved (a conflict),
   * or a file the store never wrote (refused; creating memories from files is #16's).
   */
  private static Change unknown(
      Caller caller,
      MemoryStore store,
      MemoryScope scope,
      java.util.Map<String, String> seen,
      String path,
      List<MemoryRecord> records,
      Embedder embedder,
      AdmissionSettings settings,
      Instant now,
      WriteAuthority authority)
      throws IOException {
    try {
      var parsed = FrontMatter.parse(seen.get(path));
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
    return create(caller, store, scope, seen, path, records, embedder, settings, now, authority);
  }

  /**
   * A new root file becomes a new memory (#16): what an agent's {@code MemoryCreate} writes. The
   * header is read as {@code AutoMemoryTools} writes it ({@link AgentHeader}); the file's stem is
   * the id, its {@code type} the type id ({@code semantic} when absent), its body the content.
   */
  private static Change create(
      Caller caller,
      MemoryStore store,
      MemoryScope scope,
      java.util.Map<String, String> seen,
      String path,
      List<MemoryRecord> records,
      Embedder embedder,
      AdmissionSettings settings,
      Instant now,
      WriteAuthority authority)
      throws IOException {
    if (path.contains("/")) {
      return new Change(path, "", Kind.REFUSED, "new memories are created at the root only");
    }
    var id = path.substring(0, path.length() - ".md".length());
    if (!Projection.fileStem(id).equals(id)) {
      return new Change(
          path,
          "",
          Kind.REFUSED,
          "'"
              + id
              + "' cannot be a memory's file name: use lower-case letters, digits, '.', '_' and"
              + " '-', not starting with 'm-' or a reserved name");
    }
    for (var record : records) {
      if (record.id().equals(id)) {
        return new Change(path, id, Kind.REFUSED, MemoryStore.idInUse(id));
      }
    }
    AgentHeader.Parsed header;
    try {
      header = AgentHeader.parse(seen.get(path));
    } catch (FrontMatter.Malformed e) {
      return new Change(path, "", Kind.REFUSED, "malformed front matter: " + e.getMessage());
    }
    if (header.content().isBlank()) {
      return new Change(path, "", Kind.REFUSED, "a new memory needs a body");
    }
    var record =
        MemoryRecord.create(
            id,
            scope,
            header.type().orElse(com.integrallis.memory.api.model.MemoryType.SEMANTIC.id()),
            header.content(),
            Map.of(WriteAuthority.KEY, authority.name()),
            now);
    try {
      record = Objects.requireNonNull(caller.admissible().apply(record), "admissible record");
    } catch (RuntimeException refusedByCaller) {
      return new Change(path, id, Kind.REFUSED, String.valueOf(refusedByCaller.getMessage()));
    }
    var decision =
        store.admit(
            record,
            embedder.embed(record.content()),
            settings,
            caller.governor(),
            now,
            caller.view());
    return switch (decision) {
      case AdmissionDecision.Refused refused ->
          new Change(path, id, Kind.REFUSED, refused.reason());
      case AdmissionDecision.ExactDuplicate duplicate ->
          new Change(
              path,
              duplicate.existingId(),
              Kind.UNCHANGED,
              "duplicate of " + duplicate.existingId() + "; the file is replaced by its render");
      default -> new Change(path, id, Kind.CREATED, id);
    };
  }

  /** The {@code memory.id} a file declares, or null when it declares none or cannot be read. */
  private static String idOf(java.util.Map<String, String> seen, String path) {
    try {
      var parsed = FrontMatter.parse(seen.get(path));
      return parsed.values().get("memory.id") instanceof String id ? id : null;
    } catch (FrontMatter.Malformed e) {
      return null;
    }
  }

  private static Change retract(
      Caller caller,
      MemoryStore store,
      MemoryScope scope,
      MemoryRecord record,
      String path,
      Instant now,
      WriteAuthority authority,
      DeletionEvidence evidence) {
    if (Projection.isClosed(record)) {
      // A deleted history file is restored by the re-render: closed readings are not the editor's.
      return new Change(path, record.id(), Kind.REFUSED, "history/ is read-only" + RESTORED);
    }
    try {
      caller.retirable().accept(record);
    } catch (RuntimeException refusedByCaller) {
      return new Change(path, record.id(), Kind.REFUSED, refusedByCaller.getMessage() + RESTORED);
    }
    try {
      // Through the gates every other retire path applies (#490): the write policy for the
      // editor's authority, then the pin and the trust gate. An editor holds no credential, so it
      // retires at REPORTED, the trust a file edit's new reading takes.
      var refusal =
          store.retireAsCaller(
              scope,
              record.id(),
              record.contentHash(),
              InvalidationReason.RETRACTED,
              authority,
              Trust.REPORTED,
              writerOf(authority, path),
              now,
              caller.view());
      if (refusal != null) {
        return new Change(path, record.id(), Kind.REFUSED, refusal + RESTORED);
      }
      // The detail names the evidence the deletion rests on, so it is never silent: over REST
      // the index.md the caller sent, locally the render's own record of what it wrote (#623).
      return new Change(
          path,
          record.id(),
          Kind.RETRACTED,
          evidence == DeletionEvidence.INDEX ? RETRACTED_DETAIL : RETRACTED_LOCAL_DETAIL);
    } catch (StaleWriteException e) {
      return new Change(path, record.id(), Kind.CONFLICT, e.getMessage());
    }
  }

  private static Change edit(
      Caller caller,
      MemoryStore store,
      MemoryScope scope,
      MemoryRecord record,
      String path,
      String text,
      String rendered,
      Embedder embedder,
      AdmissionSettings settings,
      Instant now,
      WriteAuthority authority) {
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
        // Neither the store's links nor any provenance only the engine stamps (EngineProvenance):
        // a file edit is a caller's write.
        if (!NOT_INHERITED.contains((String) entry.getKey())
            && com.integrallis.memory.api.provenance.EngineProvenance.reservedKeyIn(
                    Map.of((String) entry.getKey(), ""))
                .isEmpty()) {
          metadata.put((String) entry.getKey(), (String) entry.getValue());
        }
      }
    } else if (declared != null) {
      return new Change(path, record.id(), Kind.REFUSED, "'memory.metadata' must be a mapping");
    }
    metadata.put(WriteAuthority.KEY, authority.name());
    // A record held below REPORTED (an UNTRUSTED source's, kept for review) is not released by
    // editing its file (#537): the new reading keeps the lower trust, as PUT and the embedded CLI
    // update do (TrustCredentials.Grant.over). Nothing is recorded as raising it.
    var previousTrust = Trust.of(record.metadata());
    if (previousTrust.compareTo(Trust.REPORTED) < 0) {
      metadata.put(Trust.TRUST_KEY, previousTrust.declared());
    }
    var trailer = trailerProblem(edited.body());
    if (trailer != null) {
      return new Change(path, record.id(), Kind.REFUSED, trailer);
    }
    var content = content(edited.body());
    // An edited value does not inherit the attestation of the value it replaces (#59): the
    // computation produced the old text, not the editor's. An attestation the editor changed in
    // memory.metadata is theirs to declare and stays, for a validator to check.
    var inherited =
        com.integrallis.memory.api.provenance.Attestation.of(metadata)
            .equals(com.integrallis.memory.api.provenance.Attestation.of(record.metadata()));
    if (!content.equals(record.content()) && inherited) {
      com.integrallis.memory.api.provenance.Attestation.strip(metadata);
    }
    var candidate =
        MemoryRecord.create(
                readingId(record.id(), content, metadata),
                record.scope(),
                record.typeId(),
                content,
                metadata,
                now)
            .withAccess(record.access());
    var unchanged =
        new LinkedHashMap<>(
            com.integrallis.memory.api.provenance.EngineProvenance.withoutReserved(
                record.metadata()));
    NOT_INHERITED.forEach(unchanged::remove);
    unchanged.remove(com.integrallis.memory.api.provenance.Verification.VERIFIED_KEY);
    var probe = new LinkedHashMap<>(metadata);
    probe.remove(WriteAuthority.KEY);
    probe.remove(Trust.TRUST_KEY);
    if (content.equals(record.content()) && probe.equals(unchanged)) {
      return new Change(
          path, record.id(), Kind.UNCHANGED, "only derived or store-owned text changed");
    }
    try {
      candidate = Objects.requireNonNull(caller.admissible().apply(candidate), "admissible record");
    } catch (RuntimeException refusedByCaller) {
      return new Change(
          path, record.id(), Kind.REFUSED, String.valueOf(refusedByCaller.getMessage()));
    }
    try {
      // A pinned record, or one above the editor's trust, is not the editor's to replace (#549),
      // as it is not the editor's to retire by deleting its file (#490). An editor holds no
      // credential, so it edits at REPORTED; the file is restored on re-render.
      var refusal =
          store.editRefusal(
              scope,
              record.id(),
              record.contentHash(),
              authority,
              Trust.REPORTED,
              writerOf(authority, path),
              now,
              caller.view());
      if (refusal != null) {
        return new Change(path, record.id(), Kind.REFUSED, refusal + RESTORED);
      }
      var decision =
          store.supersede(
              scope,
              record.id(),
              record.contentHash(),
              candidate,
              embedder.embed(candidate.content()),
              settings,
              caller.governor(),
              now,
              writerOf(authority, path),
              caller.view());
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

  /**
   * The writer id a change carries: the file, and the authority when it is not a plain file edit,
   * so the journal says both where a change came from and who made it.
   */
  private static String writerOf(WriteAuthority authority, String path) {
    return authority == WriteAuthority.FILE_EDIT
        ? "file:" + path
        : "file:" + path + " (" + authority + ")";
  }

  /**
   * Why the text after the links marker is not navigation, or null. Text added there (an append at
   * the end of the file) would otherwise be silently dropped, since the content ends at the marker.
   */
  static String trailerProblem(String body) {
    var at = body.indexOf(LINKS_MARKER);
    if (at < 0) {
      return null;
    }
    for (var line : body.substring(at + LINKS_MARKER.length()).split("\n", -1)) {
      if (!line.isEmpty() && !LINK_LINE.matcher(line).matches()) {
        return "text after the '<!-- memory:links -->' line is not part of the memory: move it"
            + " above that line";
      }
    }
    return null;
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
}
