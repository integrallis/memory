#!/usr/bin/env python3
"""#210 inventory: every EVIDENCE.md row from E86 to E120, with the /config snapshot of each raw
result it cites. Generated, never hand-edited: python3 inventory.py > inventory.md

E120 is this record's own row, the last one that existed when #210 ran. Rows added to EVIDENCE.md
afterwards (E121 on) are outside the question this inventory answered, so they are not listed and
the inventory regenerates to its committed bytes (#303).

A row's raw sources are (1) the benchmark-results/<dir> paths its text cites and (2) the result
files under memory-bench/harness/results/ and benchmark-results/2026-09-sota-campaign/raw/ whose
run_tag the row's text names verbatim. The snapshot of a result is config-before.json beside it, or
else the server_config / server_config_before / server_config_after block inside the file. A row
with no result carrying a snapshot is "unknown"; nothing is inferred.
"""
import collections, glob, json, os, re, subprocess, sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.realpath(os.path.join(HERE, "..", ".."))
EVIDENCE = os.path.join(REPO, "benchmark-results", "EVIDENCE.md")
TAG_ROOTS = [os.path.join(REPO, "memory-bench", "harness", "results"),
             os.path.join(REPO, "benchmark-results", "2026-09-sota-campaign", "raw")]
PR88 = "549271be82825f6741c2bc71bdad08a2e0182134"  # "Answer a store with the id that was written" (#64)
FIRST = 86
LAST = 120  # this record's own row; see the module docstring (#303)
# What a row without a snapshot is, read from the row's own text. Text only: no number belongs here.
NOTES = {
    "E86": "code finding (MemoryFilter.knownAt), no measurement",
    "E87": "code change (cardinality on the relation), no measurement",
    "E88": "in-process IndexRecallGate (runIndexRecall), not a server run; rank comparison only",
    "E89": "in-process IndexRecallGate (runIndexRecall), not a server run; rank comparison only",
    "E111": "in-process DatasetSweep on brute force (row text), not the vectors route",
    "E114": "MemPalace retrieval read through E112's reader; its comparator is E112",
    "E116": "re-judges E112's answers; inherits E112's status",
    "E119": "offline lifecycle harness, admission bypassed, no server",
    "E120": "this record: an offline replay, not a server run",
}


def rel(p):
    return os.path.relpath(p, REPO)


def evidence_rows():
    """(id, text) for table rows `| E<n> |` and log entries `- **<date>, E<n>:` with n >= FIRST."""
    lines = open(EVIDENCE, encoding="utf-8").read().splitlines()
    rows, current = [], None
    for line in lines:
        m = re.match(r"^\| (E\d+[a-z]?) \|", line)
        e = re.match(r"^- \*\*(\d{4}-\d{2}-\d{2}), (E\d+[a-z]?):", line)
        if m:
            current = None
            rows.append([m.group(1), line])
        elif e:
            current = [f"{e.group(2)} (log {e.group(1)})", line]
            rows.append(current)
        elif current is not None:
            if line.startswith("- **") or line.startswith("#"):
                current = None
            else:
                current[1] += "\n" + line
    return [(i, t) for i, t in rows if FIRST <= int(re.match(r"E(\d+)", i).group(1)) <= LAST]


def snapshot(path, data):
    side = os.path.join(os.path.dirname(path), "config-before.json")
    if os.path.exists(side):
        return json.load(open(side, encoding="utf-8")).get("data") or {}, rel(side)
    for key in ("server_config", "server_config_before", "server_config_after"):
        if isinstance(data.get(key), dict) and data[key]:
            return data[key], f"{rel(path)}#{key}"
    return None, None


def result_files(root):
    out = []
    for f in sorted(glob.glob(os.path.join(root, "**", "*.json"), recursive=True)):
        b = os.path.basename(f)
        if b.startswith(("config-", "replicates", "summary", "partial_")) or os.path.getsize(f) > 300e6:
            continue
        try:
            d = json.load(open(f, encoding="utf-8"))
        except Exception:  # noqa: BLE001 - not a result file
            continue
        if not isinstance(d, dict) or not ("rows" in d or "individual_results" in d or "overall" in d):
            continue
        out.append((f, d))
    return out


def deployed(path):
    side = os.path.join(os.path.dirname(path), "deployed.txt")
    if not os.path.exists(side):
        return None, None
    text = open(side, encoding="utf-8").read()
    m = re.search(r"commit=([0-9a-f]{7,40})", text) or re.search(r"main ([0-9a-f]{7,40})", text)
    if not m:
        return None, None
    commit = m.group(1)
    has = subprocess.run(["git", "-C", REPO, "merge-base", "--is-ancestor", PR88, commit],
                         capture_output=True).returncode
    return commit, {0: "yes", 1: "no"}.get(has, "unknown")


def unit_of(d):
    cfg = d.get("config") or {}
    comp = d.get("competency") or ""
    if comp.startswith("LongMemEval"):
        return f"{cfg.get('index_unit') or 'turn'} ({cfg.get('index_roles') or 'user'} turns)"
    if comp.startswith("LoCoMo"):
        return "turn (both speakers)"
    if "chunk_size" in cfg:
        return f"{cfg.get('chunker') or 'harness'} chunks of {cfg['chunk_size']}"
    return "not recorded"


def describe(path, d):
    cfg, src = snapshot(path, d)
    commit, has88 = deployed(path)
    info = {"file": rel(path), "snapshot": src, "competency": d.get("competency") or "not recorded",
            "dataset": (d.get("dataset") or {}).get("file") if isinstance(d.get("dataset"), dict) else d.get("dataset"),
            "unit": unit_of(d), "run_tag": d.get("run_tag") or (d.get("config") or {}).get("run_tag"),
            "commit": commit, "has_pr88": has88}
    if cfg:
        adm = cfg.get("admission") or ""
        m = re.search(r"semanticDedup=(true|false)(?:@([0-9.]+))?", adm)
        info.update(index=cfg.get("index"), semantic_dedup=(m.group(1) if m else "not recorded"),
                    threshold=(m.group(2) if m and m.group(2) else "—"), embedder=cfg.get("embedder"),
                    facts=cfg.get("facts"), consolidation=cfg.get("consolidation"), retrieval=cfg.get("retrieval"))
    return info


def main():
    rows = evidence_rows()
    tagged = collections.defaultdict(list)
    for root in TAG_ROOTS:
        for f, d in result_files(root):
            tag = d.get("run_tag") or (d.get("config") or {}).get("run_tag")
            if tag and "-" in tag:
                tagged[tag].append((f, d))
    out = ["<!-- GENERATED by inventory.py. Do not edit by hand. -->", "",
           "# Inventory: EVIDENCE rows from E86 onward and their /config snapshots", "",
           "One line per row and configuration. `results` counts result files with that configuration; "
           "`#88` says whether the deployed jar's commit contains PR #88 (store answers with the written id). "
           "Rows citing no result file with a snapshot are `unknown`.", "",
           "| row | results | index | semantic dedup | threshold | embedder | facts | consolidation | dataset / competency | unit | jar commit | #88 | first source |",
           "|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    affected = []
    for rid, text in rows:
        files = []
        for d_ in sorted(set(re.findall(r"benchmark-results/(\d{4}-\d{2}-[A-Za-z0-9._-]+)", text))):
            base = os.path.join(REPO, "benchmark-results", d_.rstrip("/."))
            if os.path.isdir(base):
                files += result_files(base)
        for tag, items in tagged.items():
            if re.search(r"(?<![\w-])" + re.escape(tag) + r"(?![\w-])", text):
                files += items
        seen, groups = set(), collections.OrderedDict()
        for f, d in files:
            if f in seen:
                continue
            seen.add(f)
            info = describe(f, d)
            if not info.get("index"):
                continue
            key = (info["index"], info["semantic_dedup"], info["threshold"], info["embedder"], info["facts"],
                   info["consolidation"], f"{info['dataset'] or ''} {info['competency']}".strip(), info["unit"],
                   info["commit"] or "not recorded", info["has_pr88"] or "not recorded")
            groups.setdefault(key, []).append(info)
        if not groups:
            why = NOTES.get(rid.split()[0], "unknown: no result file the row names carries a /config snapshot")
            out.append(f"| {rid} | 0 | {why} | | | | | | | | | | |")
            continue
        for key, infos in groups.items():
            out.append(f"| {rid} | {len(infos)} | " + " | ".join(str(k) for k in key) + f" | `{infos[0]['snapshot']}` |")
            if key[0] == "VectorCollectionIndex" and key[1] == "true":
                affected.append((rid, key, len(infos)))
    out += ["", f"Rows with at least one result on `VectorCollectionIndex` with semantic dedup on: "
            f"{', '.join(sorted({a[0] for a in affected}, key=lambda r: int(re.match(r'E(\d+)', r).group(1))))}."]
    # The 2026-09 campaign's log entries name arms, not files. Every result file under its roots is
    # tabulated by configuration, so a reader can see what the campaign ran on without a row being
    # credited with a file it does not name.
    camp = collections.Counter()
    for root in TAG_ROOTS:
        for f, d in result_files(root):
            info = describe(f, d)
            camp[(rel(root), info.get("index") or "no snapshot", info.get("semantic_dedup") or "—",
                  info.get("threshold") or "—", info.get("facts") or "—", info.get("consolidation") or "—",
                  info["competency"])] += 1
    out += ["", "## Result files under the 2026-09 campaign roots, by configuration", "",
            "The log entries E90 to E109 describe arms of this campaign without naming a result file, "
            "so they stay `unknown` above. This is what every result file under the campaign's roots "
            "reports.", "",
            "| root | index | semantic dedup | threshold | facts | consolidation | competency | files |",
            "|---|---|---|---|---|---|---|---|"]
    for key, n in sorted(camp.items()):
        out.append("| " + " | ".join(f"`{k}`" if i == 0 else str(k) for i, k in enumerate(key)) + f" | {n} |")
    print("\n".join(out))
    json.dump([{"row": a[0], "config": list(a[1]), "results": a[2]} for a in affected],
              open(os.path.join(HERE, "inventory.json"), "w", encoding="utf-8"), indent=1)
    return 0


if __name__ == "__main__":
    sys.exit(main())
