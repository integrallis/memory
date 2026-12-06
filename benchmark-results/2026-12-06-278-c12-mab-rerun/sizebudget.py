#!/usr/bin/env python3
"""Computes the main run's budget from the pilot's log, by the README's sizing rule (written before
the pilot ran): B = 2 x 5 x P, rounded up to the next multiple of 300 s, where P is the sum of the
pilot's `segment seconds` lines (one segment, both arms). Refuses unless the pilot exited 0 and
measured exactly one segment under both arms."""
import math, pathlib, sys

log = (pathlib.Path(__file__).resolve().parent / "raw" / "pilot" / "pilot.log").read_text().splitlines()
lines = [l.split() for l in log if l.startswith("segment seconds ")]
exit_line = next(l for l in reversed(log) if l.startswith("exit "))
if exit_line != "exit 0":
    sys.exit(f"refusing: the pilot ended with {exit_line!r}")
arms = sorted(l[3] for l in lines)
segments = {l[4] for l in lines}
if arms != ["session-facts:off", "session-facts:retire-exclusive"] or len(segments) != 1:
    sys.exit(f"refusing: the pilot measured arms {arms} on segments {sorted(segments)}")
p = sum(float(l[5]) for l in lines)
budget = math.ceil(2 * 5 * p / 300) * 300
print(f"pilot segment: {segments.pop()}")
for l in lines:
    print(f"pilot segment seconds, {l[3]}: {l[5]}")
print(f"P = {p:.1f} s")
print(f"budget B = 2 x 5 x P rounded up to 300 s = {budget} s")
