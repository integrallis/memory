"""mem0 OSS calibration (#81): convert mem0's runner output into a retrieval log, and compare a run
of mem0's own harness with its committed artefact under the frozen tolerance.

  convert  <their results json> <out.jsonl>          one row per question, unit "memory"
  compare  <our results json> <their artefact json>  [--cutoff top_200] [--subset]
           exit 1 if the overall difference exceeds 1.96*sqrt2*SE at the artefact's own accuracy
"""
import argparse
import json
import sys

import external_memory as em


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("convert")
    c.add_argument("results")
    c.add_argument("out")
    m = sub.add_parser("compare")
    m.add_argument("ours")
    m.add_argument("theirs")
    m.add_argument("--cutoff", default="top_200")
    m.add_argument("--subset", action="store_true", help="compare on our question ids only (a pilot); never a calibration row")
    args = ap.parse_args()

    if args.cmd == "convert":
        run = json.load(open(args.results, encoding="utf-8"))
        seen, rows, empty = set(), [], 0
        for rec in run["evaluations"]:
            if rec["question_id"] in seen or not (rec.get("retrieval") or {}).get("search_results"):
                continue
            seen.add(rec["question_id"])
            row = em.row_from_mem0_record(rec)
            empty += not row["retrieval_results"]["ranked_items"]
            rows.append(row)
        with open(args.out, "w", encoding="utf-8") as f:
            for row in rows:
                f.write(json.dumps(row) + "\n")
        print(f"convert: {len(rows)} questions written to {args.out}; {empty} with no memories")
        return 0

    ours = json.load(open(args.ours, encoding="utf-8"))
    theirs = json.load(open(args.theirs, encoding="utf-8"))
    base = em.compare_runs(theirs, theirs, args.cutoff, 0.0)["ours"] / 100
    n = em.compare_runs(theirs, theirs, args.cutoff, 0.0)["n"]
    rep = em.compare_runs(ours, theirs, args.cutoff, em.calibration_tolerance(base, n), subset=args.subset)
    print(json.dumps(rep, indent=2))
    print(f"\n{'SUBSET (pilot, not a calibration row): ' if args.subset else ''}ours {rep['ours']:.2f} vs artefact "
          f"{rep['theirs']:.2f} on {rep['n']} questions, delta {rep['delta']:+.2f}, tolerance ±{rep['tolerance']:.2f} -> "
          + ("reproduced" if rep["within_tolerance"] else "NOT reproduced") + f"; verdict agreement {rep['agreement']:.2f}%")
    return 0 if rep["within_tolerance"] else 1


if __name__ == "__main__":
    sys.exit(main())
