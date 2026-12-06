#!/usr/bin/env python3
"""#330/#339: tables and the frozen decision from raw/<arm>/<cell>/{run.json,ops.csv,rankings.tsv}.

Every number in the README's result section is printed here; nothing is typed. A cell with no
run.json (timed out or not run) is reported as "no data" and fails any rule that needs it."""
import csv
import json
import pathlib

HERE = pathlib.Path(__file__).resolve().parent
RAW = HERE / "raw"
ARMS = ["pre-379", "post-379", "pre-516", "post-516", "main"]
CELLS = [
    ("longmemeval-s", 1000, "write"),
    ("longmemeval-s", 1000, "recall"),
    ("longmemeval-s", 10000, "write"),
    ("longmemeval-s", 10000, "recall"),
    ("hotpotqa", 1000, "write"),
    ("hotpotqa", 1000, "recall"),
    ("hotpotqa", 9500, "write"),
    ("hotpotqa", 9500, "recall"),
]


def cell_dir(cell):
    return "-".join(str(part) for part in cell)


def load(arm, cell):
    base = RAW / arm / cell_dir(cell)
    if not (base / "run.json").is_file():
        return None
    run = json.loads((base / "run.json").read_text())
    with (base / "ops.csv").open() as f:
        run["_ops"] = [row for row in csv.DictReader(f) if row["kind"] in ("write", "recall")]
    run["_rankings"] = (base / "rankings.tsv").read_text().splitlines()
    return run


def machine(arm):
    fields = {}
    path = RAW / arm / "machine.txt"
    if path.is_file():
        for line in path.read_text().splitlines():
            key, _, value = line.partition(" ")
            fields.setdefault(key, value)
    return fields


def differing(a, b):
    if a is None or b is None:
        return None
    ra, rb = a["_rankings"], b["_rankings"]
    return sum(1 for x, y in zip(ra, rb) if x != y) + abs(len(ra) - len(rb))


def per(total, count):
    return total / count if count else 0.0


def mb(n):
    return f"{n / 1e6:,.2f}"


def fmt_bytes(n):
    return f"{n:,.0f}"


data = {arm: {cell: load(arm, cell) for cell in CELLS} for arm in ARMS}
nodata = "no data"

print("Arms (from raw/<arm>/machine.txt):")
print()
print("| arm | commit | vectors | harness sha256 | worktree changes outside the harness |")
print("|---|---|---|---|---|")
for arm in ARMS:
    m = machine(arm)
    vectors = next((v for k, v in m.items() if k == "vectorsVersion"), "?").lstrip("= ")
    print(f"| {arm} | {m.get('commit', '?')[:8]} | {vectors} | {m.get('harness', '?')[:12]} | "
          f"{m.get('dirty-outside-harness', '?')} |")
print()

print("#330: record text in the collection directory, size, and ranking parity (pre-379 against post-379):")
print()
print("| cell | text found pre-379 | post-379 | pre-516 | post-516 | main | fixture MB pre-379 | fixture MB post-379 | "
      "settled MB pre-379 | settled MB post-379 | recall rankings | differing |")
print("|---|---|---|---|---|---|---:|---:|---:|---:|---:|---:|")
for cell in CELLS:
    pre, post = data["pre-379"][cell], data["post-379"][cell]
    scans = []
    for arm in ARMS:
        r = data[arm][cell]
        scans.append(nodata if r is None else f"{r['textScanFound']}/{r['textScanSampled']}")
    sizes = []
    for key in ("fixtureBytes", "settledBytes"):
        for r in (pre, post):
            sizes.append(nodata if r is None else mb(r[key]))
    d = differing(pre, post)
    print(f"| {cell_dir(cell)} | " + " | ".join(scans) + " | "
          + f"{sizes[0]} | {sizes[1]} | {sizes[2]} | {sizes[3]} | "
          + f"{nodata if pre is None else len(pre['_rankings'])} | {nodata if d is None else d} |")
print()

print("#339: what a write adds to the collection directory, and ranking parity (pre-516, post-516, main):")
print()
print("| cell | writes | generations per write pre-516 | post-516 | main | bytes grown per write pre-516 | post-516 | main | "
      "settled MB pre-516 | post-516 | main | differing pre-516 vs post-516 | pre-516 vs main |")
print("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
for cell in CELLS:
    rows = [data[arm][cell] for arm in ("pre-516", "post-516", "main")]
    writes = next((r["writes"] for r in rows if r is not None), nodata)
    gens = [nodata if r is None else f"{per(r['generationsCreatedByWrites'], r['writes']):.3f}" for r in rows]
    grown = [nodata if r is None else fmt_bytes(per(r["bytesGrownByWrites"], r["writes"])) for r in rows]
    settled = [nodata if r is None else mb(r["settledBytes"]) for r in rows]
    d1, d2 = differing(rows[0], rows[1]), differing(rows[0], rows[2])
    print(f"| {cell_dir(cell)} | {writes} | " + " | ".join(gens) + " | " + " | ".join(grown) + " | "
          + " | ".join(settled) + f" | {nodata if d1 is None else d1} | {nodata if d2 is None else d2} |")
print()

print("Rankings sha256 per cell (first 12 hex; equal prefixes in a row mean byte-identical rankings.tsv):")
print()
print("| cell | " + " | ".join(ARMS) + " |")
print("|---|" + "---|" * len(ARMS))
for cell in CELLS:
    cols = [nodata if data[a][cell] is None else data[a][cell]["rankingsSha256"][:12] for a in ARMS]
    print(f"| {cell_dir(cell)} | " + " | ".join(cols) + " |")
print()


def all_cells(pred):
    return all(pred(cell) for cell in CELLS)


present = lambda arm, cell: data[arm][cell] is not None
sensitive = all_cells(lambda c: present("pre-379", c) and data["pre-379"][c]["textScanFound"] > 0)
gone = all_cells(lambda c: all(present(a, c) and data[a][c]["textScanFound"] == 0
                               for a in ("post-379", "pre-516", "post-516", "main")))
parity330 = all_cells(lambda c: differing(data["pre-379"][c], data["post-379"][c]) == 0)
print("#330 decision rule:")
print(f"- scan sensitivity (pre-379 finds text in every cell): {'PASS' if sensitive else 'FAIL'}")
print(f"- text gone (0 found in post-379, pre-516, post-516 and main, every cell): {'PASS' if gone else 'FAIL'}")
print(f"- ranking parity pre-379 vs post-379, every cell: {'PASS' if parity330 else 'FAIL'}")
print()

parity339 = all_cells(lambda c: differing(data["pre-516"][c], data["post-516"][c]) == 0
                      and differing(data["pre-516"][c], data["main"][c]) == 0)


def cheaper(arm, cell):
    a, b = data[arm][cell], data["pre-516"][cell]
    return a is not None and b is not None and \
        per(a["bytesGrownByWrites"], a["writes"]) < per(b["bytesGrownByWrites"], b["writes"])


writes339 = all_cells(lambda c: cheaper("post-516", c) and cheaper("main", c))
print("#339 decision rule:")
print(f"- ranking parity pre-516 vs post-516 vs main, every cell: {'PASS' if parity339 else 'FAIL'}")
print(f"- bytes grown per write lower than pre-516 in post-516 and main, every cell: {'PASS' if writes339 else 'FAIL'}")
