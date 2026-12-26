import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.core.WindowedEmbedder;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import com.integrallis.memory.spring.ai.session.MemorySessionRepository;
import com.integrallis.memory.spring.ai.session.SemanticSearchSessionRepository;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventQuery;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Instrument for #443; product retrieval is called without modification. */
public final class SearchQualification {
  static final String MODEL = "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";
  static final String MODEL_HASH = "2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6";
  static final JsonMapper JSON = JsonMapper.builder().build();

  static List<String> strings(JsonNode nodes) {
    var result = new ArrayList<String>();
    for (var node : nodes) result.add(node.asString());
    return result;
  }

  static String hash(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  static Embedder toy() {
    return new Embedder() {
      public int dimension() { return 2; }
      public float[] embed(String text) {
        if (text.contains("bill") || text.contains("payment")) return new float[] {1, 0};
        if (text.contains("invoice")) return new float[] {0.6f, 0.8f};
        return new float[] {0, 1};
      }
    };
  }

  static final class Cached implements Embedder {
    private final Embedder delegate;
    private final Map<String, float[]> cache = new HashMap<>();
    Cached(Embedder delegate) { this.delegate = delegate; }
    public int dimension() { return delegate.dimension(); }
    public float[] embed(String text) { return cache.computeIfAbsent(text, delegate::embed); }
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 3 || !List.of("preflight", "published").contains(args[2]))
      throw new IllegalArgumentException("input.json new-output-directory preflight|published");
    boolean preflight = args[2].equals("preflight");
    Path input = Path.of(args[0]), output = Path.of(args[1]);
    Files.createDirectory(output);
    Instant started = Instant.now();
    long deadline = System.nanoTime() + Duration.ofHours(2).toNanos();
    var bytes = Files.readAllBytes(input);
    var fixture = JSON.readTree(bytes);
    var receipt = new LinkedHashMap<String, Object>();
    receipt.put("schema", "memory-conversation-search-v1");
    receipt.put("kind", args[2]);
    receipt.put("startedUtc", started.toString());
    receipt.put("inputSha256", hash(bytes));
    receipt.put("instrumentSha256", hash(Files.readAllBytes(Path.of("benchmark-results/2026-12-25-session-search/SearchQualification.java"))));
    receipt.put("java", System.getProperty("java.runtime.version"));
    receipt.put("vm", System.getProperty("java.vm.name"));
    receipt.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
    receipt.put("arch", System.getProperty("os.arch"));
    receipt.put("availableProcessors", Runtime.getRuntime().availableProcessors());
    receipt.put("maxHeap", Runtime.getRuntime().maxMemory());
    receipt.put("jvmArguments", java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments());
    var source = new ProcessBuilder("git", "rev-parse", "HEAD").start();
    receipt.put("sourceCommit", new String(source.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip());
    if (source.waitFor() != 0) throw new IllegalStateException("cannot identify source");
    var libraries = new java.util.TreeMap<String, String>();
    for (var part : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
      var file = Path.of(part);
      if (Files.isRegularFile(file)) libraries.put(file.getFileName().toString(), hash(Files.readAllBytes(file)));
    }
    receipt.put("librariesSha256", libraries);
    if (!preflight) {
      var spec = JSON.readTree(Files.readAllBytes(Path.of("benchmark-results/2026-12-25-session-search/fixture-spec.json")));
      if (!hash(bytes).equals(spec.get("inputSha256").asString())) throw new IllegalStateException("fixture pin mismatch");
      var status = new ProcessBuilder("git", "status", "--porcelain").start();
      if (status.getInputStream().readAllBytes().length != 0 || status.waitFor() != 0)
        throw new IllegalStateException("published source must be clean and frozen");
      var model = Path.of(System.getProperty("user.home"), ".modeljars", "cache", "sha256", "2e", MODEL_HASH, "model.gguf");
      if (!hash(Files.readAllBytes(model)).equals(MODEL_HASH)) throw new IllegalStateException("model pin mismatch");
      receipt.put("modelCoordinate", MODEL);
      receipt.put("modelSha256", MODEL_HASH);
    }
    Files.writeString(output.resolve("receipt.json"), JSON.writeValueAsString(receipt) + "\n");
    try (var real = preflight ? null : ModelJarsEmbedder.open(MODEL)) {
      var windowed = WindowedEmbedder.over(preflight ? toy() : real);
      var cached = new Cached(windowed);
      var manifest = new ArrayList<Map<String, Object>>();
      try (var rows = Files.newBufferedWriter(output.resolve("rankings.jsonl"))) {
        for (var corpus : fixture.get("corpora")) {
          if (System.nanoTime() > deadline) throw new IllegalStateException("two-hour budget exhausted");
          String cid = corpus.get("id").asString(), dataset = corpus.get("dataset").asString();
          try (var store = MemorySessionRepository.builder().documents(new InMemoryDocumentStore()).tenant("qualification").build()) {
            store.save(Session.builder().id(cid).build());
            var events = new ArrayList<Map<String, String>>();
            int sequence = 0;
            for (var event : corpus.get("events")) {
              String text = event.get("text").asString(), eid = event.get("id").asString();
              Message message = event.get("role").asString().equals("assistant") ? new AssistantMessage(text) : new UserMessage(text);
              store.appendEvent(SessionEvent.builder().id(eid).sessionId(cid).timestamp(Instant.EPOCH.plusSeconds(sequence++)).message(message).build());
              events.add(Map.of("id", eid, "source", event.get("source").asString(), "textSha256", hash(text.getBytes(StandardCharsets.UTF_8)), "role", event.get("role").asString()));
            }
            if (store.findEvents(cid, EventFilter.all()).size() != events.size()) throw new IllegalStateException("incomplete ingestion");
            var arms = new LinkedHashMap<String, SessionRepository>();
            arms.put("keyword", store);
            for (double floor : new double[] {0.0, 0.5}) arms.put("hybrid-" + floor,
                SemanticSearchSessionRepository.builder().delegate(store).embedder(cached).minSimilarity(floor).cacheSize(100000).build());
            var queries = new ArrayList<Object>();
            for (var q : corpus.get("queries")) {
              queries.add(JSON.convertValue(q, Map.class));
              for (var mode : EventQuery.MatchMode.values()) {
                var query = EventQuery.builder().keywords(strings(q.get("keywords"))).matchMode(mode).pageSize(10).page(0).build();
                List<String> keyword = null;
                for (var arm : arms.entrySet()) {
                  if (System.nanoTime() > deadline) throw new IllegalStateException("two-hour budget exhausted");
                  var found = arm.getValue().searchEvents(cid, query).stream().map(SessionEvent::getId).toList();
                  if (keyword == null) keyword = found;
                  else if (found.size() < keyword.size() || !found.subList(0, keyword.size()).equals(keyword))
                    throw new IllegalStateException("keyword prefix changed");
                  if (preflight) {
                    var expected = strings(q.get("expected").get(mode.name() + "/" + arm.getKey()));
                    if (!found.equals(expected)) throw new IllegalStateException("preflight ranking mismatch: " + mode + "/" + arm.getKey() + " " + found);
                  }
                  rows.write(JSON.writeValueAsString(Map.of("dataset", dataset, "corpus", cid, "query", q.get("id").asString(), "mode", mode.name(), "arm", arm.getKey(), "hits", found)));
                  rows.newLine(); rows.flush();
                }
              }
            }
            manifest.add(Map.of("dataset", dataset, "id", cid, "events", events, "queries", queries));
            System.out.println("completed " + cid + " events=" + events.size() + " queries=" + queries.size());
          }
        }
      }
      Files.writeString(output.resolve("manifest.json"), JSON.writeValueAsString(Map.of("pins", fixture.get("pins"), "corpora", manifest, "excluded", fixture.get("excluded"))) + "\n");
      receipt.put("completedUtc", Instant.now().toString());
      receipt.put("uniqueEmbeddedTexts", cached.cache.size());
      receipt.put("windowPolicy", windowed.stats().policy());
      receipt.put("splitTexts", windowed.stats().splitTexts());
      receipt.put("maxPieces", windowed.stats().maxPieces());
      receipt.put("status", "complete");
      Files.writeString(output.resolve("receipt.json"), JSON.writeValueAsString(receipt) + "\n");
    }
  }
}
