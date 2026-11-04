"""Regenerates S1's result table from the committed raw summaries (raw/s1-ccx33, raw/s1b-ccx33).

A model re-run under amendment A6 (raw/s1b-ccx33) replaces its failed raw/s1-ccx33 attempt; a
failure with no later summary is reported as failed.
Usage: python summarize.py  -> prints the Markdown table.
"""
import glob, json, os

HERE = os.path.dirname(os.path.abspath(__file__))
PREFIX = "modeljars_org.modeljars.huggingface_"
BAR_RECALL, BAR_PRECISION = 0.8, 0.9

def stem(path, suffix):
    return os.path.basename(path)[len(PREFIX):-len(suffix)]

results = {}  # file stem -> (run, summary or None, error or None); later runs replace earlier
for run in ("s1-ccx33", "s1b-ccx33"):
    for path in sorted(glob.glob(os.path.join(HERE, "raw", run, PREFIX + "*.error.txt"))):
        results[stem(path, ".error.txt")] = (run, None, open(path).read().strip())
    for path in sorted(glob.glob(os.path.join(HERE, "raw", run, PREFIX + "*.summary.json"))):
        results[stem(path, ".summary.json")] = (run, json.load(open(path)), None)

print("| model | run | recall | precision | facts | supported | chunks/h | meets bar |")
print("|---|---|---:|---:|---:|---:|---:|---|")
for key, (run, s, error) in sorted(results.items(), key=lambda kv: -(kv[1][1] or {}).get("recall", -1)):
    if s is None:
        print(f"| {key} | {run} | failed | | | | | {error[:80]} |")
        continue
    ok = s["recall"] >= BAR_RECALL and s["precision"] >= BAR_PRECISION
    print(f"| {s['model'].split(':')[-2]} | {run} | {s['recall']:.3f} | {s['precision']:.3f} | "
          f"{s['extracted']} | {s['supported']} | {s['chunksPerHour']:.1f} | {'yes' if ok else 'no'} |")
