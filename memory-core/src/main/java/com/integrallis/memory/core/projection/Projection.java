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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.AuthoredStatus;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.core.MemoryStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Renders one scope of a {@link MemoryStore} as a read-only directory of Markdown files (#14), in
 * the format {@code docs/projection-format.md} fixes: one file per record, {@code MEMORY.md},
 * {@code log.md}, and the closed readings under {@code history/}.
 *
 * <p>A projection is a view. The store stays the record of truth, and rendering never changes it.
 * The same store state renders a byte-identical tree, and a re-render rewrites only the files whose
 * bytes changed and deletes the files of the previous render that no longer exist, so the directory
 * diffs like the store does.
 *
 * <p>{@link #render} refuses a directory it cannot recognise as a projection: it deletes files, and
 * deleting a stranger's {@code .md} files because a caller pointed at the wrong path is not a
 * mistake to make quietly.
 */
public final class Projection {

  /** The format version, written to {@code index.md} as {@code memory.projection}. */
  public static final int FORMAT_VERSION = 1;

  static final String INDEX = "index.md";
  static final String MEMORY_INDEX = "MEMORY.md";
  static final String LOG = "log.md";
  static final String HISTORY = "history/";
  static final String CLOSED = "CLOSED.md";

  private static final String LINKS_MARKER = "<!-- memory:links -->";
  private static final String MEMORY_DESCRIPTION =
      "Index of the current memories in this projection.";
  private static final String CLOSED_DESCRIPTION =
      "Superseded and retracted readings, kept for audit; none of them is current.";
  private static final String CLOSED_HOOK =
      "superseded and retracted readings, kept for audit; none of them is current";
  private static final int HOOK_LIMIT = 150;

  /** The file-name rule a memory's id must meet to be its own file name, as a regex. */
  static final String VERBATIM_NAME_RULE = "^[a-z0-9][a-z0-9_.-]*$";

  private static final Pattern VERBATIM_NAME = Pattern.compile(VERBATIM_NAME_RULE);
  private static final Set<String> RESERVED_NAMES =
      Set.of("index", "log", "memory", "closed", "agents", "readme");

  /**
   * Stems an overflow page takes ({@code MORE-<n>}, #135), in any case: a record named so is
   * written under a hashed name, so its file never collides with a page on a case-insensitive file
   * system (review of #695).
   */
  private static final Pattern RESERVED_OVERFLOW_STEM =
      Pattern.compile("^more-[0-9]+$", Pattern.CASE_INSENSITIVE);

  private static final String PROJECTION_MARKER = "\nmemory.projection: ";

  /**
   * What a render did.
   *
   * @param current records rendered at the root
   * @param closed records rendered under {@code history/}
   * @param journalLines journal entries rendered into {@code log.md}
   * @param journalReadable false when the store had no readable journal, so {@code log.md} says so
   *     instead of listing entries
   * @param written files whose bytes changed, relative to the projection root
   * @param removed files of the previous render that no longer exist, relative to the root
   */
  public record Report(
      int current,
      int closed,
      int journalLines,
      boolean journalReadable,
      List<String> written,
      List<String> removed) {

    public Report {
      written = List.copyOf(written);
      removed = List.copyOf(removed);
    }
  }

  private Projection() {}

  /**
   * Renders {@code scope}'s segment into {@code dir}, creating it when absent.
   *
   * @throws IllegalStateException when {@code dir} holds anything other than a previous projection
   */
  public static Report render(MemoryStore store, MemoryScope scope, Path dir) throws IOException {
    return render(store, scope, dir, Set.of());
  }

  /**
   * Renders like {@link #render(MemoryStore, MemoryScope, Path)}, but leaves the files named in
   * {@code keep} exactly as they are: neither rewritten nor deleted. The write path (#15) keeps a
   * file it refused, so the edit and the reason it was refused can both still be read.
   *
   * @param keep paths relative to {@code dir}
   */
  public static Report render(MemoryStore store, MemoryScope scope, Path dir, Set<String> keep)
      throws IOException {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    return render(
        dir, keep, store.records(scope), store.journalEntries(scope), store.constructionOf(scope));
  }

  /**
   * Renders these records and journal entries into {@code dir} as {@link #render(MemoryStore,
   * MemoryScope, Path, Set)} does: the snapshot a caller may read (memory-facade passes the records
   * and journal lines the principal may see, as its read-only projection does), so a render never
   * writes a file its caller could not read.
   *
   * @param keep paths relative to {@code dir}, left exactly as they are
   * @param construction the scope's construction revision (#55), written into {@code index.md} as
   *     every render writes it
   */
  static Report render(
      Path dir,
      Set<String> keep,
      List<MemoryRecord> records,
      Optional<List<AdmissionJournal.Entry>> journal,
      Optional<com.integrallis.memory.api.provenance.Construction.Revision> construction)
      throws IOException {
    return render(dir, keep, records, journal, construction, ProjectionPolicy.unlimited(), null);
  }

  /**
   * Renders as {@link #render(Path, Set, List, Optional, Optional)} does, replacing or deleting a
   * file only while it still holds what {@code seen} says it held when the caller read the
   * directory (absent for a file that was not there): a file someone changed, added or removed
   * since is left as it now is, for the next sync to read (review of #606). With {@code seen} null
   * every file is rendered.
   *
   * @param policy how MEMORY.md is capped (#135); the same policy the caller's served projection
   *     uses
   * @param seen relative path to the text read before the changes were admitted, or null
   */
  static Report render(
      Path dir,
      Set<String> keep,
      List<MemoryRecord> records,
      Optional<List<AdmissionJournal.Entry>> journal,
      Optional<com.integrallis.memory.api.provenance.Construction.Revision> construction,
      ProjectionPolicy policy,
      java.util.Map<String, String> seen)
      throws IOException {
    Objects.requireNonNull(keep, "keep");
    Objects.requireNonNull(dir, "dir");
    Objects.requireNonNull(records, "records");
    Objects.requireNonNull(journal, "journal");
    Objects.requireNonNull(construction, "construction");
    var tree = renderTree(records, journal, policy, construction);

    var listing = scan(dir);
    var untouchable = new java.util.HashSet<String>(listing.links());
    untouchable.addAll(listing.hardLinks());
    for (var link : untouchable) {
      // The write path refuses each such file and keeps it; one that appeared after it read the
      // directory (seen non-null) is left alone too. A plain render refuses the directory.
      if (!keep.contains(link) && seen == null) {
        throw new IllegalStateException(
            dir
                + " holds a symbolic or hard link, which a projection never writes or follows: "
                + link);
      }
    }
    var existing = listing.files();
    Files.createDirectories(dir.resolve(HISTORY));
    requireContained(dir);
    var written = new ArrayList<String>();
    for (var file : tree.entrySet()) {
      if (keep.contains(file.getKey()) || untouchable.contains(file.getKey())) {
        continue;
      }
      var target = dir.resolve(file.getKey());
      if (Files.isSymbolicLink(target) || changedSince(seen, dir, file.getKey())) {
        continue;
      }
      var bytes = file.getValue().getBytes(StandardCharsets.UTF_8);
      if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
          && java.util.Arrays.equals(Files.readAllBytes(target), bytes)) {
        continue;
      }
      replace(target, file.getKey(), bytes);
      written.add(file.getKey());
    }
    var removed = new ArrayList<String>();
    for (var previous : existing) {
      if (!tree.containsKey(previous)
          && !keep.contains(previous)
          && !untouchable.contains(previous)
          && !changedSince(seen, dir, previous)) {
        Files.delete(dir.resolve(previous));
        removed.add(previous);
      }
    }
    // What this render left in place, for the local write path's deletion evidence (#623): a
    // committed index.md says what some render wrote, not what this machine's did.
    RenderState.record(dir, tree.keySet(), seen);
    var closed = (int) records.stream().filter(Projection::isClosed).count();
    return new Report(
        records.size() - closed,
        closed,
        journal.map(List::size).orElse(0),
        journal.isPresent(),
        written,
        removed);
  }

  /**
   * The projection's files for these records and journal entries, with the root index naming the
   * construction the scope was last built under (#55; empty for a scope built under none). This is
   * what {@link #render} writes and what a server serves, so both routes give one scope the same
   * {@code index.md}. Pure, like {@link #renderTree(List, Optional, ProjectionPolicy)}.
   *
   * @param construction the scope's latest construction revision ({@code
   *     MemoryStore.constructionOf(scope)})
   */
  public static SortedMap<String, String> renderTree(
      List<MemoryRecord> records,
      Optional<List<AdmissionJournal.Entry>> journal,
      ProjectionPolicy policy,
      Optional<com.integrallis.memory.api.provenance.Construction.Revision> construction) {
    Objects.requireNonNull(construction, "construction");
    var tree = renderTree(records, journal, policy);
    tree.put(INDEX, withConstruction(tree.get(INDEX), construction));
    return tree;
  }

  /**
   * The projection's files, relative path to content, for these records and journal entries. Pure:
   * the same arguments give the same map, which is what makes {@link #render} idempotent.
   *
   * @param policy controls MEMORY.md capping; {@link ProjectionPolicy#unlimited()} for the default
   */
  public static SortedMap<String, String> renderTree(
      List<MemoryRecord> records,
      Optional<List<AdmissionJournal.Entry>> journal,
      ProjectionPolicy policy) {
    Objects.requireNonNull(records, "records");
    Objects.requireNonNull(journal, "journal");
    Objects.requireNonNull(policy, "policy");
    var byId = new TreeMap<String, MemoryRecord>();
    for (var record : records) {
      byId.put(record.id(), record);
    }
    var current = byId.values().stream().filter(r -> !isClosed(r)).sorted(orderOf(policy)).toList();
    var closed = byId.values().stream().filter(Projection::isClosed).toList();

    var tree = new TreeMap<String, String>();
    tree.put(INDEX, rootIndex(current));
    tree.putAll(cappedMemoryIndex(current, policy));
    tree.put(LOG, log(journal));
    tree.put(HISTORY + INDEX, historyIndex(closed));
    tree.put(HISTORY + CLOSED, closedIndex(closed));
    // Built once: scanning every record for each record's predecessors is quadratic, and measured
    // at 2-3 s of a 10,000-record render before this map existed.
    var predecessors = new TreeMap<String, List<MemoryRecord>>();
    for (var record : byId.values()) {
      var successor = record.metadata().get(MemoryStore.SUPERSEDED_BY_KEY);
      if (successor != null) {
        predecessors.computeIfAbsent(successor, id -> new ArrayList<>()).add(record);
      }
    }
    for (var record : byId.values()) {
      tree.put(
          pathOf(record),
          recordFile(record, byId, predecessors.getOrDefault(record.id(), List.of())));
    }
    return tree;
  }

  private static java.util.Comparator<MemoryRecord> orderOf(ProjectionPolicy policy) {
    return switch (policy.selector()) {
      case BY_ID -> java.util.Comparator.comparing(MemoryRecord::id);
      case MOST_RECENT ->
          java.util.Comparator.comparing(
              MemoryRecord::validity, (a, b) -> b.validFrom().compareTo(a.validFrom()));
    };
  }

  private static SortedMap<String, String> cappedMemoryIndex(
      List<MemoryRecord> current, ProjectionPolicy policy) {
    var tree = new TreeMap<String, String>();
    if (!policy.isCapped()) {
      tree.put(MEMORY_INDEX, memoryIndex(current, Optional.empty()));
      return tree;
    }
    var whole = memoryIndex(current, Optional.empty());
    if ((policy.maxMemories() == 0 || current.size() <= policy.maxMemories())
        && withinCeilings(whole)
        && withinTokenBudget(whole, policy)) {
      tree.put(MEMORY_INDEX, whole);
      return tree;
    }
    // The entry/byte/line bound is checked first. Then count the complete rendered candidate,
    // including its actual overflow count. Token counts need not be monotonic under BPE merges,
    // so inspect each shorter prefix rather than binary-searching an assumed monotonic bound.
    int entryLimit = policy.maxMemories() == 0 ? current.size() : policy.maxMemories();
    var keep = keptWithinCeilings(current, entryLimit);
    while (keep >= 0) {
      var candidate =
          memoryIndex(
              current.subList(0, keep),
              keep < current.size() ? Optional.of(MORE + "0.md") : Optional.empty(),
              current.size() - keep);
      if (withinCeilings(candidate) && withinTokenBudget(candidate, policy)) break;
      keep--;
    }
    if (keep < 0)
      throw new IllegalStateException("projection token budget cannot fit index navigation");
    if (keep == current.size()) {
      tree.put(MEMORY_INDEX, memoryIndex(current, Optional.empty()));
      return tree;
    }
    int pageSize =
        policy.maxMemories() == 0 ? ProjectionPolicy.INDEX_MAX_LINES : policy.maxMemories();
    var kept = current.subList(0, keep);
    var overflow = current.subList(keep, current.size());
    int pages = Math.ceilDiv(overflow.size(), pageSize);
    var firstOverflow = Optional.of(MORE + "0.md");
    var index = memoryIndex(kept, firstOverflow, overflow.size());
    tree.put(MEMORY_INDEX, index);
    for (int i = 0; i < pages; i++) {
      var from = i * pageSize;
      var to = from + Math.min(pageSize, overflow.size() - from);
      var pageRecords = overflow.subList(from, to);
      var prev = i > 0 ? Optional.of(MORE + (i - 1) + ".md") : Optional.<String>empty();
      var next = i + 1 < pages ? Optional.of(MORE + (i + 1) + ".md") : Optional.<String>empty();
      tree.put(MORE + i + ".md", morePage(pageRecords, i, prev, next));
    }
    tree.put(INDEX, rootIndex(current, pages));
    return tree;
  }

  private static boolean withinTokenBudget(String index, ProjectionPolicy policy) {
    return policy.tokenBudget().map(budget -> budget.fits(index)).orElse(true);
  }

  private static final String MORE = "MORE-";

  private static final java.util.regex.Pattern OVERFLOW_PAGE =
      java.util.regex.Pattern.compile("^MORE-(0|[1-9][0-9]*)\\.md$");

  /**
   * Whether {@code path} is a capped index's overflow page ({@code MORE-<n>.md}, #135): navigation
   * a render writes, which the write path never reads back as a memory.
   */
  static boolean isOverflowPage(String path) {
    return OVERFLOW_PAGE.matcher(path).matches();
  }

  /** Whether a MEMORY.md is within {@link ProjectionPolicy}'s line and byte ceilings. */
  private static boolean withinCeilings(String index) {
    return index.chars().filter(c -> c == '\n').count() <= ProjectionPolicy.INDEX_MAX_LINES
        && index.getBytes(StandardCharsets.UTF_8).length <= ProjectionPolicy.INDEX_MAX_BYTES;
  }

  /**
   * How many of {@code current}, in order, a capped MEMORY.md lists: at most {@code maxMemories},
   * and no more than keep it, with its overflow line, within both ceilings.
   */
  private static int keptWithinCeilings(List<MemoryRecord> current, int maxMemories) {
    var overflow = Optional.of(MORE + "0.md");
    var fixed = memoryIndex(List.of(), overflow, current.size());
    long lines = fixed.chars().filter(c -> c == '\n').count();
    long bytes = fixed.getBytes(StandardCharsets.UTF_8).length;
    var keep = 0;
    var limit = Math.min(maxMemories, current.size());
    while (keep < limit) {
      var line = new StringBuilder();
      listing(line, current.get(keep), " — ");
      var lineBytes = line.toString().getBytes(StandardCharsets.UTF_8).length;
      if (lines + 1 > ProjectionPolicy.INDEX_MAX_LINES
          || bytes + lineBytes > ProjectionPolicy.INDEX_MAX_BYTES) {
        break;
      }
      lines++;
      bytes += lineBytes;
      keep++;
    }
    return keep;
  }

  private static String morePage(
      List<MemoryRecord> records, int page, Optional<String> previous, Optional<String> next) {
    var out = new StringBuilder();
    navigationFrontMatter(out, "memory-more", "MORE-" + page, moreDescription(page));
    for (var record : records) {
      listing(out, record, " — ");
    }
    previous.ifPresent(p -> out.append("\n[Previous page](").append(p).append(")\n"));
    next.ifPresent(n -> out.append("[Next page](").append(n).append(")\n"));
    return out.toString();
  }

  /** Whether a record renders under {@code history/}: its validity or its transaction closed. */
  public static boolean isClosed(MemoryRecord record) {
    return !record.validity().isOpenValidity() || !record.validity().isCurrentRecord();
  }

  /**
   * The record's file stem: the id itself when it is a safe, unreserved lower-case name, and a hash
   * of it otherwise. Verbatim names never start with {@code m-}, so the two cannot collide.
   */
  public static String fileStem(String id) {
    if (VERBATIM_NAME.matcher(id).matches()
        && !id.startsWith("m-")
        && !RESERVED_NAMES.contains(id.toLowerCase(Locale.ROOT))
        && !RESERVED_OVERFLOW_STEM.matcher(id).matches()) {
      return id;
    }
    try {
      var digest = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
      return "m-" + HexFormat.of().formatHex(digest).substring(0, 16);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required of every JVM", e);
    }
  }

  /**
   * The description rule: the content's first line, whitespace collapsed; over {@value #HOOK_LIMIT}
   * characters, the first 149 and an ellipsis; {@code (empty)} for blank content.
   */
  public static String description(String content) {
    var line = content.strip().split("\n", 2)[0].strip().replaceAll("\\s+", " ");
    if (line.isEmpty()) {
      return "(empty)";
    }
    return line.length() <= HOOK_LIMIT ? line : line.substring(0, HOOK_LIMIT - 1) + "…";
  }

  static String pathOf(MemoryRecord record) {
    return (isClosed(record) ? HISTORY : "") + fileStem(record.id()) + ".md";
  }

  // ---- navigation ----

  /**
   * The root index with the construction the scope was last built under (#55) added to its front
   * matter: {@code memory.construction.fingerprint} (the fingerprint, or {@code "none"} for a scope
   * built while no construction was installed), {@code memory.construction.revision} ({@code 0}
   * with none) and {@code memory.construction.since} (the instant the revision took effect, or
   * {@code "none"}). String values are double-quoted, as every string in this format is, so a YAML
   * reader yields strings rather than dates or numbers. A navigation file, so write-back never
   * reads it back.
   */
  static String withConstruction(
      String index,
      Optional<com.integrallis.memory.api.provenance.Construction.Revision> revision) {
    var fingerprint = revision.map(r -> r.construction().fingerprint()).orElse("none");
    var number =
        revision.map(com.integrallis.memory.api.provenance.Construction.Revision::number).orElse(0);
    var since = revision.map(r -> r.since().toString()).orElse("none");
    var lines =
        "memory.construction.fingerprint: \""
            + fingerprint
            + "\"\nmemory.construction.revision: "
            + number
            + "\nmemory.construction.since: \""
            + since
            + "\"\n";
    var marker = PROJECTION_MARKER + FORMAT_VERSION + "\n";
    var at = index.indexOf(marker);
    if (at < 0) {
      throw new IllegalStateException("root index has no " + PROJECTION_MARKER.strip() + " line");
    }
    var end = at + marker.length();
    return index.substring(0, end) + lines + index.substring(end);
  }

  private static String rootIndex(List<MemoryRecord> current) {
    return rootIndex(current, 0);
  }

  private static String moreDescription(int page) {
    return "More memories (page " + page + ").";
  }

  private static String rootIndex(List<MemoryRecord> current, int overflowPages) {
    var out = new StringBuilder();
    out.append("---\n")
        .append("okf_version: \"0.2\"\n")
        .append("memory.projection: ")
        .append(FORMAT_VERSION)
        .append('\n')
        .append("---\n")
        .append("# Memory\n\n");
    out.append("- [MEMORY](MEMORY.md) - ").append(MEMORY_DESCRIPTION).append('\n');
    for (var page = 0; page < overflowPages; page++) {
      out.append("- [MORE-")
          .append(page)
          .append("](MORE-")
          .append(page)
          .append(".md) - ")
          .append(moreDescription(page))
          .append('\n');
    }
    for (var record : current) {
      listing(out, record, " - ");
    }
    return out.toString();
  }

  private static String memoryIndex(List<MemoryRecord> current, Optional<String> morePage) {
    return memoryIndex(current, morePage, 0);
  }

  /**
   * MEMORY.md listing {@code current}; with {@code morePage}, one line linking the first overflow
   * page that says how many memories are not listed and that search reaches every one (#135).
   */
  private static String memoryIndex(
      List<MemoryRecord> current, Optional<String> morePage, int notListed) {
    var out = new StringBuilder();
    navigationFrontMatter(out, "memory-index", "MEMORY", MEMORY_DESCRIPTION);
    for (var record : current) {
      listing(out, record, " — ");
    }
    morePage.ifPresent(
        mp ->
            out.append("\n- [More memories](")
                .append(mp)
                .append(") — ")
                .append(notListed)
                .append(" more not listed here; search finds any of them")
                .append('\n'));
    out.append("- [Closed readings](history/CLOSED.md) — ").append(CLOSED_HOOK).append('\n');
    return out.toString();
  }

  private static String historyIndex(List<MemoryRecord> closed) {
    var out = new StringBuilder("# Closed readings\n\n");
    out.append("- [CLOSED](CLOSED.md) - ").append(CLOSED_DESCRIPTION).append('\n');
    for (var record : closed) {
      listing(out, record, " - ");
    }
    return out.toString();
  }

  private static String closedIndex(List<MemoryRecord> closed) {
    var out = new StringBuilder();
    navigationFrontMatter(out, "memory-history", "CLOSED", CLOSED_DESCRIPTION);
    for (var record : closed) {
      listing(out, record, " — ");
    }
    return out.toString();
  }

  private static void navigationFrontMatter(
      StringBuilder out, String type, String name, String description) {
    out.append("---\n");
    scalar(out, "type", type);
    scalar(out, "name", name);
    scalar(out, "description", description);
    out.append("---\n");
  }

  private static void listing(StringBuilder out, MemoryRecord record, String separator) {
    var stem = fileStem(record.id());
    out.append("- [")
        .append(stem)
        .append("](")
        .append(stem)
        .append(".md)")
        .append(separator)
        .append(description(record.content()))
        .append('\n');
  }

  // ---- record files ----

  private static String recordFile(
      MemoryRecord record, Map<String, MemoryRecord> byId, List<MemoryRecord> predecessors) {
    var out = new StringBuilder("---\n");
    var validity = record.validity();
    scalar(out, "type", record.typeId());
    scalar(out, "name", record.id());
    scalar(out, "description", description(record.content()));
    // A closed reading is deprecated whatever its author said; an open one carries the authored
    // status (#58) when it has one. The authored value itself stays in memory.metadata, which is
    // what the content hash is recomputed from and what a write-back edits.
    var status =
        isClosed(record)
            ? Optional.of(AuthoredStatus.DEPRECATED)
            : AuthoredStatus.of(record.metadata());
    status.ifPresent(s -> scalar(out, "status", s.declared()));
    out.append("generated:\n");
    scalar(
        out,
        "  by",
        "authority:" + WriteAuthority.of(record.metadata()).map(Enum::name).orElse("UNKNOWN"));
    scalar(out, "  at", validity.recordedAt().toString());
    var verifications = Verification.allOf(record.metadata());
    if (!verifications.isEmpty()) {
      out.append("verified:\n");
      for (var v : verifications) {
        scalar(out, "  - by", "writer:" + v.by());
        scalar(out, "    at", v.at().toString());
        scalar(out, "    trust", v.conferred().name());
        v.note().ifPresent(note -> scalar(out, "    note", note));
      }
    }
    // An attested computation (#59) under OKF's key, so an attested value is told from an
    // asserted one by any OKF reader. Flat: the stored entries without their prefix, because the
    // write path reads one level of nesting. The entries also stay in memory.metadata, which is
    // what the content hash is recomputed from and what a write-back edits.
    var attestation = Attestation.of(record.metadata());
    if (attestation.isPresent()) {
      out.append("attestation:\n");
      attestation
          .get()
          .metadata()
          .forEach(
              (key, value) ->
                  scalar(out, "  " + key.substring(Attestation.PREFIX.length()), value));
    }
    scalar(out, "memory.id", record.id());
    scalar(out, "memory.tenant", record.scope().tenantId());
    scalar(out, "memory.scope", record.scope().scopeId());
    record.scope().agentId().ifPresent(agent -> scalar(out, "memory.agent", agent));
    record.scope().sessionId().ifPresent(session -> scalar(out, "memory.session", session));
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
      var claims =
          validity.invalidations().stream()
              .sorted(
                  Comparator.comparing(InvalidationClaim::at)
                      .thenComparing(InvalidationClaim::recordedAt)
                      .thenComparing(c -> c.reason().name())
                      .thenComparing(InvalidationClaim::writerId))
              .toList();
      for (var claim : claims) {
        scalar(out, "  - at", claim.at().toString());
        scalar(out, "    reason", claim.reason().name());
        scalar(out, "    by", "writer:" + claim.writerId());
        scalar(out, "    recordedAt", claim.recordedAt().toString());
        claim.causeContentHash().ifPresent(hash -> scalar(out, "    causeContentHash", hash));
        claim.provenanceRef().ifPresent(ref -> scalar(out, "    provenanceRef", ref));
      }
    }
    var rest = new TreeMap<>(record.metadata());
    rest.remove(WriteAuthority.KEY);
    rest.remove(Verification.VERIFIED_KEY);
    if (!rest.isEmpty()) {
      out.append("memory.metadata:\n");
      for (var entry : rest.entrySet()) {
        out.append("  ")
            .append(quote(entry.getKey()))
            .append(": ")
            .append(quote(entry.getValue()))
            .append('\n');
      }
    }
    out.append("---\n").append(record.content()).append('\n');

    var links = links(record, byId, predecessors);
    if (!links.isEmpty()) {
      out.append('\n').append(LINKS_MARKER).append('\n');
      links.forEach(line -> out.append(line).append('\n'));
    }
    return out.toString();
  }

  /** Supersession links: predecessors first, in id order, then the successor. */
  private static List<String> links(
      MemoryRecord record, Map<String, MemoryRecord> byId, List<MemoryRecord> predecessors) {
    var out = new ArrayList<String>();
    for (var other : predecessors) {
      out.add("Supersedes [" + fileStem(other.id()) + "](" + relative(record, other) + ")");
    }
    var successorId = record.metadata().get(MemoryStore.SUPERSEDED_BY_KEY);
    if (successorId != null && byId.containsKey(successorId)) {
      var successor = byId.get(successorId);
      out.add(
          "Superseded by [" + fileStem(successor.id()) + "](" + relative(record, successor) + ")");
    }
    return out;
  }

  private static String relative(MemoryRecord from, MemoryRecord to) {
    var file = fileStem(to.id()) + ".md";
    if (isClosed(from) == isClosed(to)) {
      return file;
    }
    return isClosed(from) ? "../" + file : HISTORY + file;
  }

  // ---- log ----

  private static String log(Optional<List<AdmissionJournal.Entry>> journal) {
    var out = new StringBuilder("# Journal\n");
    if (journal.isEmpty()) {
      return out.append("\nNo journal was readable when this projection was rendered.\n")
          .toString();
    }
    var byDate = new TreeMap<LocalDate, List<AdmissionJournal.Entry>>(Comparator.reverseOrder());
    for (var entry : journal.get()) {
      byDate
          .computeIfAbsent(entry.at().atZone(ZoneOffset.UTC).toLocalDate(), d -> new ArrayList<>())
          .add(entry);
    }
    for (var day : byDate.entrySet()) {
      out.append("\n## ").append(day.getKey()).append("\n\n");
      day.getValue().stream()
          .sorted(Comparator.comparingLong(AdmissionJournal.Entry::sequence).reversed())
          .forEach(entry -> logLine(out, entry));
    }
    return out.toString();
  }

  private static void logLine(StringBuilder out, AdmissionJournal.Entry entry) {
    out.append("- ")
        .append(DateTimeFormatter.ISO_LOCAL_TIME.format(entry.at().atZone(ZoneOffset.UTC)))
        .append("Z #")
        .append(entry.sequence())
        .append(' ')
        .append(entry.outcome().name())
        .append(' ')
        .append(entry.recordId());
    entry.otherId().ifPresent(other -> out.append(" -> ").append(other));
    out.append(" by ").append(entry.authority().map(Enum::name).orElse("unknown"));
    if (entry.subject().isPresent() || entry.predicate().isPresent()) {
      out.append(" [")
          .append(entry.subject().orElse("-"))
          .append(' ')
          .append(entry.predicate().orElse("-"))
          .append(']');
    }
    out.append(" — ").append(entry.detail().replace('\n', ' ').replace('\r', ' ')).append('\n');
  }

  // ---- YAML scalars ----

  private static void scalar(StringBuilder out, String key, String value) {
    out.append(key).append(": ").append(quote(value)).append('\n');
  }

  /** A JSON string literal, which is also a YAML double-quoted scalar. */
  public static String quote(String value) {
    var out = new StringBuilder(value.length() + 2).append('"');
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        default -> {
          if (c < 0x20) {
            out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    return out.append('"').toString();
  }

  // ---- the target directory ----

  /** Whether {@code dir} holds a rendered projection: a root {@code index.md} this format wrote. */
  public static boolean isProjection(Path dir) throws IOException {
    var index = dir.resolve(INDEX);
    return Files.isRegularFile(index) && Files.readString(index).contains(PROJECTION_MARKER);
  }

  /**
   * What {@code dir} holds, read without following a link: the projection's files, and the {@code
   * .md} files at the root or in {@code history/} that are symbolic links, which a render never
   * writes through, deletes or follows (review of #606). Hidden entries (a name starting with
   * {@code .}, such as {@code .DS_Store} or an editor's swap file, and everything under a hidden
   * directory) are not the projection's and are ignored, except that leftover {@code
   * .<name>.md.tmp} files from an interrupted render are removed.
   *
   * @param files the projection's regular files, relative to {@code dir}
   * @param links the symbolic links at a projection file's place, relative to {@code dir}
   */
  record Listing(List<String> files, List<String> links, List<String> hardLinks) {
    Listing {
      files = List.copyOf(files);
      links = List.copyOf(links);
      hardLinks = List.copyOf(hardLinks);
    }
  }

  /**
   * Reads {@code dir} as {@link Listing} describes; empty when {@code dir} is absent or holds only
   * hidden entries.
   *
   * @throws IllegalStateException when {@code dir} holds anything a render did not write: another
   *     file or directory, a link anywhere but at a projection file's place ({@code history/}
   *     itself included), or files with no projection {@code index.md}
   */
  static Listing scan(Path named) throws IOException {
    if (!Files.exists(named)) {
      return new Listing(List.of(), List.of(), List.of());
    }
    // The directory the caller named may itself be a link (a checkout's .memory pointing at a
    // shared one); what it holds is read from where it resolves, and nothing inside is followed.
    var dir = named.toRealPath();
    var files = new ArrayList<String>();
    var links = new ArrayList<String>();
    var hardLinks = new ArrayList<String>();
    var problems = new ArrayList<String>();
    Files.walkFileTree(
        dir,
        new java.nio.file.SimpleFileVisitor<Path>() {
          @Override
          public java.nio.file.FileVisitResult preVisitDirectory(
              Path path, java.nio.file.attribute.BasicFileAttributes attributes) {
            if (path.equals(dir)) {
              return java.nio.file.FileVisitResult.CONTINUE;
            }
            var rel = relativeTo(dir, path);
            if (rel.substring(rel.lastIndexOf('/') + 1).startsWith(".")) {
              return java.nio.file.FileVisitResult.SKIP_SUBTREE;
            }
            if (!rel.equals("history")) {
              problems.add("a directory a projection does not write: " + rel);
              return java.nio.file.FileVisitResult.SKIP_SUBTREE;
            }
            return java.nio.file.FileVisitResult.CONTINUE;
          }

          @Override
          public java.nio.file.FileVisitResult visitFile(
              Path path, java.nio.file.attribute.BasicFileAttributes attributes)
              throws IOException {
            var rel = relativeTo(dir, path);
            var name = rel.substring(rel.lastIndexOf('/') + 1);
            var inRoot = !rel.contains("/");
            var inHistory = rel.startsWith(HISTORY) && rel.indexOf('/', HISTORY.length()) < 0;
            if (name.startsWith(".")) {
              if ((inRoot || inHistory)
                  && TEMPORARY.matcher(name).matches()
                  && !attributes.isDirectory()
                  && attributes
                      .lastModifiedTime()
                      .toInstant()
                      .isBefore(java.time.Instant.now().minus(TEMPORARY_GRACE))) {
                // Only a render's own temporary file (review round 3: its exact name pattern),
                // and only once it is too old to belong to a sync still running: one a render
                // left when it died before moving it into place. Removed, never opened or
                // followed. Any other hidden file, a user's or a planted one, is left alone.
                Files.deleteIfExists(path);
              }
              return java.nio.file.FileVisitResult.CONTINUE;
            }
            if (attributes.isSymbolicLink()) {
              if (rel.equals("history")) {
                problems.add(
                    "history is a symbolic link, which a projection never writes through: " + rel);
              } else if ((inRoot || inHistory) && name.endsWith(".md")) {
                links.add(rel);
              } else {
                problems.add("a symbolic link a projection does not write: " + rel);
              }
              return java.nio.file.FileVisitResult.CONTINUE;
            }
            if (!attributes.isRegularFile() || !name.endsWith(".md") || !(inRoot || inHistory)) {
              problems.add("a file a projection does not write: " + rel);
              return java.nio.file.FileVisitResult.CONTINUE;
            }
            if (linkCount(path) > 1) {
              hardLinks.add(rel);
            } else {
              files.add(rel);
            }
            return java.nio.file.FileVisitResult.CONTINUE;
          }
        });
    if (!problems.isEmpty()) {
      java.util.Collections.sort(problems);
      throw new IllegalStateException(dir + " holds " + String.join("; ", problems));
    }
    if (files.isEmpty() && links.isEmpty() && hardLinks.isEmpty()) {
      return new Listing(List.of(), List.of(), List.of());
    }
    var index = dir.resolve(INDEX);
    if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)
        || !Files.readString(index).contains(PROJECTION_MARKER)) {
      throw new IllegalStateException(
          dir + " is not empty and holds no projection index.md; refusing to render over it");
    }
    java.util.Collections.sort(files);
    java.util.Collections.sort(links);
    java.util.Collections.sort(hardLinks);
    return new Listing(files, links, hardLinks);
  }

  /**
   * Refuses a {@code history/} that resolves anywhere but inside {@code dir}: the last check before
   * writing, against a link made after {@link #scan} read the directory.
   */
  private static void requireContained(Path dir) throws IOException {
    var real = dir.toRealPath();
    if (!dir.resolve(HISTORY).toRealPath().equals(real.resolve("history"))) {
      throw new IllegalStateException(
          dir + "/history resolves outside the projection; refusing to write through it");
    }
  }

  /** Whether {@code path} no longer holds what {@code seen} recorded; never with no record. */
  private static boolean changedSince(java.util.Map<String, String> seen, Path dir, String path)
      throws IOException {
    if (seen == null) {
      return false;
    }
    return !Objects.equals(readRegular(dir.resolve(path)), seen.get(path));
  }

  /** A render's temporary file: {@code .<file name>.~memory-<16 hex>.tmp}. */
  private static final Pattern TEMPORARY = Pattern.compile("^\\..+\\.~memory-[0-9a-f]{16}\\.tmp$");

  /** How old a render's temporary file must be before a scan treats it as left behind. */
  private static final java.time.Duration TEMPORARY_GRACE = java.time.Duration.ofSeconds(60);

  private static final java.security.SecureRandom TOKENS = new java.security.SecureRandom();

  /** The name of a render's temporary file for {@code fileName}, with the random {@code token}. */
  static String temporaryName(String fileName, String token) {
    return "." + fileName + ".~memory-" + token + ".tmp";
  }

  /**
   * Where {@link #readRegular} runs its opens: daemon platform threads, reused while idle. Never
   * virtual threads (#624): an open blocked in the kernel pins its carrier, and on a two-CPU Linux
   * machine a few abandoned opens were enough for every later open, of regular files too, to time
   * out. A stuck open holds only its own thread here.
   */
  private static final java.util.concurrent.ExecutorService OPENS =
      java.util.concurrent.Executors.newCachedThreadPool(
          Thread.ofPlatform().daemon().name("memory-projection-open-", 0).factory());

  /** How many opens {@link #readRegular} has abandoned, blocked on a FIFO. */
  private static final java.util.concurrent.atomic.AtomicLong ABANDONED_OPENS =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * How many opens {@link #readRegular} has abandoned since the JVM started (#624): each is a
   * daemon platform thread left blocked opening a FIFO, either the read-open of a FIFO that was
   * unlinked or replaced while it waited, or a release open that did not return within its bound,
   * or the read-open of a read whose caller was interrupted.
   */
  static long abandonedOpens() {
    return ABANDONED_OPENS.get();
  }

  /**
   * The text of {@code file} if it is a regular file, read without following a link; null when it
   * is absent or anything else.
   */
  static String readRegular(Path file) throws IOException {
    return readRegular(file, () -> {});
  }

  /**
   * As {@link #readRegular(Path)}, running {@code afterCheck} between the type check and the open
   * (a test seam for a file swapped in between). The file read must be the one checked: the same
   * file key after opening, still regular. Opening a FIFO blocks until it has a writer, and Java
   * opens nothing non-blocking, so the open runs on its own platform thread; if it has not returned
   * after a moment and the path is no longer a regular file, the open is released by opening the
   * FIFO for reading and writing and closing it at once, and the read answers null (review round
   * 3).
   *
   * <p>The caller never waits on a FIFO itself (#624): the release open also runs on a platform
   * thread, with its own bound, so a second FIFO swapped in during the wait cannot block the
   * caller. If the FIFO was unlinked or replaced, nothing can pair with the blocked open any more;
   * it is abandoned, counted in {@link #abandonedOpens()}, and closed should it ever return. Each
   * such event leaves one daemon platform thread blocked in the open, which Java gives no way to
   * cancel; a release open that itself blocks is abandoned and counted the same way.
   */
  static String readRegular(Path file, Runnable afterCheck) throws IOException {
    java.nio.file.attribute.BasicFileAttributes before;
    try {
      before =
          Files.readAttributes(
              file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (java.nio.file.NoSuchFileException gone) {
      return null;
    }
    if (!before.isRegularFile()) {
      return null;
    }
    afterCheck.run();
    var opening =
        java.util.concurrent.CompletableFuture.supplyAsync(
            () -> {
              try {
                return java.nio.channels.FileChannel.open(
                    file, java.nio.file.StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
              } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            },
            OPENS);
    java.nio.channels.FileChannel channel;
    try {
      channel = opening.get(2, java.util.concurrent.TimeUnit.SECONDS);
    } catch (java.util.concurrent.TimeoutException blocked) {
      if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
        abandon(opening);
        throw new IOException("opening " + file + " did not return", blocked);
      }
      release(file, opening);
      return null;
    } catch (java.util.concurrent.ExecutionException failed) {
      if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
          && failed.getCause() instanceof java.io.UncheckedIOException io) {
        throw io.getCause();
      }
      // Removed, or swapped for a link (the open refuses it), between the check and the open.
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      abandon(opening);
      throw new java.io.InterruptedIOException("interrupted opening " + file);
    }
    try (channel) {
      var after =
          Files.readAttributes(
              file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!after.isRegularFile() || !Objects.equals(after.fileKey(), before.fileKey())) {
        return null;
      }
      var bytes = new java.io.ByteArrayOutputStream();
      var buffer = java.nio.ByteBuffer.allocate(8192);
      while (channel.read(buffer) >= 0) {
        bytes.write(buffer.array(), 0, buffer.position());
        buffer.clear();
      }
      return bytes.toString(StandardCharsets.UTF_8);
    } catch (java.nio.file.NoSuchFileException gone) {
      return null;
    }
  }

  /**
   * Releases {@code opening}, blocked opening the FIFO at {@code file} for reading, by opening that
   * path for reading and writing on a platform thread, which pairs with the blocked open and writes
   * nothing. Opening a FIFO for both does not wait for a partner on Linux or macOS; the release is
   * still bounded, so a FIFO that makes it wait cannot hold the caller. An open that has not
   * returned after the release is abandoned, and so is a release open that has not returned.
   */
  private static void release(
      Path file, java.util.concurrent.CompletableFuture<java.nio.channels.FileChannel> opening) {
    var releasing =
        java.util.concurrent.CompletableFuture.supplyAsync(
            () -> {
              try {
                return java.nio.channels.FileChannel.open(
                    file,
                    java.nio.file.StandardOpenOption.READ,
                    java.nio.file.StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
              } catch (IOException e) {
                // Not a FIFO after all, or gone: the open fails or returns on its own.
                throw new java.io.UncheckedIOException(e);
              }
            },
            OPENS);
    try {
      try {
        releasing.get(1, java.util.concurrent.TimeUnit.SECONDS);
      } catch (java.util.concurrent.ExecutionException
          | java.util.concurrent.TimeoutException notReleased) {
        // The open below decides.
      }
      try {
        opening.get(1, java.util.concurrent.TimeUnit.SECONDS).close();
      } catch (java.util.concurrent.ExecutionException | IOException failedOrClosed) {
        // Nothing to close, or closing a channel nobody reads.
      } catch (java.util.concurrent.TimeoutException stillBlocked) {
        abandon(opening);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      abandon(opening);
    } finally {
      abandon(releasing);
    }
  }

  /**
   * Counts {@code opening} as abandoned if it has not returned, and closes its channel whenever it
   * opens.
   */
  private static void abandon(
      java.util.concurrent.CompletableFuture<java.nio.channels.FileChannel> opening) {
    if (!opening.isDone()) {
      ABANDONED_OPENS.incrementAndGet();
    }
    closeWhenOpened(opening);
  }

  private static void closeWhenOpened(
      java.util.concurrent.CompletableFuture<java.nio.channels.FileChannel> opening) {
    opening.thenAccept(
        channel -> {
          try {
            channel.close();
          } catch (IOException ignored) {
            // Closing a channel nobody reads; nothing to report.
          }
        });
  }

  /** How many names the file has; 1 where the file system does not say. */
  static int linkCount(Path file) throws IOException {
    try {
      return ((Number) Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS))
          .intValue();
    } catch (UnsupportedOperationException | IllegalArgumentException noUnixView) {
      return 1;
    }
  }

  /**
   * Replaces {@code target} with {@code bytes}: written to a new temporary file beside it, created
   * fresh under a random name (never an existing file, link or FIFO), then moved over it. The move
   * replaces the directory entry, so a link at {@code target} would be replaced, not followed; the
   * callers skip one anyway. A file that was there keeps its mode; a new one takes the mode the
   * umask gives any new file (review round 3).
   */
  static void replace(Path target, String key, byte[] bytes) throws IOException {
    var parent = target.toAbsolutePath().getParent();
    if (parent == null) {
      throw new IllegalStateException("no directory to write " + key + " into");
    }
    var name = key.substring(key.lastIndexOf('/') + 1);
    java.util.Set<java.nio.file.attribute.PosixFilePermission> mode = null;
    if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
        && parent.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      mode = Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS);
    }
    var temp = newTemporaryFile(parent, name);
    try {
      try (var out =
          Files.newOutputStream(
              temp,
              java.nio.file.StandardOpenOption.WRITE,
              java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
              LinkOption.NOFOLLOW_LINKS)) {
        out.write(bytes);
      }
      if (mode != null) {
        Files.setPosixFilePermissions(temp, mode);
      }
      Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  /**
   * A new, empty file in {@code parent} under a random {@link #temporaryName}: created exclusively
   * (an existing file, link or FIFO at that name fails it) with no explicit mode, so the umask
   * decides, as for any new file.
   */
  private static Path newTemporaryFile(Path parent, String fileName) throws IOException {
    for (var attempt = 0; ; attempt++) {
      var token = HexFormat.of().formatHex(token());
      try {
        return Files.createFile(parent.resolve(temporaryName(fileName, token)));
      } catch (java.nio.file.FileAlreadyExistsException taken) {
        if (attempt > 16) {
          throw taken;
        }
      }
    }
  }

  private static byte[] token() {
    var bytes = new byte[8];
    TOKENS.nextBytes(bytes);
    return bytes;
  }

  private static String relativeTo(Path dir, Path path) {
    return dir.relativize(path).toString().replace('\\', '/');
  }
}
