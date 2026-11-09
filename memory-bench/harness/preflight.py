"""Everything that must be true before a benchmark arm is allowed to cost hours.

Built after a campaign in which seven separate defects were each discovered by running a multi-hour
arm, and each would have been caught in minutes by an inspection. Roughly fifteen hours of box time
went to learning things a few printed lines would have said.

The failures had one shape: the expensive thing was run to find out what a cheap look would have
told us. So this runs the cheap looks, in order, and refuses to continue at the first one that
fails. It is not a substitute for judgement — stages 4 and 5 print raw output for a human to read,
because the two costliest misses (trunks splitting every chain, supersession inverted) were both
visible in one printed record and neither would have tripped an assertion written in advance.

    python preflight.py --require facts=true --arm trunk --model gpt-4o-mini-2024-07-18

Model ids are dated snapshots (model_ids.py): the reader given here is probed once and the server's
extractor is read back after the sample is stored, so a run under an alias, a misspelled snapshot or
a vendor that serves something other than what was pinned is a refusal here and not a number later.

Exit code 0 means the arm may run. Anything else means it may not.
"""

import argparse
import json
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone

import requests
import server_auth
import tiktoken
from datasets import load_dataset

import model_ids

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
    ap.add_argument("--dataset-revision", default=None,
                    help="HF commit sha of ai-hyz/MemoryAgentBench; defaults to the harness's pin (#77)")
    # The reader the arm will run, so the gate can ask the vendor for it once and read back the
    # id it serves. Must match the arm's --model; both refuse an alias (model_ids.py), and both
    # resolve an unset reader to the local model or refuse (#255).
    ap.add_argument("--model", default=None, type=model_ids.option("--model"),
                    help="the arm's reader: local:<id>, or hosted by opt-in as openai:<dated snapshot>")
    ap.add_argument("--sample", type=int, default=0)
    # Must match the arm being gated. Preflight chunked at a fixed 1,000 while the harness gained
    # --chunk-size, which would have made every projection, every retrieved record printed in
    # stage 4 and the whole ordering check in stage 5 describe a configuration the arm does not
    # run. A gate that previews a different configuration is worse than no gate.
    ap.add_argument("--chunk-size", type=int, default=1000)
    ap.add_argument("--chunk-overlap", type=int, default=100)
    ap.add_argument("--questions", type=int, default=3)
    args = ap.parse_args()
    model_ids.resolve_args(args, model="--model")

    # ---------------------------------------------------------------- 1
    stage(1, "the server is the build this arm claims to measure")
    try:
        cfg = requests.get(f"{args.base_url}/api/v1/config", headers=server_auth.headers(), timeout=30)
    except Exception as exc:
        check("/config reachable", False, str(exc))
        return finish()
    if cfg.status_code == 404:
        check("/config exists", False, "build predates configuration reporting — deploy a current jar")
        return finish()
    if cfg.status_code == 401:
        check("/config accepts the harness's API token (#187)", False,
              f"401; memory-server auth was {server_auth.source()}")
        return finish()
    cfg = cfg.json().get("data", {})
    print("       " + "  ".join(f"{k}={v}" for k, v in cfg.items() if v != ""))
    for req in args.require:
        key, _, want = req.partition("=")
        check(f"server reports {key}={want}", cfg.get(key) == want, f"actual {cfg.get(key)!r}")
    # Every hosted stage that is on must name a dated snapshot. The server refuses to start on an
    # alias since 2026-10-31, so against a current build this cannot fail; against an older jar it
    # is exactly the check that says "this build measures under an alias" before the arm spends
    # anything. E110: the campaign's frozen build moved three points in seven weeks under one.
    # Local stages (#201: the default, route modeljars/...) are pinned by marker coordinate, which
    # has no alias to move, so the rule applies to hosted ones.
    for flag, key in (("facts", "factsModel"), ("rerank", "rerankModel"),
                      ("summarizer", "summarizerModel")):
        if cfg.get(flag) == "true" and not str(cfg.get(f"{flag}Route", "")).startswith("modeljars"):
            check(f"{key} is a dated snapshot", model_ids.is_dated(cfg.get(key)),
                  f"actual {cfg.get(key)!r}")
            check(f"{key}Resolved is reported", f"{key}Resolved" in cfg,
                  "" if f"{key}Resolved" in cfg
                  else "build predates response-model reporting — deploy a current jar")
    if FAILURES:
        return finish()

    # ---------------------------------------------------------------- 1b
    stage("1b", "the reader is the pinned snapshot, and the vendor serves it under that name")
    # One completion, one token: the cheapest possible proof that the id exists for this key and
    # that the vendor's response names the same snapshot that was asked for. The arm records the
    # response-named id on every call (reader_models_resolved); this is the same check, once,
    # before anything is spent.
    try:
        client = model_ids.client(args.model, timeout=60, max_retries=0)
        if model_ids.is_reasoning(args.model):
            probe = client.chat.completions.create(
                model=args.model, messages=[{"role": "user", "content": "Say OK."}],
                max_completion_tokens=16)
        else:
            probe = client.chat.completions.create(
                model=args.model, messages=[{"role": "user", "content": "Say OK."}],
                temperature=0.0, max_tokens=1)
        served = getattr(probe, "model", None) or "(unreported)"
        check(f"reader {args.model} is served under that name", model_ids.served_as_asked(args.model, served),
              f"response.model={served!r}")
    except Exception as exc:
        check(f"reader {args.model} answers", False, str(exc)[:160])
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
    from run_memory_bench import DATASET, pinned_revision  # the harness's own pin, one definition
    from run_memory_bench import DATASET_REVISION
    revision = pinned_revision(args.dataset_revision or DATASET_REVISION)
    sample = list(load_dataset(DATASET, split=args.competency, revision=revision))[args.sample]
    check("dataset revision pinned", True, f"{DATASET} @ {revision}")
    tok = tiktoken.encoding_for_model("gpt-4o-mini")
    ids = tok.encode(sample["context"])
    stride = max(1, args.chunk_size - args.chunk_overlap)
    chunks = [tok.decode(ids[i:i + args.chunk_size]) for i in range(0, len(ids), stride)]
    user = f"preflight_{args.arm}_{int(time.time())}"

    def store(item):
        position, chunk = item
        r = requests.post(f"{args.base_url}/api/v1/memories", headers=server_auth.headers(), timeout=1800, json={
            "text": chunk, "memoryType": "semantic", "authority": "IMPORT", "userId": user, "namespace": "preflight",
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
        r = requests.post(f"{args.base_url}/api/v1/memories/trunks", headers=server_auth.headers(), timeout=1800,
                          json={"userId": user, "namespace": "preflight"})
        r.raise_for_status()
        build = time.time() - t0
        check(f"built {len(r.json().get('data', []) or [])} trunks", True, f"{build:.0f}s")

    # The largest sample in this split is ~40x this one. If that extrapolates past a timeout, the
    # arm will die hours in, exactly as arms B and C did.
    projected = (ingest + build) * 40
    check("projected cost of the largest sample is survivable",
          projected < 4 * 3600, f"~{projected/3600:.1f}h at 40x this sample")

    # Now that the server has made real calls, read back what the vendor served it. Before the
    # sample was stored these fields were empty by construction; after it they are the effect, not
    # the declaration. A facts arm whose extractor failed every call -- a misspelled snapshot id,
    # a revoked key -- stored every chunk whole and would run for hours reporting facts=true.
    cfg = requests.get(f"{args.base_url}/api/v1/config", headers=server_auth.headers(), timeout=30).json().get("data", {})
    if cfg.get("facts") == "true":
        check("extractor made calls that succeeded", cfg.get("factsCallFailures") == "0",
              f"factsCallFailures={cfg.get('factsCallFailures')!r}")
        # A local extractor (#201) has no vendor response to disagree with its pin: what answered
        # is the coordinate it was opened by, and no mismatch is counted.
        local = str(cfg.get("factsRoute", "")).startswith("modeljars")
        check(f"extractor responses named the pinned {cfg.get('factsModel')}",
              cfg.get("factsModelResolved") == cfg.get("factsModel")
              and (local or cfg.get("factsResponseMismatches") == "0"),
              f"factsModelResolved={cfg.get('factsModelResolved')!r} "
              f"mismatches={cfg.get('factsResponseMismatches')!r}")
    for req in args.require:
        key, _, want = req.partition("=")
        if key.endswith("Resolved"):
            check(f"server reports {key}={want} after ingest", cfg.get(key) == want,
                  f"actual {cfg.get(key)!r}")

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
                             headers=server_auth.headers(), timeout=600).json().get("data", []) or []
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
    hits = requests.post(f"{args.base_url}/api/v1/memories/search", headers=server_auth.headers(), timeout=600, json={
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
