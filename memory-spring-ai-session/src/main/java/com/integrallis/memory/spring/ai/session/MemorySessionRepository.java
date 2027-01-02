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
package com.integrallis.memory.spring.ai.session;

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.StoreDirectoryLock;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.support.SessionEventCodec;

/**
 * Spring AI's {@link SessionRepository} on memory's own store (#444): a session's metadata and its
 * append-only event log are entries of a {@link DocumentStore}, so an application's conversation
 * log and its long-term memory are kept by one storage engine, with no second database.
 *
 * <p><b>Tenancy.</b> A repository is bound to one memory tenant, and every key it reads or writes
 * is under that tenant. Two repositories of different tenants over one store share nothing: the
 * same session id, principal or event id in one is invisible to, and cannot be appended to, deleted
 * or expired from, the other. The Spring AI interface has no tenant argument, so an application
 * serving several tenants builds one repository per tenant. Who owns a session is, as Spring AI
 * defines it, the {@link SessionAttributes#PRINCIPAL_NAME} attribute of its metadata; {@link
 * #principalOf} and {@link #scopeOf} map it onto memory's {@link Principal} and {@link MemoryScope}
 * in this repository's tenant.
 *
 * <p><b>Layout and atomicity.</b> Each session is one record holding its creation time, expiry,
 * metadata, event version and event count. Each event is a record of its own under the session's
 * sequence number, and each event id has an index record naming its session and sequence. An append
 * writes the events and their index records first and the session record last: the session record
 * is the commit. A reader takes only the events the session record counts, and an index record
 * counts only when its sequence is committed and holds that id, so an append cut short by a crash
 * leaves nothing visible and nothing that looks like a replay. Writes to one session are serialised
 * by a lock shared by every repository over the same store in this process, and an append's id
 * check, writes and commit also hold the tenant's index lock, so an event id is taken by one
 * session of the tenant only, even under concurrent appends; the embedded store has a single
 * writing process ({@link StoreDirectoryLock}).
 *
 * <p><b>Deletion reaches the disk.</b> An erasure ({@link #eraseSegment}) compacts the store at
 * once when it removed a session, and the purge pass compacts it again ({@link #compactStore})
 * before the erasure is certified; an expiry sweep compacts once when it removed any; {@link
 * #delete} compacts every 64 deletes (a count kept in the store, so a restart does not reset it)
 * and on {@link #close}, so per-conversation deletes stay linear: a plain delete is not a privacy
 * delete, its words can stay on disk until then; erasure is the privacy delete. The store is also
 * compacted every 50,000 session-record writes, as each append rewrites that record; a replayed
 * append writes nothing and does not count.
 *
 * <p><b>Reads.</b> {@link #findEvents} reads the session's committed log and hands it to {@link
 * EventFilter#apply}, the reference implementation; {@link #searchEvents} is the interface's
 * default over that read. {@link #findByMetadata} reads every session record of the tenant, so it
 * answers for every metadata key, not only the principal. Event and message payloads are encoded
 * with Spring AI's own {@link SessionEventCodec}, the one its JDBC repository uses.
 *
 * <p>Timestamps are kept to the microsecond, as Spring AI's stores keep them.
 */
public final class MemorySessionRepository implements SessionRepository, AutoCloseable {

  private static final String NAMESPACE = "spring-ai-session";
  private static final int STRIPES = 64;

  /**
   * After this many session-record writes the store is compacted (#444 review): every append
   * rewrites the session record, and an append-only log keeps each superseded copy until it is
   * compacted.
   */
  private static final long COMPACT_AFTER_REWRITES = 50_000;

  /**
   * After this many deletes the store is compacted (#445 review): a compaction per delete made
   * per-conversation deletes quadratic in the store's size. An erasure compacts at once.
   */
  private static final int COMPACT_AFTER_DELETES = 64;

  /**
   * The locks of one store, shared by every repository over it in this process: a stripe per
   * session, and one per tenant for the event-id index, which spans the tenant's sessions.
   */
  private record Locks(
      ReentrantLock[] sessions,
      java.util.concurrent.ConcurrentHashMap<String, ReentrantLock> tenants,
      java.util.concurrent.atomic.AtomicLong rewrites,
      Object deletes) {}

  private static final Map<DocumentStore, Locks> LOCKS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private final DocumentStore documents;
  private final String tenant;
  private final SessionEventCodec codec;
  private final ReentrantLock[] locks;
  private final ReentrantLock indexLock;
  private final java.util.concurrent.atomic.AtomicLong rewrites;

  /** Serialises the store's persisted delete count; shared by the store's repositories. */
  private final Object deletes;

  private final long compactAfterRewrites;
  private final long compactAfterDeletes;
  private final String sessionPrefix;
  private final String eventPrefix;
  private final String idPrefix;
  private final String ledgerPrefix;
  private final String ledgerEpochPrefix;

  /**
   * Where a selected erasure's boundary in each session is kept (#871): how many events the session
   * held when the erasure first ran, so a re-run (a purge pass, a restore) never takes an event
   * appended after it.
   */
  private final String boundaryPrefix;

  private final AutoCloseable[] owned;

  /** Told the id of every session removed: deleted, expired or erased (third review). */
  private final List<java.util.function.Consumer<String>> removalListeners =
      new java.util.concurrent.CopyOnWriteArrayList<>();

  private MemorySessionRepository(
      DocumentStore documents,
      String tenant,
      SessionEventCodec codec,
      long compactAfterRewrites,
      long compactAfterDeletes,
      AutoCloseable... owned) {
    this.documents = documents;
    this.compactAfterRewrites = compactAfterRewrites;
    this.compactAfterDeletes = compactAfterDeletes;
    this.tenant = tenant;
    this.codec = codec;
    this.owned = owned;
    var shared =
        LOCKS.computeIfAbsent(
            documents,
            store -> {
              var stripes = new ReentrantLock[STRIPES];
              for (int i = 0; i < STRIPES; i++) {
                stripes[i] = new ReentrantLock();
              }
              return new Locks(
                  stripes,
                  new java.util.concurrent.ConcurrentHashMap<>(),
                  new java.util.concurrent.atomic.AtomicLong(),
                  new Object());
            });
    this.locks = shared.sessions();
    this.indexLock = shared.tenants().computeIfAbsent(tenant, t -> new ReentrantLock());
    this.rewrites = shared.rewrites();
    this.deletes = shared.deletes();
    var root = NAMESPACE + "/" + encode(tenant) + "/";
    this.sessionPrefix = root + "s/";
    this.eventPrefix = root + "e/";
    this.idPrefix = root + "i/";
    this.ledgerPrefix = root + "f/";
    this.ledgerEpochPrefix = root + "fe/";
    this.boundaryPrefix = root + "x/";
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * Adds a listener told the id of every session this repository removes, however it is removed:
   * {@link #delete}, an expiry sweep, or an erasure ({@link #eraseSegment}). For what is derived
   * from a session's words and kept beside it, which must leave with the session.
   */
  public void onRemoved(java.util.function.Consumer<String> listener) {
    removalListeners.add(Objects.requireNonNull(listener, "listener"));
  }

  /** The memories whose erasures reach this repository ({@link SessionErasure#register}). */
  private final java.util.Set<Object> erasedBy =
      java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

  /** The erasure epoch of a segment, from the memory whose erasures reach this repository. */
  private volatile java.util.function.ToLongFunction<MemoryScope> epochs;

  private volatile String defaultSubject;

  /**
   * Binds the repository to a built memory whose erasures reach it (fourth review): sessions are
   * stamped from then on with their owner's segment epoch from {@code epochs}, a session that names
   * no owner belonging to {@code defaultSubject}. {@link SessionErasure#register} calls it.
   */
  void attach(
      Object memory, java.util.function.ToLongFunction<MemoryScope> epochs, String defaultSubject) {
    Objects.requireNonNull(memory, "memory");
    Objects.requireNonNull(epochs, "epochs");
    Objects.requireNonNull(defaultSubject, "defaultSubject");
    synchronized (erasedBy) {
      // One repository serves one memory (fifth review): stamps from two memories' epochs would
      // let one memory's erasure keep sessions the other stamped higher. A second memory is
      // refused: its erasures fail over this repository, never certified.
      if (served != null && served != memory) {
        erasedBy.add(memory);
        System.getLogger(MemorySessionRepository.class.getName())
            .log(
                System.Logger.Level.ERROR,
                "a second Memory was registered on the session repository of tenant "
                    + tenant
                    + "; one repository serves one Memory, so its erasures will fail");
        return;
      }
      served = memory;
      this.defaultSubject = defaultSubject;
      this.epochs = epochs;
    }
  }

  /** The memory this repository serves, the first one registered; null before. */
  private Object served;

  /** Whether {@code memory}'s erasures reach this repository: it is the memory it serves. */
  public boolean erasedBy(Object memory) {
    synchronized (erasedBy) {
      return served != null && served == memory;
    }
  }

  /**
   * Whether {@code memory} was registered after another and refused (one repository, one memory).
   */
  public boolean refused(Object memory) {
    synchronized (erasedBy) {
      return served != memory && erasedBy.contains(memory);
    }
  }

  private void requireServes(Object memory) {
    synchronized (erasedBy) {
      if (served != memory) {
        throw new IllegalStateException(
            "this MemorySessionRepository (tenant "
                + tenant
                + ") serves another Memory; one repository serves one Memory, so this memory's"
                + " erasure cannot be certified over it: give each Memory its own repository");
      }
    }
  }

  /** The current erasure epoch of the session owner's segment, or null when no memory is bound. */
  private Long currentEpoch(Session session) {
    var source = epochs;
    var subject = defaultSubject;
    if (source == null || subject == null) {
      return null;
    }
    return source.applyAsLong(MemoryScope.of(tenant, principalName(session).orElse(subject)));
  }

  /**
   * Whether a stored session predates an erasure: stamped below its epoch; a session stored before
   * any memory was bound (no stamp) by this repository's clock against the erasure's instant.
   */
  private static boolean predates(Stored stored, Instant erasedAt, long segmentEpoch) {
    return stored.epoch() != null
        ? stored.epoch() < segmentEpoch
        : !stored.storedAt().isAfter(erasedAt);
  }

  private static boolean sameOwner(Session before, Session after) {
    return Objects.equals(
        SessionAttributes.principalName(before), SessionAttributes.principalName(after));
  }

  /** The memory tenant every session of this repository belongs to. */
  public String tenant() {
    return tenant;
  }

  /**
   * The memory principal that owns {@code session}: the user its {@link
   * SessionAttributes#PRINCIPAL_NAME} attribute names, in this repository's tenant; empty for a
   * session without one.
   */
  public Optional<Principal> principalOf(Session session) {
    return principalName(session).map(name -> Principal.user(name, tenant));
  }

  /**
   * The working-memory scope of {@code session}: its owner's scope in this repository's tenant,
   * narrowed to the session; empty for a session without a principal.
   */
  public Optional<MemoryScope> scopeOf(Session session) {
    return principalName(session)
        .map(name -> MemoryScope.of(tenant, name).withSession(session.id()));
  }

  private static Optional<String> principalName(Session session) {
    Objects.requireNonNull(session, "session");
    var name = SessionAttributes.principalName(session);
    return name == null || name.isBlank() ? Optional.empty() : Optional.of(name);
  }

  // ---------------------------------------------------------------- sessions

  @Override
  public Session save(Session session) {
    Objects.requireNonNull(session, "session");
    var saved =
        locked(
            session.id(),
            () -> {
              var existing = readSession(session.id());
              if (existing == null) {
                removeLeftovers(session.id());
                var created = new Stored(session, 0, 0, null, null);
                writeSession(created);
                return created.session();
              }
              var updated =
                  Session.builder()
                      .id(session.id())
                      .createdAt(existing.session().createdAt())
                      .expiresAt(session.expiresAt())
                      .metadata(session.metadata())
                      .build();
              writeSession(
                  new Stored(
                      updated,
                      existing.version(),
                      existing.count(),
                      existing.storedAt(),
                      sameOwner(existing.session(), updated) ? existing.epoch() : null));
              return readSession(session.id()).session();
            });
    compactIfDue();
    return saved;
  }

  @Override
  public boolean saveIfAbsent(Session session) {
    Objects.requireNonNull(session, "session");
    return locked(
        session.id(),
        () -> {
          if (readSession(session.id()) != null) {
            return false;
          }
          removeLeftovers(session.id());
          writeSession(new Stored(session, 0, 0, null, null));
          return true;
        });
  }

  @Override
  public Session findById(String sessionId) {
    requireId(sessionId);
    var stored = readSession(sessionId);
    return stored == null ? null : stored.session();
  }

  @Override
  public List<Session> findByMetadata(String name, String value) {
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("name must not be null or empty");
    }
    Objects.requireNonNull(value, "value");
    var found = new ArrayList<Session>();
    for (var key : documents.keysWithPrefix(sessionPrefix)) {
      var json = documents.get(key);
      if (json.isEmpty()) {
        continue;
      }
      var session = decodeSession(json.get()).session();
      var held = session.metadata().get(name);
      if (held != null && value.equals(String.valueOf(held))) {
        found.add(session);
      }
    }
    found.sort(Comparator.comparing(Session::createdAt).thenComparing(Session::id));
    return List.copyOf(found);
  }

  @Override
  public void delete(String sessionId) {
    requireId(sessionId);
    locked(
        sessionId,
        () -> {
          var stored = readSession(sessionId);
          if (stored != null) {
            remove(stored);
          }
          return null;
        });
    // A delete leaves the disk with the next compaction, every few deletes (#445 review); an
    // erasure compacts at once (eraseSegment). The count is kept in the store, so a restart never
    // resets it (third review), and a close compacts what is pending.
    countDeleteAndCompactWhenDue();
  }

  /** The store key holding how many deletes this store has had since its last compaction. */
  private static final String DELETES_KEY = NAMESPACE + "/deletes-since-compaction";

  private void countDeleteAndCompactWhenDue() {
    synchronized (deletes) {
      var pending = documents.get(DELETES_KEY).map(Long::parseLong).orElse(0L) + 1;
      if (pending >= compactAfterDeletes) {
        documents.delete(DELETES_KEY);
        documents.compact();
      } else {
        documents.put(DELETES_KEY, Long.toString(pending));
      }
    }
  }

  /** Compacts the store when deletes are pending since its last compaction. */
  private void compactPendingDeletes() {
    synchronized (deletes) {
      if (documents.get(DELETES_KEY).isPresent()) {
        documents.delete(DELETES_KEY);
        documents.compact();
      }
    }
  }

  @Override
  public int deleteExpiredSessions(Instant before) {
    Objects.requireNonNull(before, "before");
    int deleted = 0;
    for (var key : documents.keysWithPrefix(sessionPrefix)) {
      var sessionId = decode(key.substring(sessionPrefix.length()));
      // Decided under the session's lock on its current record, so an expiry a concurrent save
      // extended is kept.
      boolean expired =
          locked(
              sessionId,
              () -> {
                var stored = readSession(sessionId);
                if (stored == null) {
                  return false;
                }
                var expiresAt = stored.session().expiresAt();
                if (expiresAt == null || !expiresAt.isBefore(before)) {
                  return false;
                }
                remove(stored);
                return true;
              });
      if (expired) {
        deleted++;
      }
    }
    if (deleted > 0) {
      documents.compact();
    }
    return deleted;
  }

  // ---------------------------------------------------------------- events

  @Override
  public void appendEvent(SessionEvent event) {
    Objects.requireNonNull(event, "event");
    var sessionId = event.getSessionId();
    locked(
        sessionId,
        () -> {
          var stored = readSession(sessionId);
          if (stored == null) {
            throw new IllegalArgumentException("Session not found: " + sessionId);
          }
          return indexed(
              () -> {
                var holder = holderOf(event.getId());
                if (holder != null) {
                  if (holder.equals(sessionId)) {
                    return null; // a retried append: nothing is written and the version stands
                  }
                  throw new IllegalStateException(
                      "Event id '" + event.getId() + "' is used by another session");
                }
                writeEvent(stored.count(), event);
                writeSession(
                    new Stored(
                        stored.session(),
                        stored.version() + 1,
                        stored.count() + 1,
                        stored.storedAt(),
                        stored.epoch()));
                return null;
              });
        });
    compactIfDue();
  }

  @Override
  public boolean appendEvents(String sessionId, List<SessionEvent> events, long expectedVersion) {
    requireId(sessionId);
    Objects.requireNonNull(events, "events");
    if (events.isEmpty()) {
      throw new IllegalArgumentException("events must not be empty");
    }
    boolean appended =
        locked(
            sessionId,
            () -> {
              var stored = readSession(sessionId);
              if (stored == null) {
                throw new IllegalArgumentException("Session not found: " + sessionId);
              }
              if (stored.version() != expectedVersion) {
                return false;
              }
              // Everything is checked before anything is written, and the ids are claimed under the
              // tenant's index lock, so another session cannot take one between check and commit.
              return indexed(() -> appendChecked(sessionId, stored, events));
            });
    compactIfDue();
    return appended;
  }

  /** Checks the batch whole, then writes it and commits it; under both locks. */
  private boolean appendChecked(String sessionId, Stored stored, List<SessionEvent> events) {
    var ids = new HashSet<String>();
    for (var event : events) {
      Objects.requireNonNull(event, "event");
      if (!sessionId.equals(event.getSessionId())) {
        throw new IllegalArgumentException(
            "Event '" + event.getId() + "' belongs to session '" + event.getSessionId() + "'");
      }
      if (!ids.add(event.getId())) {
        throw new IllegalArgumentException(
            "Event id '" + event.getId() + "' appears twice in the batch");
      }
      var holder = holderOf(event.getId());
      if (holder != null) {
        throw new IllegalArgumentException(
            "Event id '"
                + event.getId()
                + "' is already in the log of session "
                + (holder.equals(sessionId) ? sessionId : "another session"));
      }
    }
    long sequence = stored.count();
    for (var event : SummaryProvenance.annotate(events)) {
      writeEvent(sequence++, event);
    }
    writeSession(
        new Stored(
            stored.session(), stored.version() + 1, sequence, stored.storedAt(), stored.epoch()));
    return true;
  }

  @Override
  public long getEventVersion(String sessionId) {
    requireId(sessionId);
    var stored = readSession(sessionId);
    return stored == null ? 0L : stored.version();
  }

  @Override
  public List<SessionEvent> findEvents(String sessionId, EventFilter filter) {
    requireId(sessionId);
    Objects.requireNonNull(filter, "filter");
    return filter.apply(log(sessionId));
  }

  /** The committed log of the session, oldest first; empty for an unknown session. */
  private List<SessionEvent> log(String sessionId) {
    return locked(
        sessionId,
        () -> {
          var stored = readSession(sessionId);
          if (stored == null) {
            return List.of();
          }
          var events = new ArrayList<SessionEvent>((int) Math.min(stored.count(), 1 << 16));
          for (long sequence = 0; sequence < stored.count(); sequence++) {
            documents
                .get(eventKey(sessionId, sequence))
                .filter(json -> !isErased(json))
                .ifPresent(json -> events.add(decodeEvent(json)));
          }
          return events;
        });
  }

  /**
   * Compacts what deletes left pending (so a plain delete's words leave the disk at the latest when
   * the repository closes), then releases the store and directory lock this repository opened; a
   * given store stays open.
   */
  @Override
  public void close() {
    RuntimeException failure = null;
    try {
      compactPendingDeletes();
    } catch (RuntimeException e) {
      failure = new IllegalStateException("cannot compact the session store on close", e);
    }
    for (var resource : owned) {
      try {
        resource.close();
      } catch (Exception e) {
        if (failure == null) {
          failure = new IllegalStateException("cannot close the session store", e);
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  // ---------------------------------------------------------------- storage

  /**
   * A session record: the session, its event version, the number of events committed, and when this
   * repository first stored it, by its own clock (null for a record not yet written: now). Erasure
   * decides by that instant, never by the client-supplied {@code createdAt}.
   */
  private record Stored(Session session, long version, long count, Instant storedAt, Long epoch) {}

  private Stored readSession(String sessionId) {
    return documents.get(sessionKey(sessionId)).map(this::decodeSession).orElse(null);
  }

  private void writeSession(Stored stored) {
    rewrites.incrementAndGet();
    var session = stored.session();
    var record = new LinkedHashMap<String, Object>();
    record.put("id", session.id());
    record.put("createdAt", micros(session.createdAt()).toString());
    record.put("expiresAt", session.expiresAt() == null ? null : session.expiresAt().toString());
    record.put("metadata", session.metadata());
    record.put("version", stored.version());
    record.put("count", stored.count());
    record.put(
        "storedAt", (stored.storedAt() == null ? Instant.now() : stored.storedAt()).toString());
    // The erasure epoch of the owner's segment when the session was first stored, or when its
    // owner changed (fourth review): an erasure removes the sessions stamped below its own epoch,
    // whatever any clock says, as the facade's own stores do.
    var epoch = stored.epoch() != null ? stored.epoch() : currentEpoch(session);
    if (epoch != null) {
      record.put("epoch", epoch);
    }
    documents.put(sessionKey(session.id()), codec.toJson(record));
  }

  private Stored decodeSession(String json) {
    var record = codec.fromJsonMap(json);
    var expiresAt = (String) record.get("expiresAt");
    @SuppressWarnings("unchecked")
    var metadata = (Map<String, Object>) record.getOrDefault("metadata", Map.of());
    var session =
        Session.builder()
            .id((String) record.get("id"))
            .createdAt(Instant.parse((String) record.get("createdAt")))
            .expiresAt(expiresAt == null ? null : Instant.parse(expiresAt))
            .metadata(metadata == null ? Map.of() : metadata)
            .build();
    var storedAt = (String) record.get("storedAt");
    var epoch = record.get("epoch");
    return new Stored(
        session,
        number(record.get("version")),
        number(record.get("count")),
        storedAt == null ? session.createdAt() : Instant.parse(storedAt),
        epoch == null ? null : ((Number) epoch).longValue());
  }

  /** Writes the event at {@code sequence} and its id's index record; the caller commits. */
  private void writeEvent(long sequence, SessionEvent event) {
    var encoded = codec.encode(event);
    var record = new LinkedHashMap<String, Object>();
    record.put("id", event.getId());
    record.put("sessionId", event.getSessionId());
    record.put("timestamp", micros(event.getTimestamp()).toString());
    record.put("type", encoded.type().name());
    record.put("messageType", encoded.messageType() == null ? null : encoded.messageType().name());
    record.put("text", encoded.text());
    record.put("payload", encoded.payload());
    record.put("metadata", event.getMetadata());
    documents.put(eventKey(event.getSessionId(), sequence), codec.toJson(record));
    documents.put(idKey(event.getId()), sequence + " " + event.getSessionId());
  }

  private SessionEvent decodeEvent(String json) {
    var record = codec.fromJsonMap(json);
    var messageType = (String) record.get("messageType");
    var builder =
        codec.decode(
            new SessionEventCodec.EncodedEvent(
                EventType.of((String) record.get("type")),
                messageType == null ? null : MessageType.valueOf(messageType),
                (String) record.get("text"),
                (String) record.get("payload")));
    @SuppressWarnings("unchecked")
    var metadata = (Map<String, Object>) record.get("metadata");
    return builder
        .id((String) record.get("id"))
        .sessionId((String) record.get("sessionId"))
        .timestamp(Instant.parse((String) record.get("timestamp")))
        .metadata(metadata == null ? Map.of() : new HashMap<>(metadata))
        .build();
  }

  /**
   * The session whose committed log holds {@code eventId}, or null. An index record left by an
   * append that never committed names a sequence its session does not count, or one a later append
   * reused for another event, and holds nothing.
   */
  private String holderOf(String eventId) {
    var entry = documents.get(idKey(eventId));
    if (entry.isEmpty()) {
      return null;
    }
    var value = entry.get();
    var space = value.indexOf(' ');
    long sequence = Long.parseLong(value.substring(0, space));
    var sessionId = indexedSession(value);
    var stored = readSession(sessionId);
    if (stored == null || sequence >= stored.count()) {
      return null;
    }
    var event = documents.get(eventKey(sessionId, sequence));
    if (event.isEmpty() || !eventId.equals(codec.fromJsonMap(event.get()).get("id"))) {
      return null;
    }
    return sessionId;
  }

  /** Deletes the session record first, so the session is gone at once, then its log. */
  private void remove(Stored stored) {
    var sessionId = stored.session().id();
    documents.delete(sessionKey(sessionId));
    removeLeftovers(sessionId);
    for (var key : documents.keysWithPrefix(ledgerPrefix + encode(sessionId) + "/")) {
      documents.delete(key);
    }
    documents.delete(ledgerEpochPrefix + encode(sessionId));
    for (var listener : removalListeners) {
      listener.accept(sessionId);
    }
  }

  // ---------------------------------------------------------------- erasure and the turn ledger

  /** Event types whose words are the session principal's, or hold none (#871). */
  private static final Set<String> CLASSIFIED_TYPES =
      Set.of(
          EventType.MESSAGE.name(),
          EventType.COMPACTION.name(),
          SessionMemoryEvents.RECALL.name(),
          SessionMemoryEvents.ADMIT.name());

  /** Whether a stored event record is an erased event's tombstone, which keeps only its id. */
  private boolean isErased(String json) {
    return Boolean.TRUE.equals(codec.fromJsonMap(json).get("erased"));
  }

  /**
   * Refuses, before anything is mutated, a selected-record erasure of {@code author} in {@code
   * segment} this log cannot cover (#871): a session of the author's holding an event of a type
   * this module does not classify, whose words nobody can tell.
   */
  void requireRecordErasure(MemoryScope segment, String author, String defaultSubject) {
    if (!tenant.equals(segment.tenantId())) return;
    for (var key : documents.keysWithPrefix(sessionPrefix)) {
      var sessionId = decode(key.substring(sessionPrefix.length()));
      locked(
          sessionId,
          () -> {
            var stored = readSession(sessionId);
            if (stored == null) return null;
            var owner = principalName(stored.session()).orElse(defaultSubject);
            if (!owner.equals(author)
                || !MemoryScope.of(tenant, owner).segment().equals(segment.segment())) return null;
            for (long sequence = 0; sequence < stored.count(); sequence++) {
              var json = documents.get(eventKey(sessionId, sequence)).orElse(null);
              if (json == null || isErased(json)) continue;
              var type = (String) codec.fromJsonMap(json).get("type");
              if (!CLASSIFIED_TYPES.contains(type)) {
                throw new UnsupportedOperationException(
                    "the Spring AI session log holds an event of type "
                        + type
                        + ", which author erasure does not classify");
              }
            }
            return null;
          });
    }
  }

  /**
   * Erases a selected-record (author) erasure from the log (#871). Every turn of a Spring AI
   * session is its principal's, so in each session of the author's in the segment it erases, up to
   * the erasure's boundary: every message event the selection names or working memory does not hold
   * as a turn (a summary, an event never taken in), and every recall and compaction event; a turn
   * the selection keeps (the evidence of the author's retained record) and promotion counts stay.
   * An event in another principal's session is erased only when the selection names it. An erased
   * event leaves a tombstone holding only its id, so the id cannot be appended again.
   *
   * @param held the ids of the turns working memory holds for a session, transcript and summary
   * @return how many events were erased
   */
  int eraseSelected(
      ErasureCertificate certificate,
      String defaultSubject,
      java.util.function.Function<MemoryScope, Set<String>> held) {
    var selection = certificate.selection().orElseThrow();
    if (!tenant.equals(certificate.segment().tenantId())) return 0;
    var named = new HashMap<String, Set<String>>();
    for (var turn : selection.sourceTurns())
      named.computeIfAbsent(turn.sessionId(), id -> new HashSet<>()).add(turn.turnId());
    // Once the erasure has run, a session it recorded no boundary for was opened after it: a new
    // write, never taken (clock-free, #871). A store restored from before the first run has lost
    // the mark too, and every session it holds predates the erasure.
    var appliedKey = boundaryPrefix + encode(certificate.requestId());
    var applied = documents.contains(appliedKey);
    int erased = 0;
    for (var key : documents.keysWithPrefix(sessionPrefix)) {
      var sessionId = decode(key.substring(sessionPrefix.length()));
      erased +=
          locked(
              sessionId,
              () -> {
                var stored = readSession(sessionId);
                if (stored == null) return 0;
                var owner = principalName(stored.session()).orElse(defaultSubject);
                var scope = MemoryScope.of(tenant, owner);
                if (!scope.segment().equals(certificate.segment().segment())) return 0;
                var selected = named.getOrDefault(sessionId, Set.of());
                var authors = owner.equals(selection.author());
                if (!authors && selected.isEmpty()) return 0;
                var boundaryKey =
                    boundaryPrefix + encode(certificate.requestId()) + "/" + encode(sessionId);
                var recorded = documents.get(boundaryKey).map(Long::parseLong);
                if (recorded.isEmpty() && applied) return 0;
                var boundary = recorded.orElse(stored.count());
                documents.put(boundaryKey, Long.toString(boundary));
                var turns = held.apply(scope.withSession(sessionId));
                int count = 0;
                for (long sequence = 0; sequence < Math.min(boundary, stored.count()); sequence++) {
                  var eventKey = eventKey(sessionId, sequence);
                  var json = documents.get(eventKey).orElse(null);
                  if (json == null || isErased(json)) continue;
                  var record = codec.fromJsonMap(json);
                  var id = (String) record.get("id");
                  var type = (String) record.get("type");
                  var erase =
                      selected.contains(id)
                          || (authors
                              && (EventType.MESSAGE.name().equals(type)
                                  ? !turns.contains(id)
                                  : !SessionMemoryEvents.ADMIT.name().equals(type)));
                  if (!erase) continue;
                  var tombstone = new LinkedHashMap<String, Object>();
                  tombstone.put("id", id);
                  tombstone.put("sessionId", sessionId);
                  tombstone.put("erased", true);
                  documents.put(eventKey, codec.toJson(tombstone));
                  count++;
                }
                if (count > 0)
                  writeSession(
                      new Stored(
                          stored.session(),
                          stored.version() + 1,
                          stored.count(),
                          stored.storedAt(),
                          stored.epoch()));
                return count;
              });
    }
    documents.put(appliedKey, "applied");
    if (erased > 0) documents.compact();
    return erased;
  }

  /**
   * Deletes every session of this tenant that belongs to {@code segment} and that this repository
   * stored at or before {@code erasedAt}, and compacts the store when it removed any, so their
   * words leave a file-backed log (#445 review). A session belongs to the segment its owner names
   * ({@link #scopeOf}), and a session that names no owner to {@code defaultSubject}'s. A session
   * stored after the erasure is the principal's new conversation and is kept (third review): the
   * same call is the erasure step and the restore guard, run again for old erasures on every pass
   * and start, so it must remove only what predates the erasure. "Stored" is this repository's own
   * clock at the first write, not the client-supplied {@code createdAt}. {@link SessionErasure}
   * runs it.
   *
   * @return how many sessions were deleted
   */
  public int eraseSegment(
      MemoryScope segment, String defaultSubject, Instant erasedAt, long segmentEpoch) {
    return eraseSegment(segment, defaultSubject, erasedAt, segmentEpoch, served);
  }

  /**
   * {@link #eraseSegment(MemoryScope, String, Instant, long)} for the erasure of {@code memory},
   * which must be the memory this repository serves; and refused, without deleting anything, when a
   * session of the segment is stamped above the memory's current epoch for it (fifth review): the
   * memory and the session store then disagree (a memory without a data directory across a restart,
   * or one restored older than the session store), and guessing could certify an erasure that kept
   * a session. The erasure stays uncertified until the stores agree.
   */
  int eraseSegment(
      MemoryScope segment,
      String defaultSubject,
      Instant erasedAt,
      long segmentEpoch,
      Object memory) {
    requireServes(memory);
    var source = epochs;
    if (source != null && tenant.equals(segment.tenantId())) {
      long current = source.applyAsLong(segment.segment());
      for (var key : documents.keysWithPrefix(sessionPrefix)) {
        var stored = documents.get(key).map(this::decodeSession).orElse(null);
        if (stored == null || stored.epoch() == null || stored.epoch() <= current) {
          continue;
        }
        var owner = principalName(stored.session()).orElse(defaultSubject);
        if (MemoryScope.of(tenant, owner).segment().equals(segment.segment())) {
          throw new IllegalStateException(
              "the session store and the memory disagree on the erasure epoch of segment "
                  + segment.tenantId()
                  + "/"
                  + segment.scopeId()
                  + ": session "
                  + stored.session().id()
                  + " is stamped "
                  + stored.epoch()
                  + " but the memory is at "
                  + current
                  + " (a memory without a data directory across a restart, or one restored"
                  + " older than the session store); the erasure stays uncertified");
        }
      }
    }
    Objects.requireNonNull(segment, "segment");
    Objects.requireNonNull(defaultSubject, "defaultSubject");
    Objects.requireNonNull(erasedAt, "erasedAt");
    if (!tenant.equals(segment.tenantId())) {
      return 0;
    }
    int deleted = 0;
    for (var key : documents.keysWithPrefix(sessionPrefix)) {
      var sessionId = decode(key.substring(sessionPrefix.length()));
      boolean removed =
          locked(
              sessionId,
              () -> {
                var stored = readSession(sessionId);
                if (stored == null) {
                  return false;
                }
                var owner = principalName(stored.session()).orElse(defaultSubject);
                if (!MemoryScope.of(tenant, owner).segment().equals(segment.segment())
                    || !predates(stored, erasedAt, segmentEpoch)) {
                  return false;
                }
                remove(stored);
                return true;
              });
      if (removed) {
        deleted++;
      }
    }
    // At once, inside the erasure, when it removed anything; a failure fails the erasure, which
    // the purge pass then completes (SessionErasure).
    if (deleted > 0) {
      documents.compact();
    }
    return deleted;
  }

  /**
   * What the turn ledger holds for a session (#445 review): the ids of the events memory has taken
   * into working memory, or decided never to take, and the erasure epoch of the segment when it was
   * last written; {@code epoch} is -1 for a session with no ledger yet.
   */
  record Ledger(java.util.Set<String> handled, long epoch) {}

  /** The session's turn ledger; empty, with epoch -1, when nothing was recorded. */
  Ledger ledger(String sessionId) {
    return locked(
        sessionId,
        () -> {
          var prefix = ledgerPrefix + encode(sessionId) + "/";
          var handled = new HashSet<String>();
          for (var key : documents.keysWithPrefix(prefix)) {
            handled.add(decode(key.substring(prefix.length())));
          }
          var epoch =
              documents.get(ledgerEpochPrefix + encode(sessionId)).map(Long::parseLong).orElse(-1L);
          return new Ledger(java.util.Set.copyOf(handled), epoch);
        });
  }

  /**
   * Records event ids as handled and the segment's erasure epoch, for a session that still exists;
   * a deleted session keeps no ledger.
   */
  void recordLedger(String sessionId, java.util.Collection<String> handled, long epoch) {
    locked(
        sessionId,
        () -> {
          if (readSession(sessionId) == null) {
            return null;
          }
          var prefix = ledgerPrefix + encode(sessionId) + "/";
          for (var id : handled) {
            documents.put(prefix + encode(id), "");
          }
          documents.put(ledgerEpochPrefix + encode(sessionId), Long.toString(epoch));
          return null;
        });
  }

  /**
   * Deletes every event record under {@code sessionId} and the index records naming it: a deleted
   * session's log, or what a crash left of one, so that a session created again under that id
   * starts empty.
   */
  private void removeLeftovers(String sessionId) {
    indexed(
        () -> {
          for (var key : documents.keysWithPrefix(eventPrefix + encode(sessionId) + "/")) {
            documents
                .get(key)
                .map(json -> (String) codec.fromJsonMap(json).get("id"))
                .ifPresent(
                    eventId -> {
                      var index = documents.get(idKey(eventId));
                      if (index.isPresent() && sessionId.equals(indexedSession(index.get()))) {
                        documents.delete(idKey(eventId));
                      }
                    });
            documents.delete(key);
          }
          return null;
        });
  }

  /** The session an index record names: the text after the sequence number and its space. */
  private static String indexedSession(String indexRecord) {
    return indexRecord.substring(indexRecord.indexOf(' ') + 1);
  }

  /**
   * Runs {@code body} under the tenant's event-id index lock. Taken only inside a session's lock,
   * never the other way round, so the two cannot deadlock.
   */
  private <T> T indexed(Supplier<T> body) {
    indexLock.lock();
    try {
      return body.get();
    } finally {
      indexLock.unlock();
    }
  }

  /**
   * Compacts the store once enough session records have been written since the last compaction;
   * only a write counts, so a replayed append that writes nothing does not.
   */
  private void compactIfDue() {
    if (rewrites.get() >= compactAfterRewrites) {
      rewrites.set(0);
      documents.compact();
    }
  }

  /**
   * Compacts the store now: what deletes and erasures removed leaves a file-backed log. The purge
   * pass runs it (as {@link SessionErasure} registers it), so an erasure is certified only once it
   * has succeeded.
   */
  public void compactStore() {
    documents.compact();
  }

  private String sessionKey(String sessionId) {
    return sessionPrefix + encode(sessionId);
  }

  private String eventKey(String sessionId, long sequence) {
    return eventPrefix + encode(sessionId) + "/" + String.format("%019d", sequence);
  }

  private String idKey(String eventId) {
    return idPrefix + encode(eventId);
  }

  private <T> T locked(String sessionId, Supplier<T> body) {
    var lock = locks[Math.floorMod(Objects.hash(tenant, sessionId), STRIPES)];
    lock.lock();
    try {
      return body.get();
    } finally {
      lock.unlock();
    }
  }

  private static void requireId(String sessionId) {
    if (sessionId == null || sessionId.isEmpty()) {
      throw new IllegalArgumentException("sessionId must not be null or empty");
    }
  }

  private static Instant micros(Instant instant) {
    return instant.truncatedTo(ChronoUnit.MICROS);
  }

  private static long number(Object value) {
    return value == null ? 0L : ((Number) value).longValue();
  }

  /** Percent-encodes a key component, so no id or tenant can reach into another's key range. */
  private static String encode(String component) {
    return URLEncoder.encode(component, StandardCharsets.UTF_8);
  }

  private static String decode(String component) {
    return java.net.URLDecoder.decode(component, StandardCharsets.UTF_8);
  }

  /** Assembles a repository over a given store, or over its own store in a directory. */
  public static final class Builder {
    private DocumentStore documents;
    private Path directory;
    private String tenant;
    private SessionEventCodec codec;
    private long compactAfterRewrites = COMPACT_AFTER_REWRITES;
    private long compactAfterDeletes = COMPACT_AFTER_DELETES;

    private Builder() {}

    /** How many session-record writes, and how many deletes, between compactions; for tests. */
    Builder compactEvery(long rewrites, long deletes) {
      if (rewrites < 1 || deletes < 1) {
        throw new IllegalArgumentException("compaction thresholds must be positive");
      }
      this.compactAfterRewrites = rewrites;
      this.compactAfterDeletes = deletes;
      return this;
    }

    /** The store the sessions are kept in; the caller owns it and closes it. */
    public Builder documents(DocumentStore documents) {
      this.documents = Objects.requireNonNull(documents, "documents");
      this.directory = null;
      return this;
    }

    /**
     * Keeps the sessions in their own append-only log in {@code directory}, which the repository
     * locks against a second writer ({@link StoreDirectoryLock}) and releases on {@link #close}.
     */
    public Builder persistentIn(Path directory) {
      this.directory = Objects.requireNonNull(directory, "directory");
      this.documents = null;
      return this;
    }

    /** The memory tenant the sessions belong to; required. */
    public Builder tenant(String tenant) {
      this.tenant = Objects.requireNonNull(tenant, "tenant");
      return this;
    }

    /** The JSON codec of events and metadata; Spring AI's default when not given. */
    public Builder codec(SessionEventCodec codec) {
      this.codec = Objects.requireNonNull(codec, "codec");
      return this;
    }

    public MemorySessionRepository build() {
      if (tenant == null || tenant.isBlank()) {
        throw new IllegalStateException("a session repository needs the memory tenant it serves");
      }
      var json = codec == null ? new SessionEventCodec() : codec;
      if (documents != null) {
        return new MemorySessionRepository(
            documents, tenant, json, compactAfterRewrites, compactAfterDeletes);
      }
      if (directory == null) {
        throw new IllegalStateException(
            "a session repository needs a store: documents(DocumentStore) or persistentIn(Path)");
      }
      var lock = StoreDirectoryLock.acquire(directory);
      try {
        var store = new FileDocumentStore(directory.resolve("sessions.log"));
        return new MemorySessionRepository(
            store, tenant, json, compactAfterRewrites, compactAfterDeletes, store, lock);
      } catch (RuntimeException | Error failure) {
        lock.close();
        throw failure;
      }
    }
  }
}
