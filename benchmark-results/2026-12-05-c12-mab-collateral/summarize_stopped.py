#!/usr/bin/env python3
"""Reports the run as README.md's stop rule requires when it was stopped: stopped, with no numbers.

Refuses unless the run wrote no result, its log ends in a non-zero exit, and the log names the time
budget as the cause. It prints where the run stopped, the exit status and the wall-clock seconds the
runner recorded; it prints none of the cells the log shows, because a stopped run reports none."""
import pathlib, re, sys
here = pathlib.Path(__file__).resolve().parent
raw = here / "raw"
if (raw / "result-session-facts-mab.json").exists():
    sys.exit("refusing: the run wrote a result; summarize.py reports it")
log = (raw / "session-facts-mab.log").read_text().splitlines()
stopped = [l for l in log if "stopped: the run passed its budget" in l]
exit_line = next(l for l in reversed(log) if l.startswith("exit "))
wall = next(l for l in reversed(log) if l.startswith("wall seconds "))
selected = next(l for l in log if l.startswith("datasets: "))
if not stopped or exit_line == "exit 0":
    sys.exit("refusing: the log does not show a run stopped by its budget")
cause = re.sub(r"^.*?stopped:", "stopped:", stopped[0])
print("run commit:", (raw / "session-facts-mab.commit").read_text().strip())
print(selected)
print("cause:", cause)
print("runner:", exit_line + ",", wall)
print("result file: none")
print("decision rule (C12 as amended 2026-12-05): STOPPED (no verdict, no numbers)")
