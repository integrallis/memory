"""Draws the #447 evaluation items from the pinned DialogSum and SAMSum test splits (PROTOCOL.md).

Usage: python -I select_items.py <samsum-test.csv> <dialogsum-test.csv> <n-per-dataset> <out.jsonl>

Each input's SHA-256 must match the pinned one. Dialogues are drawn without replacement with
random.Random(447); DialogSum's three references per dialogue are kept together. Every item also
carries another item's first reference (the next item in draw order, within its dataset) as the
shuffled negative control. Only keys, hashes and the draw are committed; the dialogues are not.
"""

import csv
import hashlib
import json
import random
import sys

PINNED = {
    "samsum": "0c1da58c77766d5eefaf89ee6c48133481df0730d706bcf826d01efd274d5e13",
    "dialogsum": "e76d1299c28cb1b21def1c9b2b2caee9ee385609d06b9f1dd800634db39c45a4",
}
SEED = 447


def lines_of(dialogue):
    return [l.strip() for l in dialogue.replace("\r\n", "\n").split("\n") if l.strip()]


def load(name, path):
    digest = hashlib.sha256(open(path, "rb").read()).hexdigest()
    if digest != PINNED[name]:
        sys.exit(f"{path}: sha256 {digest} is not the pinned {PINNED[name]}")
    rows = list(csv.DictReader(open(path, encoding="utf-8", newline="")))
    dialogues = {}
    for row in rows:
        key = row["id"].rsplit("_", 1)[0] if name == "dialogsum" else row["id"]
        entry = dialogues.setdefault(key, {"dialogue": row["dialogue"], "references": []})
        assert entry["dialogue"] == row["dialogue"], key
        entry["references"].append((row["id"], row["summary"]))
    out = []
    for key in sorted(dialogues):
        refs = [s for _, s in sorted(dialogues[key]["references"])]
        lines = lines_of(dialogues[key]["dialogue"])
        if lines and all(r.strip() for r in refs):
            out.append({"key": f"{name}:{key}", "dataset": name, "lines": lines, "references": refs})
    return out


def main(samsum, dialogsum, n, out_path):
    n = int(n)
    rng = random.Random(SEED)
    items = []
    for name, path in (("samsum", samsum), ("dialogsum", dialogsum)):
        pool = load(name, path)
        drawn = rng.sample(pool, n)
        for i, item in enumerate(drawn):
            item["reference"] = item["references"][0]
            item["shuffled_reference"] = drawn[(i + 1) % n]["references"][0]
        items.extend(drawn)
    with open(out_path, "w", encoding="utf-8") as out:
        for item in items:
            out.write(json.dumps(item, ensure_ascii=False) + "\n")


if __name__ == "__main__":
    if len(sys.argv) != 5:
        sys.exit(__doc__)
    main(*sys.argv[1:])
