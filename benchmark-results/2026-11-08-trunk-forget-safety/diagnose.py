#!/usr/bin/env python3
"""E128 step 1: classify every match behind E127's `narrated` count. Diagnosis of existing data.

    python3 diagnose.py --gate     # the replay's counts must equal E127's committed files
    python3 diagnose.py            # gate, then the classification (writes nothing; print to file)

Inputs: raw/diagnosis/result-e127-replay-{delete,forget}.json and narrated-{delete,forget}.jsonl
(written by diagnose.sh), and E127's committed ../2026-11-08-removal-reaches-tier/raw/
result-trunks-{delete,forget}.json. Nothing here changes E127's verdict or re-scores it.
"""
import collections, json, os, random, re, sys

HERE = os.path.dirname(os.path.abspath(__file__))
DIAG = os.path.join(HERE, "raw", "diagnosis")
E127 = os.path.join(HERE, "..", "2026-11-08-removal-reaches-tier", "raw")
REMOVALS = ("delete", "forget")
SAMPLE_SEED = 20261108
SAMPLE_PER_CELL = 25


def load(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def strip_time(node):
    if isinstance(node, dict):
        return {k: strip_time(v) for k, v in node.items() if k != "compactMillisIndicative"}
    if isinstance(node, list):
        return [strip_time(v) for v in node]
    return node


def gate():
    ok = True
    for removal in REMOVALS:
        mine = strip_time(load(os.path.join(DIAG, f"result-e127-replay-{removal}.json")))
        theirs = strip_time(load(os.path.join(E127, f"result-trunks-{removal}.json")))
        if mine != theirs:
            ok = False
            print(f"GATE FAIL ({removal}): the replay differs from E127's committed counts")
            for ds in theirs["datasets"]:
                a = theirs["datasets"][ds]["options"]
                b = mine["datasets"].get(ds, {}).get("options", {})
                for k in a:
                    if a[k] != b.get(k):
                        print(f"  {ds} {k}: E127 {a[k]} replay {b.get(k)}")
        else:
            print(f"gate ok ({removal}): every count equals E127's result-trunks-{removal}.json")
    return ok


def key(entity):
    """ClaimTrunk.key: trimmed, lower-cased, spaces to hyphens."""
    return (entity or "").strip().lower().replace(" ", "-")


def readable(entity_key):
    return entity_key.replace("-", " ")


VALUE_ANNOTATION = re.compile(r" \[(current|until [^\]]*)\]$")


def property_lines(lines):
    """The narration's property lines as (line subject key, predicate, [values]).

    ClaimTrunk.narrate writes a header line, then one line per (subject, predicate):
    two spaces, the subject (readable form) only when it is not the anchor, the predicate, ': ',
    then each value followed by ' [current]' or ' [until ...]', joined by ', then '.
    """
    out = []
    for line in lines:
        if not line.startswith("  "):
            continue
        body = line[2:]
        head, sep, rest = body.partition(": ")
        if not sep:
            continue
        values = [VALUE_ANNOTATION.sub("", v) for v in rest.split(", then ")]
        out.append((head, values))
    return out


def classify(hit):
    """One match: why does the removed claim's object string occur in this trunk's text?

    Classes, checked in this order (the first that holds names the match):
      same-triple        a cited claim other than the removed one has the same subject, predicate
                         and object: the trunk states the removed fact (a duplicate record).
      same-subject-obj   a cited claim has the same subject and object under another predicate:
                         the trunk relates the removed claim's subject to its object (paraphrase).
      other-subject      the object is the object (whole value) of a cited claim about another
                         subject; that claim is closed (superseded/contradicted), so E127's
                         live-object exclusion did not apply.
      entity-name        the object string equals an entity the trunk names as a subject.
      substring          the object string occurs only inside a longer word or value.
    """
    removed = hit["removed"]
    rs, rp, ro = key(removed["subject"]), removed["predicate"], removed["object"]
    cited = [c for c in hit["cited"] if c["id"] != removed["id"]]
    if any(key(c["subject"]) == rs and c["predicate"] == rp and c["object"] == ro for c in cited):
        return "same-triple"
    if any(key(c["subject"]) == rs and c["object"] == ro for c in cited):
        return "same-subject-obj"
    if any(c["object"] == ro for c in cited):
        return "other-subject"
    if hit["objectIsCitedSubject"]:
        return "entity-name"
    return "substring"


def word_match(text, needle):
    return re.search(r"(?<![\w])" + re.escape(needle) + r"(?![\w])", text) is not None


def co_occurs(hit):
    """The user's strict candidate: subject and object in one property line of the narration,
    the line's subject being the explicit one or, when absent, the anchor; object as a whole value."""
    removed = hit["removed"]
    rs, ro = key(removed["subject"]), removed["object"]
    anchor = key(hit["anchor"])
    for head, values in property_lines(hit["lines"]):
        # head is "<readable subject> <predicate>" or "<predicate>"; predicates carry no spaces in
        # these datasets' claim exports, so the last token is the predicate.
        parts = head.rsplit(" ", 1)
        line_subject = key(parts[0]) if len(parts) == 2 else anchor
        if line_subject == rs and ro in values:
            return True
    return False


def asserts_triple(hit):
    """The stricter candidate the classification supports: a property line whose subject (explicit,
    else the anchor) is the removed claim's subject, whose predicate is its predicate, and which
    carries its object as a whole value. That is the only form in which ClaimTrunk.narrate states
    a (subject, predicate, object) fact."""
    removed = hit["removed"]
    rs, rp, ro = key(removed["subject"]), removed["predicate"], removed["object"]
    anchor = key(hit["anchor"])
    for head, values in property_lines(hit["lines"]):
        parts = head.rsplit(" ", 1)
        line_subject, predicate = (key(parts[0]), parts[1]) if len(parts) == 2 else (anchor, parts[0])
        if line_subject == rs and predicate == rp and ro in values:
            return True
    return False


def main():
    if not gate():
        sys.exit(1)
    if "--gate" in sys.argv:
        return
    print()
    print("# E128 diagnosis: what E127's `narrated` matches are")
    print()
    print("Generated by `diagnose.py` from `raw/diagnosis/` (a gated replay of E127's trunk stage).")
    print("Diagnosis of existing data: it re-scores nothing and changes no verdict of E127.")
    print()
    rng = random.Random(SAMPLE_SEED)
    sample_lines = []
    tsv_rows = []
    for removal in REMOVALS:
        hits = []
        with open(os.path.join(DIAG, f"narrated-{removal}.jsonl"), encoding="utf-8") as f:
            for line in f:
                hits.append(json.loads(line))
        cells = collections.defaultdict(list)
        for h in hits:
            cells[(h["dataset"], h["option"])].append(h)
        print(f"## {removal}")
        print()
        print("| dataset | option | narrated claims (E127) | matches | claim: any same-triple | claim: any same-subject-obj | claim: coincidental only | claim: subject+object on one line | claim: triple asserted |")
        print("|---|---|---:|---:|---:|---:|---:|---:|---:|")
        for (ds, opt), hs in sorted(cells.items()):
            per_claim = collections.defaultdict(set)
            strict = set()
            triple_set = set()
            for h in hs:
                claim_key = h["removed"]["id"] + "@" + h["segment"]
                per_claim[claim_key].add(classify(h))
                if co_occurs(h):
                    strict.add(claim_key)
                if asserts_triple(h):
                    triple_set.add(claim_key)
            for claim_key, classes in sorted(per_claim.items()):
                tsv_rows.append((removal, ds, opt, claim_key, ",".join(sorted(classes)),
                                 str(claim_key in strict).lower(), str(claim_key in triple_set).lower()))
            n = len(per_claim)
            triple = sum(1 for c in per_claim.values() if "same-triple" in c)
            sso = sum(1 for c in per_claim.values() if "same-subject-obj" in c and "same-triple" not in c)
            coincidental = n - triple - sso
            print(f"| {ds} | {opt} | {n} | {len(hs)} | {triple} | {sso} | {coincidental} | {len(strict)} | {len(triple_set)} |")
        print()
        print("Matches by class (every match, not per claim):")
        print()
        print("| dataset | option | same-triple | same-subject-obj | other-subject | entity-name | substring |")
        print("|---|---|---:|---:|---:|---:|---:|")
        for (ds, opt), hs in sorted(cells.items()):
            c = collections.Counter(classify(h) for h in hs)
            print(f"| {ds} | {opt} | {c['same-triple']} | {c['same-subject-obj']} | {c['other-subject']} | {c['entity-name']} | {c['substring']} |")
        print()
        for (ds, opt), hs in sorted(cells.items()):
            if opt not in ("retire", "rebuild-excluding-removed") or ds != "memoryagentbench-cr":
                continue
            for h in rng.sample(hs, min(SAMPLE_PER_CELL, len(hs))):
                sample_lines.append((removal, ds, opt, h))
    tsv = os.path.join(DIAG, "per-claim.tsv")
    with open(tsv, "w", encoding="utf-8") as f:
        f.write("removal\tdataset\toption\tremoved_claim@segment\tmatch_classes\tsubject_object_one_line\ttriple_asserted\n")
        for row in tsv_rows:
            f.write("\t".join(row) + "\n")
    print(f"Per removed claim: `raw/diagnosis/per-claim.tsv` ({len(tsv_rows)} rows).")
    print()
    print("## Hand-read sample")
    print()
    print(f"{SAMPLE_PER_CELL} matches per MemoryAgentBench cell of `retire` and `rebuild-excluding-removed`,")
    print(f"drawn with `random.Random({SAMPLE_SEED})`; the line of the trunk that matched is shown.")
    print()
    for removal, ds, opt, h in sample_lines:
        r = h["removed"]
        ro = r["object"]
        matched = [l for l in h["lines"] if l.startswith("  ")] or h["lines"]
        first = matched[0].strip() if matched else ""
        print(f"- {removal} / {opt}: removed `{r['subject']} | {r['predicate']} | {ro}` -> "
              f"class `{classify(h)}`, one-line `{co_occurs(h)}`, triple `{asserts_triple(h)}`; line: `{first[:160]}`")


if __name__ == "__main__":
    main()
