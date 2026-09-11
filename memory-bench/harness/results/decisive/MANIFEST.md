# Decisive cell — raw results

Six runs, one frozen build. See EVIDENCE.md E90 (n=1) and E91 (n=3).

    build   commit 2d99d81
    jar     sha256 1fb75b653f206703f19bb38f511b725b
    config  facts=true graphHops=3 index=VectorCollectionIndex
            prompt=production-example k=40 chunk=1000 cap=10 reader=gpt-4o-mini
    arms    A: supersede=true   B: supersede=false   (one property differs)

Every run asserted its arm against the running server's /api/v1/config before storing a
document; the assertion is printed in each run's log as `[config] verified: ...`.

`partial_*.json` are per-sample checkpoints written during a run so a kill costs one sample
rather than the run. `results_*.json` are the completed runs.
