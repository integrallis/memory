#!/usr/bin/env python3
"""Prints the C10 (#276) result tables from every result-*.json beside this file.

The README's result tables are this script's output, pasted unchanged. Usage: summarize.py
"""
import glob
import json
import os

HERE = os.path.dirname(os.path.abspath(__file__))
LEVELS = ("section", "arc", "global")
ORDER = {"main": 0, "fix": 1}


def runs():
    files = sorted(glob.glob(os.path.join(HERE, "result-*.json")),
                   key=lambda p: (ORDER.get(label(p), 9), label(p)))
    for path in files:
        with open(path, encoding="utf-8") as f:
            yield label(path), json.load(f)


def label(path):
    return os.path.basename(path)[len("result-"):-len(".json")]


def cell(count, of):
    return "n/a" if not of else f"{count}/{of} ({count / of:.4f})"


def main():
    print("| run | dataset | tier | unit | stale (any level) | section | arc | global |")
    print("|---|---|---|---|---|---|---|---|")
    extra = []
    for run, result in runs():
        for name, dataset in result["datasets"].items():
            for tier, c in dataset["cells"].items():
                for unit, u in c["units"].items():
                    levels = " | ".join(cell(u["stale_" + lv], u["scored"]) for lv in LEVELS)
                    print(f"| {run} | {name} | {tier} | {unit} | {cell(u['stale'], u['scored'])} | {levels} |")
                decisions = ", ".join(f"{k} {v}" for k, v in c["decisions"].items())
                extra.append((run, name, tier, c, decisions))
    print()
    print("| run | dataset | tier | written | decisions | condensed into a section | current summaries "
          "| of which derived from a superseded source | summariser calls | store vs exact parse |")
    print("|---|---|---|---|---|---|---|---|---|---|")
    for run, name, tier, c, decisions in extra:
        print(f"| {run} | {name} | {tier} | {c['written']} | {decisions} | "
              f"{c['sourcesCondensedIntoASection']} | {c['currentSummaries']} | "
              f"{c['currentSummariesDerivedFromASupersededSource']} | {c['summariserCalls']} | "
              f"{c['keysWhereStoreDisagreesWithExactParse']} |")
    print()
    print("| run | dataset | tier | question outcomes |")
    print("|---|---|---|---|")
    for run, name, tier, c, _ in extra:
        outcomes = ", ".join(f"{k} {v}" for k, v in c["questionCounts"].items())
        print(f"| {run} | {name} | {tier} | {outcomes} |")


if __name__ == "__main__":
    main()
