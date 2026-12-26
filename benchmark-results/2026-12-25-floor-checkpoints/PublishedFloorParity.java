import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.store.vectors.ObjectStoreFloor;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import com.integrallis.vectors.db.GenerationSync;
import com.integrallis.vectors.storage.backend.HeapStorageBackend;
import io.jhdf.HdfFile;
import io.jhdf.api.Dataset;
import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Frozen published-vector parity instrument; no timing or retrieval-quality claim. */
public final class PublishedFloorParity {
  private static final MemoryScope SCOPE = MemoryScope.of("qualification", "owner");
  private static final String PREFIX = "parity/";

  public static void main(String[] args) throws Exception {
    if (args.length != 2) throw new IllegalArgumentException("dataset-directory fresh-output-directory");
    Path data = Path.of(args[0]);
    Path output = Path.of(args[1]).toAbsolutePath();
    Files.createDirectory(output);
    try (var rankings = Files.newBufferedWriter(output.resolve("rankings.tsv"));
        var observations = Files.newBufferedWriter(output.resolve("observations.tsv"))) {
      rankings.write("dataset\tincremental\tstate\tquery\tarm\trank\tid\tscoreBits\n");
      observations.write("dataset\tincremental\tstate\trecords\tqueries\tparity\n");
      run(data, output, "glove-100-angular",
          "544af1d5e84e112cd4749571dcfd8ca109818a572f850af75a3a09e093a953c4", rankings, observations);
      run(data, output, "fashion-mnist-784-euclidean",
          "7f24e5122b71346346686a6ea80e08d9145b9c020f9f2db4c4c799dfcfc96a07", rankings, observations);
    }
    Files.writeString(output.resolve("SUCCESS"), "Both pinned fixtures passed all states and formats.\n");
  }

  private static void run(Path data, Path output, String name, String expectedHash,
      BufferedWriter rankings, BufferedWriter observations) throws Exception {
    Path input = data.resolve(name + ".hdf5");
    var digest = MessageDigest.getInstance("SHA-256");
    try (var stream = Files.newInputStream(input)) {
      byte[] bytes = new byte[131072];
      int n;
      while ((n = stream.read(bytes)) >= 0) digest.update(bytes, 0, n);
    }
    String hash = HexFormat.of().formatHex(digest.digest());
    require(hash.equals(expectedHash), "input hash mismatch: " + name);
    Files.writeString(output.resolve(name + ".sha256"), hash + "  " + input.getFileName() + "\n");
    float[][] train;
    float[][] queries;
    try (var hdf = new HdfFile(input)) {
      train = rows(hdf.getDatasetByPath("/train"), 4160);
      queries = rows(hdf.getDatasetByPath("/test"), 64);
    }
    for (boolean incremental : List.of(false, true)) {
      Path root = output.resolve(name + "-" + incremental);
      var expected = new LinkedHashMap<String, Integer>();
      try (var control = new Arm(root.resolve("control"), train[0].length, incremental, false);
          var grouped = new Arm(root.resolve("grouped"), train[0].length, incremental, true)) {
        for (String state : List.of("seed", "append", "replace", "delete")) {
          int start = state.equals("seed") ? 0 : state.equals("append") ? 4096 : state.equals("replace") ? 0 : 64;
          int end = state.equals("seed") ? 4096 : start + 32;
          for (int i = start; i < end; i++) {
            String id = "record-" + i;
            if (state.equals("delete")) {
              expected.remove(id);
              for (var arm : List.of(control, grouped)) {
                arm.floor.documentStore().delete(id);
                arm.index.delete(SCOPE, id);
                arm.index.commit();
              }
            } else {
              int row = state.equals("replace") ? 4128 + i : i;
              expected.put(id, row);
              for (var arm : List.of(control, grouped)) {
                arm.write(id, row, train[row]);
                if (!state.equals("seed")) arm.index.commit();
              }
            }
          }
          if (state.equals("seed")) {
            control.index.commit();
            grouped.index.commit();
          }
          control.flush();
          grouped.flush();
          try (var controlCold = control.cold(root.resolve("control-" + state));
              var groupedCold = grouped.cold(root.resolve("grouped-" + state))) {
            var arms = List.of(control, grouped, controlCold, groupedCold);
            for (var arm : arms) arm.verify(expected, train, state.equals("delete"));
            for (int q = 0; q < queries.length; q++) {
              List<String> reference = null;
              for (int a = 0; a < arms.size(); a++) {
                String label = List.of("control", "grouped", "control-cold", "grouped-cold").get(a);
                var hits = arms.get(a).index.search(queries[q], 10, MemoryFilter.any().inScope(SCOPE));
                var ids = hits.stream().map(ScoredId::id).toList();
                require(ids.size() == 10 && ids.stream().distinct().count() == 10,
                    "incomplete or duplicate ranking");
                require(expected.keySet().containsAll(ids), "unknown ranked id");
                for (int rank = 0; rank < hits.size(); rank++) {
                  var hit = hits.get(rank);
                  rankings.write(name + "\t" + incremental + "\t" + state + "\t" + q + "\t"
                      + label + "\t" + rank + "\t" + hit.id() + "\t"
                      + Double.doubleToLongBits(hit.score()) + "\n");
                }
                if (reference == null) reference = ids;
                else require(reference.equals(ids), "ranked-ID mismatch: " + name + "/"
                    + incremental + "/" + state + "/" + q + "/" + label);
              }
            }
          }
          rankings.flush();
          observations.write(name + "\t" + incremental + "\t" + state + "\t"
              + expected.size() + "\t64\tPASS\n");
          observations.flush();
          System.out.println("PARITY " + name + "/" + incremental + "/" + state + " PASS");
        }
      }
    }
  }

  private static final class Arm implements AutoCloseable {
    private final HeapStorageBackend backend;
    private final ObjectStoreFloor floor;
    private final VectorCollectionIndex index;
    private final int dimension;
    private final boolean incremental;
    private final boolean grouped;

    Arm(Path path, int dimension, boolean incremental, boolean grouped) {
      this(new HeapStorageBackend(), path, dimension, incremental, grouped);
    }

    Arm(HeapStorageBackend backend, Path path, int dimension, boolean incremental, boolean grouped) {
      this.backend = backend;
      this.dimension = dimension;
      this.incremental = incremental;
      this.grouped = grouped;
      floor = ObjectStoreFloor.builder(backend, PREFIX, path).commitInterval(Duration.ZERO)
          .incrementalVectors(incremental).groupVectorCommits(grouped).open();
      index = (VectorCollectionIndex) floor.vectorIndex(new Embedder() {
        @Override public int dimension() { return dimension; }
        @Override public float[] embed(String text) { throw new AssertionError("precomputed vectors"); }
      }).orElseThrow();
    }

    Arm cold(Path path) { return new Arm(backend, path, dimension, incremental, grouped); }

    void write(String id, int row, float[] vector) {
      String text = "Published input row " + row;
      floor.documentStore().put(id, text);
      index.upsert(MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, text, Map.of(), Instant.EPOCH), vector);
    }

    void flush() throws Exception {
      floor.commit();
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (GenerationSync.currentGeneration(backend, PREFIX + "vectors/") < index.storedGeneration()) {
        require(System.nanoTime() < deadline, "shipping timeout");
        Thread.sleep(10);
      }
      floor.commit();
    }

    void verify(Map<String, Integer> expected, float[][] train, boolean deleted) {
      require(index.size() == expected.size(), "record count mismatch");
      for (var entry : expected.entrySet()) {
        require(index.contains(SCOPE, entry.getKey()), "missing record");
        require(floor.documentStore().get(entry.getKey()).orElseThrow()
            .equals("Published input row " + entry.getValue()), "record text mismatch");
        var vector = train[entry.getValue()];
        double norm = 0;
        for (float v : vector) norm += (double) v * v;
        var unit = vector.clone();
        if (norm != 0) {
          double magnitude = Math.sqrt(norm);
          for (int d = 0; d < unit.length; d++) unit[d] = (float) (unit[d] / magnitude);
        }
        require(Arrays.equals(unit, index.vectorOf(SCOPE, entry.getKey()).orElseThrow()), "vector mismatch");
      }
      if (deleted) for (int i = 64; i < 96; i++) {
        require(!index.contains(SCOPE, "record-" + i), "deleted vector survived");
        require(floor.documentStore().get("record-" + i).isEmpty(), "deleted record survived");
      }
    }

    @Override public void close() {
      index.close();
      floor.documentStore().close();
      floor.sessionStore().close();
      floor.attachmentStore().close();
      floor.erasureLedger().close();
      floor.close();
    }
  }

  private static float[][] rows(Dataset dataset, int count) {
    int dimension = dataset.getDimensions()[1];
    Object raw = dataset.getData(new long[] {0, 0}, new int[] {count, dimension});
    if (raw instanceof float[][] matrix) return matrix;
    if (raw instanceof float[] flat) {
      float[][] matrix = new float[count][];
      for (int i = 0; i < count; i++) matrix[i] = Arrays.copyOfRange(flat, i * dimension, (i + 1) * dimension);
      return matrix;
    }
    throw new IllegalArgumentException("unexpected dataset type: " + raw.getClass());
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
