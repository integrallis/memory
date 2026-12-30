import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.consolidation.PredicateConsolidation;
import com.integrallis.memory.facade.Memory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Measurement instrumentation: production preview, no inference or product timing. */
public final class DomainProbe {
  private DomainProbe() {}

  public static void main(String[] args) throws Exception {
    var mapper = new ObjectMapper();
    var input = mapper.readTree(Files.readString(Path.of(args[0])));
    var output = new ArrayList<Map<String, Object>>();
    var now = Instant.parse("2026-12-30T00:00:00Z");
    var embedder = new Embedder() {
      public int dimension() { return 1; }
      public float[] embed(String text) { throw new AssertionError("preview must not embed"); }
    };
    for (var cohort : input) {
      var scope = MemoryScope.of("domain-screen", "owner");
      var principal = Principal.user("owner", "domain-screen");
      var journal = new ArrayList<AdmissionJournal.Entry>();
      try (var memory = Memory.builder().embedder(embedder)
          .clock(Clock.fixed(now, ZoneOffset.UTC)).build()) {
        memory.engine().admissionJournal(AdmissionJournal.inMemory(journal));
        var ids = new ArrayList<String>();
        for (var claim : cohort.path("claims")) {
          var id = claim.path("id").asText();
          ids.add(id);
          var metadata = Map.of("subject", claim.path("subject").asText(),
              "predicate", claim.path("predicate").asText(), "object", claim.path("object").asText());
          memory.engine().remember(MemoryRecord.create(id, scope, "semantic",
              metadata.get("subject") + " " + metadata.get("predicate") + " " + metadata.get("object"),
              metadata, now), new float[] {1});
        }
        var before = ids.stream().map(id -> memory.engine().get(scope, id).orElseThrow()).toList();
        var beforeJournal = List.copyOf(journal);
        var off = memory.previewPredicateConsolidation(principal, scope);
        if (!off.isEmpty()) throw new AssertionError("installed-none control proposed a merge");
        var plans = new ArrayList<Map<String, Object>>();
        for (int step = 0; step <= 20; step++) {
          var threshold = step / 20.0;
          var plan = memory.previewPredicateConsolidationByDomainAgreement(principal, scope, threshold);
          var row = new LinkedHashMap<String, Object>();
          row.put("threshold", threshold);
          row.put("planId", plan.id());
          row.put("fingerprint", plan.fingerprint());
          row.put("components", plan.merges().stream().map(m -> m.members().stream()
              .map(member -> member.predicate()).sorted().toList()).toList());
          row.put("merges", plan.merges());
          row.put("moves", plan.moves());
          row.put("newlyFiring", plan.newlyFiring());
          row.put("stoppedFiring", plan.stoppedFiring());
          row.put("totals", plan.totals());
          plans.add(row);
          var after = ids.stream().map(id -> memory.engine().get(scope, id).orElseThrow()).toList();
          if (!before.equals(after) || !beforeJournal.equals(journal))
            throw new AssertionError("dry-run modified records or journal");
        }
        output.add(Map.of("name", cohort.path("name").asText(), "recordCount", before.size(),
            "domains", PredicateConsolidation.objectDomains(before), "offEmpty", off.isEmpty(),
            "stateUnchanged", true, "journalEntries", journal.size(), "plans", plans));
      }
    }
    Files.writeString(Path.of(args[1]), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(output) + "\n");
  }
}
