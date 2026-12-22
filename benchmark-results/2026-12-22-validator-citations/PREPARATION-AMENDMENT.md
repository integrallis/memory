# Preparation correction, before any Java validator run

The first preparation attempt stopped after 21 completed source preparations at
`sphinx-doc__sphinx-7462`. Its published patch names a hunk starting at line 105,
but the exact complete preimage occurs uniquely at line 114 in the pinned base
commit `b3e26a6c851133b82b50f4b68b53692076574d13`. Thus the selected removed line
is at 118, not the patch header's nominal 109. LF versus other line separators
was checked; it is a real patch offset. `preparation-v1-aborted.log` records the
stop. No corpus manifest or Java outcome was produced.

Correct the preparer to locate the **entire exact hunk preimage uniquely** in the
original file, then calculate the cited line from the removed line's offset
inside that preimage. Missing or ambiguous matches still abort. `git apply`
independently verifies and applies the published file patch. Record both nominal
and actual line numbers. Do not skip this case or change the selection order,
30-instance sample, arms, labels, decision rule or thresholds.

The original-file and patched-file labels of the first 21 preparations were
computed in memory before the stop; they were not Java predictions. This is an
input-location correction, not a change selected to improve validator accuracy.
The next attempt reuses the 22 already downloaded pinned files (including the
failed case inspected for diagnosis), with recorded hashes, then fetches the
remaining eight unique source files. One diagnostic download repeated the failed
file. No paid resources or model calls were used.
