# Amendment 2: attempt 3 with a 6-hour stage ceiling (#390)

Committed before attempt 3 starts. Attempts 1 and 2 stay recorded as incomplete.

## Why attempt 2 was stopped

Attempt 2 ran on the cpx62 under AMENDMENT-1 (`raw/attempt-2/host.txt`). It completed its first
2 of 300 answers in 48,340 ms and 47,478 ms (`raw/attempt-2/reader.log`). At that rate the 300
completions need about 4.0 hours of requests alone. Adding reader startup, that is more than
AMENDMENT-1's 4-hour stage ceiling, so the frozen run would have stopped a few completions short
of the population. I stopped it with SIGINT at 03:33:32Z (`raw/attempt-2/reader-status.json`,
`status: incomplete`).

Stopping it then saved about four hours of box time, and the decision rests on throughput alone.
The two retained answers both belong to the clean arm, and I did not read them before deciding.
No quota-arm completion exists. One more fact for the record: the reader JVM was mid-request when
it was stopped, and it needed the forced kill. The driver attached that as a note instead of
replacing the interrupt (`raw/attempt-2/box.log`).

## The only change for attempt 3

The stage ceiling rises from 4 to **6 hours**, about 1.5 times the measured need.

Everything else in PROTOCOL.md and AMENDMENT-1 stays fixed:
- the host, the population, the arms and their order
- the reader profile, prompts and sampling
- the scorer and the gates
- `occupancy_reader.Reader` including its 300 s per-request timeout and its 2-thread settings
- the stage-1 input pinned by SHA-256
- no retry within an attempt

Attempt 3 writes to `raw/attempt-3/`. `run_reader.py` takes the ceiling from a per-attempt table,
so attempt 2's 4 hours stays as it ran. If attempt 3 also ends incomplete, it is recorded as
incomplete, and no further attempt runs without another amendment.
