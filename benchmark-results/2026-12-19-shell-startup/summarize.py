"""Validate the frozen #402 protocol and regenerate its decision, without re-running timing."""
import json
from pathlib import Path
from statistics import median

ROOT = Path(__file__).resolve().parent


def summarize(rows, metadata):
    if len(rows) != 78:
        raise ValueError("expected all 78 sessions, including first-use and warmup")
    seen = set()
    for row in rows:
        key = (row["fork"], row["iteration"])
        if key in seen or key[0] not in range(1, 4) or key[1] not in range(26):
            raise ValueError("duplicate or unexpected session")
        seen.add(key)
        expected = "first-use" if key[1] == 0 else "warmup" if key[1] <= 5 else "measured"
        if row["phase"] != expected or row["source"] != metadata["source"]:
            raise ValueError("phase/source mismatch")
        if row["jvmArgs"] != metadata["jvmArgs"]:
            raise ValueError("runtime mismatch")
        if not 0 < row["promptNs"] <= row["totalNs"]:
            raise ValueError("invalid timer ordering")
        if row["exit"] != 0 or row["modelOpens"] != 0 or not all(
            row[field] is True for field in ("goodbye", "noErrors", "storeCreated", "promptContext")
        ):
            raise ValueError("functional startup oracle failed")
    phases = {}
    for phase in ("first-use", "warmup", "measured"):
        selected = [r for r in rows if r["phase"] == phase]
        times = [r["promptNs"] / 1_000_000 for r in selected]
        phases[phase] = {
            "count": len(times), "minPromptMs": min(times),
            "medianPromptMs": median(times), "maxPromptMs": max(times),
            "maxFullSessionMs": max(r["totalNs"] / 1_000_000 for r in selected),
        }
    return {
        "source": metadata["source"], "thresholdMs": 2000,
        "decision": "PASS" if phases["measured"]["maxPromptMs"] < 2000 else "FAIL",
        "scope": "warm JVM; fresh empty embedded store; headless JLine; no model loaded; recorded dev box only",
        "phases": phases,
    }


if __name__ == "__main__":
    observations = [json.loads(line) for line in (ROOT / "observations.jsonl").read_text().splitlines()]
    result = summarize(observations, json.loads((ROOT / "metadata.json").read_text()))
    (ROOT / "summary.json").write_text(json.dumps(result, indent=2) + "\n")
