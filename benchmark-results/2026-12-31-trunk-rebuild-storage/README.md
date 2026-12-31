# Trunk rebuild storage at the #656 pilot's scale (#840)

A functional measurement on the laptop: counts and bytes, not latency. Every number here is in
[`summary.txt`](summary.txt), which `python3 summarize.py` re-derives from `base/` and `fix/`.

## What ran

`measure.py` starts the server boot jar with the #656 harness configuration (`trunk_latency.Server`:
JDK 25, `-Xmx8g`, released all-MiniLM-L6-v2, two embedder workers, facts off, fixed trunks
maxHops=3 maxClaims=40, durable data directory). It seeds all 2,764 native MQuAKE claims with the
harness's `seed`, which includes one initial `POST /trunks`. It then runs the first 20 commands of
the short plan's trace (alternating PUT and DELETE), each followed by one `POST /trunks`: 20
rebuilds after the initial build, the pilot's scale. Afterwards it reads `GET /records`, pages
through it with `limit=1000` where the server supports that, sizes the data directory, and records
`jcmd GC.heap_info` after `jcmd GC.run`.

- `base`: origin/main `eddfb8b2c`, before #840.
- `fix`: commit `404693c07`, after the review of #845 made a kept trunk equal what admission would
  store. The first `fix` run measured the earlier keep rule and is superseded by this one. One
  re-measurement attempt before this run failed on the laptop under a load average of about 65 to
  114: the initial rebuild did not return and the server did not stop within the harness's 30 s.
  It produced no number.

Host, jar hashes and dataset hash are in [`host.txt`](host.txt) (Intel i7-9750H, macOS, Temurin
25.0.3). Laptop figures; they are not a timing result and do not stand in for the ccx33.

## Result

Both arms end with the same 2,571 current trunks. Before #840 the segment held 54,407 trunk
versions after the 21 builds. With #840 it holds 3,078: rebuilds keep unchanged trunks, and only
trunks the 20 writes changed gain a version. The unpaged inventory, data directory and post-GC heap
shrink with it (see `summary.txt`). The paged traversal returns the unpaged list exactly.

`GET /records` still reads the segment whole to select a page, as every segment scan does. Paging
bounds the response the server renders and serialises, not the segment read.
