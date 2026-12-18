#!/usr/bin/env python3
"""Generate #21's summary and documentation from validated raw observations."""
import json
import pathlib
import re
import statistics

from capture_tokens import MODEL_SHA256

HERE = pathlib.Path(__file__).resolve().parent
SIZES = (100, 1000, 10000)
BEGIN = "<!-- BEGIN GENERATED projection-cost -->"
END = "<!-- END GENERATED projection-cost -->"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def by_size(rows, key):
    require(len(rows) == len(SIZES), "missing or duplicated sizes")
    require(sorted(row[key] for row in rows) == list(SIZES), "unexpected sizes")
    return {row[key]: row for row in rows}


def derive(tokens, runs):
    require(len(runs) == 2, "exactly two fresh-JVM render replicates required")
    tokens = by_size(tokens, "entries")
    runs = [by_size(run, "size") for run in runs]
    require(len({t["tokenizer"] for t in tokens.values()}) == 1, "mixed tokenizers")
    require(len({t["tokenizerRoute"] for t in tokens.values()}) == 1, "mixed tokenizer routes")
    rows = []
    for size in SIZES:
        token = tokens[size]
        require(token["artifactSha256"] == MODEL_SHA256, "wrong tokenizer artifact")
        require(token["maxHeapBytes"] == 4 * 1024**3, "wrong tokenizer maximum heap")
        require(re.fullmatch(r"[0-9a-f]{64}", token["sha256"]), "invalid index hash")
        for field in ("lines", "bytes", "tokens", "tokensFirst200Lines"):
            require(type(token[field]) is int and token[field] > 0, "invalid " + field)
        require(token["tokens"] == token["oracleTokens"], "full-index oracle disagreement")
        require(token["tokensFirst200Lines"] == token["oracleTokensFirst200Lines"],
                "200-line oracle disagreement")
        row = dict(entries=size, lines=token["lines"], bytes=token["bytes"],
                   tokens=token["tokens"], tokensFirst200Lines=token["tokensFirst200Lines"],
                   exceedsLineCeiling=token["lines"] > 200,
                   exceedsByteCeiling=token["bytes"] > 25000)
        for phase in ("cold", "warm", "tree"):
            row[phase + "MedianNanos"] = []
        for run in runs:
            render = run[size]
            for key in ("inputSha256", "treeSha256"):
                require(re.fullmatch(r"[0-9a-f]{64}", render[key]), "invalid " + key)
                require(render[key] == runs[0][size][key], "replicate mismatch: " + key)
            require(render["memoryMdSha256"] == token["sha256"], "different rendered index")
            require(render["memoryMdBytes"] == token["bytes"], "different byte count")
            require(render["memoryMdLines"] == token["lines"], "different line count")
            # Five navigation/journal files plus the path-bound local render-state file.
            require(render["records"] == size and render["files"] == size + 6,
                    "incomplete projection")
            require(render["warmups"] == 2, "wrong warmup count")
            require(render["maxHeapBytes"] == 4 * 1024**3, "wrong maximum heap")
            for phase in ("cold", "warm", "tree"):
                values = render[phase + "Nanos"]
                require(len(values) == 5 and all(type(n) is int and n > 0 for n in values),
                        "incomplete or invalid timing samples")
                row[phase + "MedianNanos"].append(statistics.median(values))
        rows.append(row)
    return dict(tokenizer=tokens[100]["tokenizer"], rows=rows)


def table(summary):
    lines = [
        "| Entries | Index lines | UTF-8 bytes | Qwen3 tokens, full / first 200 lines | Fresh-directory render (ms), forks 1 / 2 | Unchanged render (ms), forks 1 / 2 | In-memory tree (ms), forks 1 / 2 |",
        "|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for row in summary["rows"]:
        cells = [f"{row[k]:,}" for k in ("entries", "lines", "bytes")]
        cells.append(f"{row['tokens']:,} / {row['tokensFirst200Lines']:,}")
        for phase in ("cold", "warm", "tree"):
            cells.append(" / ".join(f"{n / 1e6:.2f}" for n in row[phase + "MedianNanos"]))
        lines.append("| " + " | ".join(cells) + " |")
    return "\n".join(lines) + "\n"


def main():
    tokens = json.loads((HERE / "raw/tokens.json").read_text())
    runs = [[json.loads((HERE / f"raw/fork-{fork}/render-{n}.json").read_text())
             for n in SIZES] for fork in (1, 2)]
    summary = derive(tokens, runs)
    (HERE / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    rendered = table(summary)
    (HERE / "table.md").write_text(rendered)
    doc = HERE.parent.parent / "docs/projection-format.md"
    text = doc.read_text()
    require(text.count(BEGIN) == text.count(END) == 1, "missing or duplicate doc markers")
    start, end = text.index(BEGIN) + len(BEGIN), text.index(END)
    require(start < end, "reversed doc markers")
    doc.write_text(text[:start] + "\n\n" + rendered + "\n" + text[end:])


if __name__ == "__main__":
    main()
