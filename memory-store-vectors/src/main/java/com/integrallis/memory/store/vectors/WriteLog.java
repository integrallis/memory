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
package com.integrallis.memory.store.vectors;

import com.integrallis.vectors.core.Document;
import com.integrallis.vectors.core.MetadataValue;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * The vectors index's write-ahead log (#339): the writes committed since the collection last wrote
 * a generation, appended one frame per commit and made durable with one {@code fsync} per commit.
 *
 * <p><b>Why.</b> vectors' {@code FLAT} commit writes every document of the collection into a new
 * generation (vectors-db 0.1.36 {@code VectorCollectionImpl.commitPersistent}: {@code vectors.bin},
 * {@code metadata.bin} and {@code idmap.bin} in full; the append path that avoids it is HNSW-only).
 * Committing one generation per memory write made a write cost a copy of the whole collection.
 * Appending the write here costs its own bytes; {@link VectorCollectionIndex} folds the log into a
 * generation once it reaches a fraction of the generation's size, so the folds cost a bounded
 * number of records per write however large the collection grows.
 *
 * <p><b>Format.</b> A 20-byte header (magic, version, dimension, and a random 8-byte salt drawn
 * when the log is created), then one frame per commit: a big-endian payload length, the CRC-32 of
 * the payload, the CRC-32 of the salt, the frame's file offset and those eight bytes, and the
 * payload: the number of operations, then each operation's length and bytes, an upsert (document
 * id, content hash, vector, metadata) or a delete (document id). Never a document's text: memory
 * does not store it in the index (#330), and a document carrying text is refused here.
 *
 * <p><b>Reading.</b> A commit is one frame under one checksum, so it replays whole or not at all,
 * as a generation commit did: a crash mid-append never applies an upsert without the deletions
 * committed beside it. Frames are applied in order and replay is idempotent, so a crash between the
 * generation that absorbed the log and the deletion of the log replays the same writes onto a
 * generation that already holds them.
 *
 * <p><b>Torn or damaged.</b> Every commit is synced before the next append begins, so only the last
 * append can be torn. A frame that is not valid (its header checksum, its length, or its payload
 * checksum fails) is therefore a torn tail only when no valid frame starts at any later offset, and
 * is refused ({@link Damaged}) when one does (review of #516). That decides by what the bytes after
 * it are, not by what they look like: a torn commit whose first page never reached the device but
 * whose later pages did is dropped, and a damaged length or garbage in a middle frame, with
 * committed frames after it, refuses the open rather than silently dropping those commits and
 * undoing their deletions. The scan tests each offset with the same checks the reader applies, so a
 * committed frame after the bad one is always found; the header checksum rejects an offset that is
 * not a frame in constant time. A false match needs both checksums and the decode to pass on bytes
 * that are not a frame, and costs a refusal, never a lost commit; the salt and the offset in the
 * header checksum keep a frame a caller wrote into a record's metadata, or a frame's bytes at
 * another offset, from passing (review of #516), short of a 32-bit CRC collision or a writer who
 * can read the file's salt. The scan starts after a bad frame whose header checksum holds, at the
 * end of the span that header states, and otherwise costs one header checksum per byte of the
 * remaining file: linear, up to the log's size (at most about a quarter of the generation's bytes
 * before a fold). A log header of zeros (a crash while creating it, before any frame) reads as no
 * log; a zero header with bytes after it is refused, since the header is synced before any frame is
 * written. A dropped tail is cut off only when the next commit appends, so an opener that only
 * reads changes nothing.
 *
 * <p><b>Directory.</b> The log's directory is synced after the log is created and after it is
 * unlinked, so neither the file's existence nor its removal is lost to a power cut that the file's
 * own {@code fsync} survived.
 */
final class WriteLog implements AutoCloseable {

  /** The file's name under the collection's storage root. */
  static final String FILE = "memory-writes.log";

  private static final int MAGIC = 0x4D574C31; // "MWL1"
  private static final int VERSION = 4;

  /** Magic, version, dimension, and the log's salt (8 bytes, random, drawn when it is created). */
  static final int HEADER_BYTES = 20;

  private static final java.security.SecureRandom SALTS = new java.security.SecureRandom();
  private static final int FRAME_HEADER_BYTES = 12;

  /**
   * The shortest payload a commit can have: its operation count, one operation's length, and a
   * delete of the empty id (kind byte and string length).
   */
  private static final int MIN_COMMIT_BYTES = 4 + 4 + 1 + 4;

  private static final byte UPSERT = 1;
  private static final byte DELETE = 2;

  private static final byte STR = 1;
  private static final byte NUM = 2;
  private static final byte BOOL = 3;
  private static final byte TAGS = 4;

  /** One logged operation. */
  sealed interface Op permits Upsert, Delete {
    String documentId();
  }

  /** A document written under its id. */
  record Upsert(Document document) implements Op {
    @Override
    public String documentId() {
      return document.id();
    }
  }

  /** A document id deleted. */
  record Delete(String documentId) implements Op {}

  /** A log that cannot be read as frames a crash could leave; never silently truncated. */
  static final class Damaged extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Damaged(String message) {
      super(message);
    }
  }

  private final Path file;
  private final int dimension;
  private long validLength;
  private FileChannel channel;

  /** How many times the log's directory was synced: a counter for tests (review of #516). */
  private int directorySyncs;

  /** Folded into every frame's header checksum; read from the header, or drawn at creation. */
  private long salt;

  private WriteLog(Path file, int dimension, long validLength, long salt) {
    this(file, dimension, validLength);
    this.salt = salt;
  }

  private WriteLog(Path file, int dimension, long validLength) {
    this.file = file;
    this.dimension = dimension;
    this.validLength = validLength;
  }

  /**
   * Opens the log under {@code storageRoot} and returns its operations, in order. Reads only:
   * nothing is created, cut or rewritten.
   *
   * @throws Damaged if a frame inside the log fails its checksum, or the header is not this format
   */
  static Opened open(Path storageRoot, int dimension) {
    var file = storageRoot.resolve(FILE);
    byte[] bytes;
    try {
      bytes = Files.readAllBytes(file);
    } catch (NoSuchFileException absent) {
      return new Opened(new WriteLog(file, dimension, 0L), List.of());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the vectors write log " + file, e);
    }
    if (bytes.length < HEADER_BYTES || zeroFrom(bytes, 0)) {
      // The header is written and synced before any frame: shorter, or all zero (a size that
      // reached the device without its data), is a crash while creating it.
      return new Opened(new WriteLog(file, dimension, 0L), List.of());
    }
    var buffer = ByteBuffer.wrap(bytes);
    if (buffer.getInt(0) != MAGIC || buffer.getInt(4) != VERSION) {
      throw new Damaged(
          file
              + " is not a vectors write log of version "
              + VERSION
              + (zeroFrom(bytes, 0, HEADER_BYTES)
                  ? ": its header is zero but bytes follow it, and the header is synced before"
                      + " any frame is written"
                  : ""));
    }
    if (buffer.getInt(8) != dimension) {
      throw new Damaged(
          file + " holds " + buffer.getInt(8) + "-dimensional vectors; the index has " + dimension);
    }
    var salt = buffer.getLong(12);
    var ops = new ArrayList<Op>();
    var position = HEADER_BYTES;
    while (position < bytes.length) {
      var claimed = headerLength(bytes, position, salt);
      var length = claimed >= 0 ? payloadChecked(bytes, position, claimed) : -1;
      if (length >= 0) {
        // Header and payload checksums hold: a commit as this class wrote it. One that does not
        // decode was written by something else.
        ops.addAll(
            decodeCommit(ByteBuffer.wrap(bytes, position + FRAME_HEADER_BYTES, length), dimension));
        position += FRAME_HEADER_BYTES + length;
        continue;
      }
      // Not a valid frame. Every commit before the last was synced before the next append began,
      // so only the last append can be torn: this is a torn tail only if no valid frame starts
      // anywhere after it (review of #516). Each offset is tested with the same checks, so no
      // commit that reached the device after this point is dropped. A header whose checksum holds
      // is taken to state its length truly: the checksum covers the salt and the offset, so short
      // of a 32-bit CRC collision (about 2^-32), or a writer with access to the file and its salt,
      // these bytes were written here as this frame's header. No later frame can start inside that
      // span, so the scan starts where it ends, and a frame that runs past the end of the file is
      // torn with nothing to scan. Otherwise the scan costs one header checksum per remaining byte.
      var from = claimed >= 0 ? position + FRAME_HEADER_BYTES + claimed : position + 1;
      for (var later = from; later + FRAME_HEADER_BYTES <= bytes.length; later++) {
        var header = headerLength(bytes, later, salt);
        var found = header >= 0 ? payloadChecked(bytes, later, header) : -1;
        if (found >= 0 && decodes(bytes, later, found, dimension)) {
          throw new Damaged(
              file
                  + ": the frame at byte "
                  + position
                  + " is not valid, and a valid frame starts at byte "
                  + later
                  + " after it; a torn append leaves no frame after the bad one");
        }
      }
      break; // torn: the last append never all reached the device
    }
    return new Opened(new WriteLog(file, dimension, position, salt), List.copyOf(ops));
  }

  /** Whether every byte of {@code bytes} from {@code from} on is zero; true when none is left. */
  private static boolean zeroFrom(byte[] bytes, int from) {
    return zeroFrom(bytes, from, bytes.length);
  }

  /** Whether every byte of {@code bytes} in {@code [from, to)} is zero. */
  private static boolean zeroFrom(byte[] bytes, int from, int to) {
    for (var i = from; i < to; i++) {
      if (bytes[i] != 0) {
        return false;
      }
    }
    return true;
  }

  /**
   * The payload length the frame header at {@code at} states, if its checksum holds and the length
   * is one a commit can have, or -1. The checksum covers the log's salt and the frame's own offset
   * as well as the length and the payload checksum (review of #516): a damaged length is caught
   * here, an offset that is not a frame is rejected without reading a payload, and a frame copied
   * to another offset, or written by a caller as a record's metadata (it cannot know the salt), is
   * not a frame.
   */
  private static int headerLength(byte[] bytes, int at, long salt) {
    if (bytes.length - at < FRAME_HEADER_BYTES) {
      return -1;
    }
    var buffer = ByteBuffer.wrap(bytes);
    var length = buffer.getInt(at);
    if (length < MIN_COMMIT_BYTES
        || headerChecksum(salt, at, length, buffer.getInt(at + 4)) != buffer.getInt(at + 8)) {
      return -1;
    }
    return length;
  }

  /** {@code length} if the frame at {@code at} holds all its payload and its checksum, or -1. */
  private static int payloadChecked(byte[] bytes, int at, int length) {
    if (length > bytes.length - at - FRAME_HEADER_BYTES) {
      return -1;
    }
    var payload = new CRC32();
    payload.update(bytes, at + FRAME_HEADER_BYTES, length);
    return (int) payload.getValue() == ByteBuffer.wrap(bytes).getInt(at + 4) ? length : -1;
  }

  /** The checksum of a frame header: over the salt, the offset, the length and the payload's. */
  private static int headerChecksum(long salt, long offset, int length, int payloadCrc) {
    var crc = new CRC32();
    crc.update(
        ByteBuffer.allocate(24)
            .putLong(salt)
            .putLong(offset)
            .putInt(length)
            .putInt(payloadCrc)
            .array());
    return (int) crc.getValue();
  }

  /** Whether the checked frame at {@code at} decodes as a commit. */
  private static boolean decodes(byte[] bytes, int at, int length, int dimension) {
    try {
      decodeCommit(ByteBuffer.wrap(bytes, at + FRAME_HEADER_BYTES, length), dimension);
      return true;
    } catch (Damaged notACommit) {
      return false;
    }
  }

  /** The operations of one commit's payload, in order. */
  private static List<Op> decodeCommit(ByteBuffer in, int dimension) {
    try {
      var count = in.getInt();
      if (count < 1 || count > in.remaining()) {
        throw new Damaged("a commit of the vectors write log claims " + count + " operations");
      }
      var ops = new ArrayList<Op>(count);
      for (var i = 0; i < count; i++) {
        var length = in.getInt();
        if (length < 0 || length > in.remaining()) {
          throw new Damaged("an operation of the vectors write log claims " + length + " bytes");
        }
        ops.add(decode(in.slice(in.position(), length), dimension));
        in.position(in.position() + length);
      }
      if (in.hasRemaining()) {
        throw new Damaged("a commit of the vectors write log has bytes after its last operation");
      }
      return ops;
    } catch (java.nio.BufferUnderflowException e) {
      throw new Damaged("a commit of the vectors write log does not decode: " + e);
    }
  }

  /** Whether {@code storageRoot} holds a write log with at least one frame's bytes. */
  static boolean holdsFrames(Path storageRoot) {
    try {
      return Files.size(storageRoot.resolve(FILE)) > HEADER_BYTES;
    } catch (NoSuchFileException absent) {
      return false;
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the vectors write log under " + storageRoot, e);
    }
  }

  /** A log opened for appending, and what it held. */
  record Opened(WriteLog log, List<Op> ops) {}

  /**
   * Appends {@code ops} as one commit, one frame under one checksum, and syncs it to disk before
   * returning.
   */
  void append(List<Op> ops) {
    if (ops.isEmpty()) {
      return;
    }
    try {
      var commit = new ByteArrayOutputStream();
      var body = new DataOutputStream(commit);
      body.writeInt(ops.size());
      for (var op : ops) {
        var encoded = encode(op);
        body.writeInt(encoded.length);
        body.write(encoded);
      }
      body.flush();
      var payload = commit.toByteArray();
      var crc = new CRC32();
      crc.update(payload);
      var target = channel();
      var out = new ByteArrayOutputStream(payload.length + FRAME_HEADER_BYTES);
      var data = new DataOutputStream(out);
      data.writeInt(payload.length);
      data.writeInt((int) crc.getValue());
      data.writeInt(headerChecksum(salt, validLength, payload.length, (int) crc.getValue()));
      data.write(payload);
      data.flush();
      var frames = ByteBuffer.wrap(out.toByteArray());
      target.position(validLength);
      while (frames.hasRemaining()) {
        target.write(frames);
      }
      target.force(false);
      validLength = target.position();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot append to the vectors write log " + file, e);
    }
  }

  private FileChannel channel() throws IOException {
    if (channel != null) {
      return channel;
    }
    var fresh = validLength < HEADER_BYTES;
    channel =
        FileChannel.open(
            file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.READ);
    if (fresh) {
      channel.truncate(0);
      salt = SALTS.nextLong();
      var header = ByteBuffer.allocate(HEADER_BYTES);
      header.putInt(MAGIC).putInt(VERSION).putInt(dimension).putLong(salt).flip();
      while (header.hasRemaining()) {
        channel.write(header, HEADER_BYTES - header.remaining());
      }
      channel.force(true);
      forceDirectory();
      validLength = HEADER_BYTES;
    } else if (channel.size() > validLength) {
      // The torn frame a crash left: cut off before anything is appended after it.
      channel.truncate(validLength);
    }
    return channel;
  }

  /** Bytes of the log that hold valid frames, the header included; 0 when there is no log. */
  long length() {
    return validLength;
  }

  /**
   * Deletes the log file: called once a generation holds every write in it. The next append starts
   * a new file.
   */
  void delete() {
    close();
    try {
      if (Files.deleteIfExists(file)) {
        forceDirectory();
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot delete the vectors write log " + file, e);
    }
    validLength = 0L;
  }

  /** Directory syncs so far: see {@link #directorySyncs}. */
  int directorySyncs() {
    return directorySyncs;
  }

  /**
   * Syncs the log's directory, so its creation or removal survives a power cut. A platform that
   * cannot open a directory as a channel (Windows) leaves it to its file system's journal.
   */
  private void forceDirectory() throws IOException {
    var parent = file.toAbsolutePath().getParent();
    if (parent == null) {
      return;
    }
    try (var directory = FileChannel.open(parent, StandardOpenOption.READ)) {
      directory.force(true);
    } catch (java.nio.file.AccessDeniedException unsupported) {
      // Windows refuses to open a directory as a channel; NTFS journals the change itself.
    }
    directorySyncs++;
  }

  @Override
  public void close() {
    if (channel != null) {
      try {
        channel.close();
      } catch (IOException e) {
        throw new UncheckedIOException("cannot close the vectors write log " + file, e);
      } finally {
        channel = null;
      }
    }
  }

  private static byte[] encode(Op op) throws IOException {
    var out = new ByteArrayOutputStream();
    var data = new DataOutputStream(out);
    switch (op) {
      case Upsert(var document) -> {
        if (document.text() != null) {
          throw new IllegalArgumentException(
              "the vectors write log never stores a document's text (#330): " + document.id());
        }
        data.writeByte(UPSERT);
        writeString(data, document.id());
        data.writeBoolean(document.contentHash() != null);
        if (document.contentHash() != null) {
          writeString(data, document.contentHash());
        }
        var vector = Objects.requireNonNull(document.vector(), "vector");
        data.writeInt(vector.length);
        for (var v : vector) {
          data.writeFloat(v);
        }
        data.writeInt(document.metadata().size());
        for (var entry : document.metadata().entrySet()) {
          writeString(data, entry.getKey());
          switch (entry.getValue()) {
            case MetadataValue.Str(var value) -> {
              data.writeByte(STR);
              writeString(data, value);
            }
            case MetadataValue.Num(var value) -> {
              data.writeByte(NUM);
              data.writeDouble(value);
            }
            case MetadataValue.Bool(var value) -> {
              data.writeByte(BOOL);
              data.writeBoolean(value);
            }
            case MetadataValue.Tags(var values) -> {
              data.writeByte(TAGS);
              data.writeInt(values.size());
              for (var value : values) {
                writeString(data, value);
              }
            }
          }
        }
      }
      case Delete(var documentId) -> {
        data.writeByte(DELETE);
        writeString(data, documentId);
      }
    }
    data.flush();
    return out.toByteArray();
  }

  private static Op decode(ByteBuffer in, int dimension) {
    try {
      var kind = in.get();
      var id = readString(in);
      if (kind == DELETE) {
        return new Delete(id);
      }
      if (kind != UPSERT) {
        throw new Damaged("unknown operation " + kind + " in the vectors write log");
      }
      var hash = in.get() != 0 ? readString(in) : null;
      var length = in.getInt();
      if (length != dimension) {
        throw new Damaged(
            "a logged vector has " + length + " dimensions; the index has " + dimension);
      }
      var vector = new float[length];
      for (var i = 0; i < length; i++) {
        vector[i] = in.getFloat();
      }
      var entries = in.getInt();
      var metadata = new LinkedHashMap<String, MetadataValue>();
      for (var i = 0; i < entries; i++) {
        var key = readString(in);
        var type = in.get();
        MetadataValue value =
            switch (type) {
              case STR -> new MetadataValue.Str(readString(in));
              case NUM -> new MetadataValue.Num(in.getDouble());
              case BOOL -> new MetadataValue.Bool(in.get() != 0);
              case TAGS -> {
                var count = in.getInt();
                var tags = new ArrayList<String>(count);
                for (var t = 0; t < count; t++) {
                  tags.add(readString(in));
                }
                yield new MetadataValue.Tags(tags);
              }
              default ->
                  throw new Damaged("unknown metadata type " + type + " in the vectors write log");
            };
        metadata.put(key, value);
      }
      return new Upsert(
          hash == null
              ? new Document(id, vector, null, Map.copyOf(metadata))
              : Document.withHash(id, vector, hash, metadata));
    } catch (java.nio.BufferUnderflowException | IllegalArgumentException e) {
      // A frame that passed its checksum but does not decode was written by something else.
      throw new Damaged("a frame of the vectors write log does not decode: " + e);
    }
  }

  private static void writeString(DataOutputStream out, String value) throws IOException {
    var bytes = value.getBytes(StandardCharsets.UTF_8);
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static String readString(ByteBuffer in) {
    var length = in.getInt();
    if (length < 0 || length > in.remaining()) {
      throw new IllegalArgumentException("string length " + length);
    }
    var bytes = new byte[length];
    in.get(bytes);
    return new String(bytes, StandardCharsets.UTF_8);
  }
}
