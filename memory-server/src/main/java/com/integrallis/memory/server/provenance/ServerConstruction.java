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
package com.integrallis.memory.server.provenance;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.EmbedderIdentity;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.api.provenance.Construction;
import com.integrallis.memory.core.codec.MemoryRecordCodec;
import com.integrallis.memory.facade.Memory;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.ServiceLoader;

/**
 * The server's construction record (#55), assembled from the things configured rather than from the
 * properties that configured them.
 *
 * <p>Every field is read off the installed object: the extractor names its own model and hashes its
 * own instruction, the embedding recipe comes from the collection the engine holds, the index is
 * the class the engine reports. The one input that has to be read from configuration is the
 * vocabulary file, and it is hashed by its bytes, so an edited file with the same path is a
 * different construction.
 */
public final class ServerConstruction {

  private ServerConstruction() {}

  /**
   * What this server builds scopes with.
   *
   * @param memory the facade, whose engine supplies the index and embedding recipe
   * @param extractor the fact extractor the write path actually calls
   * @param predicates how predicates are keyed
   * @param vocabularyFile the declared vocabulary file, blank for none
   * @param embedder the embedder the facade was built with; its declared identity and dimension are
   *     recorded beside the collection's recipe, so two embedders that leave the collection without
   *     a recipe (the exact index records none) still differ when they name themselves
   */
  public static Construction of(
      Memory memory,
      FactExtractor extractor,
      PredicateResolver predicates,
      String vocabularyFile,
      Embedder embedder) {
    var chunking = new LinkedHashMap<String, String>();
    // The server stores what it is sent: documents arrive already cut by the client, so their size
    // and overlap are the client's to record (the harness writes them into each result file).
    chunking.put("documents", "client");
    chunking.put("longTextPolicy", memory.longTexts().policy());
    var embedding = new LinkedHashMap<>(memory.engine().embeddingSpace());
    embedding.put("identity", embedder.identity().map(EmbedderIdentity::describe).orElse("none"));
    embedding.putIfAbsent("dimension", String.valueOf(embedder.dimension()));
    var schema = new LinkedHashMap<String, String>();
    schema.put("record", MemoryRecordCodec.formatVersion());
    schema.put("journal", String.valueOf(AdmissionJournal.Entry.FORMAT_VERSION));
    schema.put("construction", String.valueOf(Construction.FORMAT_VERSION));
    return new Construction(
        extractor.modelId(),
        extractor.promptHashes(),
        vocabularyHash(vocabularyFile),
        predicates.describe(),
        chunking,
        embedding,
        indexNameOf(memory),
        Map.of("version", buildVersion(), "commit", buildCommit()),
        schema);
  }

  /**
   * SHA-256 over the vocabulary's sources — the file's bytes and every vocabulary found on the
   * classpath, by class — or {@code none} when there are none.
   */
  public static String vocabularyHash(String vocabularyFile) {
    var sources = new ArrayList<String>();
    if (vocabularyFile != null && !vocabularyFile.isBlank()) {
      try {
        sources.add(
            "file " + Construction.sha256(Files.readAllBytes(Path.of(vocabularyFile))) + "\n");
      } catch (IOException e) {
        throw new UncheckedIOException("cannot read predicate vocabulary: " + vocabularyFile, e);
      }
    }
    discoveredVocabularies().forEach(name -> sources.add("provider " + name + "\n"));
    return sources.isEmpty() ? "none" : Construction.sha256(String.join("", sources));
  }

  private static List<String> discoveredVocabularies() {
    return ServiceLoader.load(PredicateVocabulary.class).stream()
        .map(provider -> provider.type().getName())
        .toList();
  }

  /** The index class the engine actually holds, extracted from its own seam report. */
  public static String indexNameOf(Memory memory) {
    var seams = memory.engine().describeSeams();
    var marker = "index=";
    var from = seams.indexOf(marker);
    if (from < 0) {
      return "unknown";
    }
    var rest = seams.substring(from + marker.length());
    var end = rest.indexOf(' ');
    return end < 0 ? rest : rest.substring(0, end);
  }

  /**
   * The build this server is running, so a result can name the artifact that produced it.
   *
   * <p>Reported as unknown rather than guessed when the jar carries no manifest — an invented
   * version would be worse than none, since it is the one field whose whole job is to be checkable.
   */
  public static String buildVersion() {
    var pkg = ServerConstruction.class.getPackage();
    var version = pkg == null ? null : pkg.getImplementationVersion();
    return version == null || version.isBlank() ? "unknown" : version;
  }

  /**
   * The source commit the build recorded (memory-server's {@code generateBuildInfo} task), or
   * {@code unknown} when the resource is absent.
   */
  public static String buildCommit() {
    try (InputStream in =
        ServerConstruction.class.getResourceAsStream("/META-INF/memory-server-build.properties")) {
      if (in == null) {
        return "unknown";
      }
      var properties = new Properties();
      properties.load(in);
      var commit = properties.getProperty("commit", "").strip();
      return commit.isEmpty() ? "unknown" : commit;
    } catch (IOException e) {
      return "unknown";
    }
  }
}
