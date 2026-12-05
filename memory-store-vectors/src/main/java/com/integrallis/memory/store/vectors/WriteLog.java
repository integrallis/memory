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
 * <p><b>Format.</b> A 12-byte header (magic, version, dimension), then one frame per commit: a
 * big-endian payload length, the CRC-32 of the payload, and the payload: the number of operations,
 * then each operation's length and bytes, an upsert (document id, content hash, vector, metadata)
 * or a delete (document id). Never a document's text: memory does not store it in the index (#330),
 * and a document carrying text is refused here.
 *
 * <p><b>Reading.</b> A commit is one frame under one checksum, so it replays whole or not at all,
 * as a generation commit did: a crash mid-append never applies an upsert without the deletions
 * committed beside it (review of #516). Frames are applied in order and replay is idempotent, so a
 * crash between the generation that absorbed the log and the deletion of the log replays the same
 * writes onto a generation that already holds them. A crash mid-append leaves at most a torn last
 * frame: its length runs past the end of the file, or it fails its checksum (or is shorter than any
 * commit) with nothing but zero bytes after it. Zero bytes are what a file system can leave after a
 * power loss when it kept a file's grown size without its data, so a zero-filled tail, from any
 * byte on, is torn too. A torn frame is dropped, and the file is cut back to the valid prefix only
 * when the next commit appends, so an opener that only reads changes nothing. A frame that fails
 * its checksum with non-zero bytes after it is not a torn append; the read refuses ({@link
 * Damaged}) rather than drop the writes after it, which could include deletions.
 *
 * <p><b>Directory.</b> The log's directory is synced after the log is created and after it is
 * unlinked, so neither the file's existence nor its removal is lost to a power cut that the file's
 * own {@code fsync} survived.
 */
final class WriteLog implements AutoCloseable {

  /** The file's name under the collection's storage root. */
  static final String FILE = "memory-writes.log";

  private static final int MAGIC = 0x4D574C31; // "MWL1"
  private static final int VERSION = 2;
  static final int HEADER_BYTES = 12;
  private static final int FRAME_HEADER_BYTES = 8;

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
    if (bytes.length < HEADER_BYTES) {
      // The header is written and synced before any frame: shorter is a crash while creating it.
      return new Opened(new WriteLog(file, dimension, 0L), List.of());
    }
    var buffer = ByteBuffer.wrap(bytes);
    if (buffer.getInt(0) != MAGIC || buffer.getInt(4) != VERSION) {
      throw new Damaged(file + " is not a vectors write log of version " + VERSION);
    }
    if (buffer.getInt(8) != dimension) {
      throw new Damaged(
          file + " holds " + buffer.getInt(8) + "-dimensional vectors; the index has " + dimension);
    }
    var ops = new ArrayList<Op>();
    var position = HEADER_BYTES;
    while (position < bytes.length) {
      var remaining = bytes.length - position;
      if (zeroFrom(bytes, position)) {
        break; // torn: the file's size grew but its data never reached the device
      }
      if (remaining < FRAME_HEADER_BYTES) {
        break; // torn: a frame header cut short
      }
      var length = buffer.getInt(position);
      if (length < 0 || length > remaining - FRAME_HEADER_BYTES) {
        break; // torn: the frame runs past the end of the file
      }
      var end = position + FRAME_HEADER_BYTES + length;
      var crc = new CRC32();
      crc.update(bytes, position + FRAME_HEADER_BYTES, length);
      if (length < MIN_COMMIT_BYTES || (int) crc.getValue() != buffer.getInt(position + 4)) {
        if (zeroFrom(bytes, end)) {
          break; // torn: the last commit's bytes never all arrived
        }
        throw new Damaged(
            file
                + ": the frame at byte "
                + position
                + (length < MIN_COMMIT_BYTES
                    ? " is shorter than any commit"
                    : " fails its checksum")
                + " and is followed by "
                + (bytes.length - end)
                + " more bytes that are not all zero, which a torn append cannot leave");
      }
      ops.addAll(
          decodeCommit(ByteBuffer.wrap(bytes, position + FRAME_HEADER_BYTES, length), dimension));
      position = end;
    }
    return new Opened(new WriteLog(file, dimension, position), List.copyOf(ops));
  }

  /** Whether every byte of {@code bytes} from {@code from} on is zero; true when none is left. */
  private static boolean zeroFrom(byte[] bytes, int from) {
    for (var i = from; i < bytes.length; i++) {
      if (bytes[i] != 0) {
        return false;
      }
    }
    return true;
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
      var out = new ByteArrayOutputStream(payload.length + FRAME_HEADER_BYTES);
      var data = new DataOutputStream(out);
      data.writeInt(payload.length);
      data.writeInt((int) crc.getValue());
      data.write(payload);
      data.flush();
      var frames = ByteBuffer.wrap(out.toByteArray());
      var target = channel();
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
      var header = ByteBuffer.allocate(HEADER_BYTES);
      header.putInt(MAGIC).putInt(VERSION).putInt(dimension).flip();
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
