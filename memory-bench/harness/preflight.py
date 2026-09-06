"""Everything that must be true before a benchmark arm is allowed to cost hours.

Built after a campaign in which seven separate defects were each discovered by running a multi-hour
arm, and each would have been caught in minutes by an inspection. Roughly fifteen hours of box time
went to learning things a few printed lines would have said.

The failures had one shape: the expensive thing was run to find out what a cheap look would have
told us. So this runs the cheap looks, in order, and refuses to continue at the first one that
fails. It is not a substitute for judgement — stages 4 and 5 print raw output for a human to read,
because the two costliest misses (trunks splitting every chain, supersession inverted) were both
visible in one printed record and neither would have tripped an assertion written in advance.

    python preflight.py --require facts=true --arm trunk

Exit code 0 means the arm may run. Anything else means it may not.
"""

import argparse
import json
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone

import requests
import tiktoken
from datasets import load_dataset

DOC_EPOCH = datetime(2000, 1, 1, tzinfo=timezone.utc)
FAILURES = []


def check(name, ok, detail=""):
    mark = "PASS" if ok else "FAIL"
    print(f"  [{mark}] {name}" + (f"  — {detail}" if detail else ""))
    if not ok:
        FAILURES.append(name)
    return ok


def stage(n, title):
    print(f"\n--- {n}. {title} " + "-" * max(0, 66 - len(title)))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base-url", default="http://localhost:8080")
    ap.add_argument("--competency", default="Conflict_Resolution")
    ap.add_argument("--arm", default="trunk", choices=["chunks", "walk", "trunk"])
    ap.add_argument("--require", action="append", default=[], metavar="KEY=VALUE")
    ap.add_argument("--sample", type=int, default=0)
    # Must match the arm being gated. Preflight chunked at a fixed 1,000 while the harness gained
    # --chunk-size, which would have made every projection, every retrieved record printed in
    # stage 4 and the whole ordering check in stage 5 describe a configuration the arm does not
    # run. A gate that previews a different configuration is worse than no gate.
    ap.add_argument("--chunk-size", type=int, default=1000)
    ap.add_argument("--chunk-overlap", type=int, default=100)
    ap.add_argument("--questions", type=int, default=3)
    args = ap.parse_args()

    # ---------------------------------------------------------------- 1
    stage(1, "the server is the build this arm claims to measure")
    try:
        cfg = requests.get(f"{args.base_url}/api/v1/config", timeout=30)
    except Exception as exc:
        check("/config reachable", False, str(exc))
        return finish()
    if cfg.status_code == 404:
        check("/config exists", False, "build predates configuration reporting — deploy a current jar")
        return finish()
    cfg = cfg.json().get("data", {})
    print("       " + "  ".join(f"{k}={v}" for k, v in cfg.items() if v != ""))
    for req in args.require:
        key, _, want = req.partition("=")
        check(f"server reports {key}={want}", cfg.get(key) == want, f"actual {cfg.get(key)!r}")
    if FAILURES:
        return finish()

    # ---------------------------------------------------------------- 2
    stage(2, "the metric agrees with a human on answers we know are right")
    # Three hand-built cases. The point is not that the metric is 'good' — it is that we know what
    # it does before reading a number off it. F1 here scores "France." as zero against "France".
    cases = [("The spouse holds citizenship of France.", "France"),
             ("Rodez", "Rodez"),
             ("The answer is Oceania, from the sport's origin.", "Oceania")]
    for pred, gold in cases:
        sub = 1.0 if gold.lower() in pred.lower() else 0.0
        p, g = set(pred.strip().lower().split()), set(gold.strip().lower().split())
        common = p & g
        f1 = 0.0 if not common else 2 * (len(common)/len(p)) * (len(common)/len(g)) / (
            len(common)/len(p) + len(common)/len(g))
        print(f"       SubEM {sub:.0f}  F1 {f1:.3f}   gold={gold!r} pred={pred[:52]!r}")
    print("       ^ read these. A correct answer scoring F1 0.000 is the metric, not the system.")

    # ---------------------------------------------------------------- 3
    stage(3, "one sample ingests, and every stage is timed for extrapolation")
    sample = list(load_dataset("ai-hyz/MemoryAgentBench", split=args.competency))[args.sample]
    tok = tiktoken.encoding_for_model("gpt-4o-mini")
    ids = tok.encode(sample["context"])
    stride = max(1, args.chunk_size - args.chunk_overlap)
    chunks = [tok.decode(ids[i:i + args.chunk_size]) for i in range(0, len(ids), stride)]
    user = f"preflight_{args.arm}_{int(time.time())}"

    def store(item):
        position, chunk = item
        r = requests.post(f"{args.base_url}/api/v1/memories", timeout=1800, json={
            "text": chunk, "memoryType": "semantic", "userId": user, "namespace": "preflight",
            "occurredAt": (DOC_EPOCH + timedelta(seconds=position)).isoformat().replace("+00:00", "Z")})
        r.raise_for_status()

    t0 = time.time()
    with ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(store, enumerate(chunks)))
    ingest = time.time() - t0
    check(f"ingested {len(chunks)} chunks of {args.chunk_size} tokens", True,
          f"{ingest:.0f}s ({ingest/len(chunks):.1f}s/chunk)")

    build = 0.0
    if args.arm == "trunk":
        t0 = time.time()
        r = requests.post(f"{args.base_url}/api/v1/memories/trunks", timeout=1800,
                          json={"userId": user, "namespace": "preflight"})
        r.raise_for_status()
        build = time.time() - t0
        check(f"built {len(r.json().get('data', []) or [])} trunks", True, f"{build:.0f}s")

    # The largest sample in this split is ~40x this one. If that extrapolates past a timeout, the
    # arm will die hours in, exactly as arms B and C did.
    projected = (ingest + build) * 40
    check("projected cost of the largest sample is survivable",
          projected < 4 * 3600, f"~{projected/3600:.1f}h at 40x this sample")

    # ---------------------------------------------------------------- 4
    stage(4, "READ what retrieval returns — verbatim, for a human")
    mtype = {"trunk": "trunk", "walk": None, "chunks": None}[args.arm]
    for qi in range(args.questions):
        q = sample["questions"][qi]
        gold = sample["answers"][qi]
        gold = gold[0] if isinstance(gold, list) else gold
        payload = {"query": q, "userId": user, "namespace": "preflight", "limit": 3, "mode": "HYBRID"}
        if mtype:
            payload["memoryType"] = mtype
        hits = requests.post(f"{args.base_url}/api/v1/memories/search", json=payload,
                             timeout=600).json().get("data", []) or []
        present = any(gold.lower() in (h.get("text", "") or "").lower() for h in hits)
        print(f"\n       Q: {q[:88]}")
        print(f"       GOLD: {gold!r}   gold in top-3: {present}")
        for h in hits[:2]:
            for line in (h.get("text", "") or "").split("\n")[:5]:
                print(f"         | {line[:92]}")
            print("         |")
    print("       ^ READ THIS. Chains split across records, and supersessions pointing the wrong")
    print("         way, are both visible here and neither trips an assertion.")

    # ---------------------------------------------------------------- 5
    stage(5, "the store believes the LATER statement where the source corrects itself")
    # FactConsolidation numbers its statements; the higher number is the correction.
    hits = requests.post(f"{args.base_url}/api/v1/memories/search", timeout=600, json={
        "query": sample["questions"][0], "userId": user, "namespace": "preflight",
        "limit": 5, "mode": "HYBRID"}).json().get("data", []) or []
    narrated = [h for h in hits if "[until" in (h.get("text", "") or "")]
    if narrated:
        print("       a narrated supersession, check it against the source's numbering:")
        for line in (narrated[0].get("text", "") or "").split("\n")[:6]:
            if "[until" in line or "then" in line:
                print(f"         | {line[:96]}")
    else:
        print("       (no superseded claim surfaced in the top 5 — cannot verify ordering here)")

    return finish()


def finish():
    print()
    if FAILURES:
        print(f"PREFLIGHT FAILED: {len(FAILURES)} check(s) — {', '.join(FAILURES)}")
        print("Do not start the arm.")
        return 1
    print("PREFLIGHT PASSED the mechanical checks.")
    print("Stages 4 and 5 are for a human to read. If the retrieved records do not look like")
    print("what the arm claims to retrieve, stop — that judgement is not automatable and is")
    print("exactly what the two costliest misses of this campaign needed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
