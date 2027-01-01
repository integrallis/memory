# Paged-inventory amendment, 2026-12-31 — before attempt 4

Attempt 3 (`attempt-3-ccx33-short/`) was admitted under [PROTOCOL-short.md](PROTOCOL-short.md).
Its first contended fork completed all 210 writes and 211 rebuilds, and then the state check's
single `GET /api/v1/records` ran the server out of its 8 GB heap. Each rebuild had kept every old
trunk version, so the inventory held about half a million of them. One of six forks was verified,
and the decision rule was not evaluated. The owner chose to fix the server first (#840, merged as
PR #845) and then rerun the short plan. This amendment is written and committed before any
attempt-4 pilot or qualification interval exists, and no attempt-4 outcome informed it.

What changes:

1. **The state check reads the inventory in pages.** `trunk_latency.Client.records()` requests
   `GET /api/v1/records` with `limit=1000` and follows the `Memory-Next-Cursor` header until it is
   absent. The concatenated pages are the inventory that `verify_state` and `verify_content`
   check, exactly as the single read was. A non-200 page, or more than 10,000 pages, fails the
   check. Nothing the check requires is relaxed.
2. **The server under test includes #840.** A rebuild now keeps a current trunk whose
   re-derivation is the same memory, as admission would store it now, instead of retiring it and
   writing a copy. Trunks whose claims changed are still retired and written again under the
   segment lock. This changes the work a concurrent `POST /trunks` does: a rebuild over mostly
   unchanged claims no longer embeds and admits every trunk. Attempt 4 therefore measures the
   synchronous design as it is after #840, not the design attempts 1 to 3 ran against. No
   attempt-1 to attempt-3 observation is combined with attempt 4.

Everything else in [PROTOCOL.md](PROTOCOL.md), [AMENDMENT-put-contract.md](AMENDMENT-put-contract.md),
[AMENDMENT-vps-capacity.md](AMENDMENT-vps-capacity.md), [AMENDMENT-ccx33-host.md](AMENDMENT-ccx33-host.md)
and [PROTOCOL-short.md](PROTOCOL-short.md) is unchanged. That covers the population, the short
trace (10 warm-ups, 100 measured writes per method), the six forks in B/C, C/B, B/C order, the
model, workers and `-Xmx8g`, the idle and disk gates, the one-hour pilot and its capacity rule, the
22-hour ceiling and one-hour evidence reserve, the observed-overlap floor of 20, the metric and the
decision rule. A new pilot on the new box decides admission. A refusal is the result. A null is
published as "no material signal detected at this trace length", with PROTOCOL-short.md's power
caveats.
