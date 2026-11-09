# W1.5 (#10) — Long-session regression: what the system still knows at turn N

Status: protocol frozen; server surface and harness committed; **not run** (spend stopped before its queue stage).

**Why.** Late-session forgetting is the failure practitioners report (group-C.md C6) and no
benchmark here exercises it: users do not restart chats, and a transcript that outgrows the model's
window loses its early turns one way or another. Nothing in E112 measures this — there the whole
haystack is indexed up front and the question is asked against an index. Here the conversation is
replayed turn by turn through the server's working-memory sessions (the path the capture advisor
uses in-process), and the question is asked at the end against what the system holds.

**Question.** On LongMemEval-S conversations replayed in full, judged accuracy against the distance
in turns between the last evidence turn and the end of the conversation, for (a) a raw transcript
whose tail the reader sees (no memory) and (b) the session policy with compaction, promotion into
long-term memory and recall at question time.

**Hypothesis (believed, to be measured).** The raw arm falls with distance once the transcript
outgrows the reader's window (the oldest turns are simply gone), and the compaction arm holds
flatter because the folded turns live on as promoted memories the question can recall. The level
of either arm is unknown; the compaction arm may trail the raw arm at short distances, where the
raw transcript is complete and a summary only loses detail.

**Decision rule, written before the run.**
- Both arms, n=3 on the same 150-question stratified subset (a full replay is 245k turns per
  replicate, both roles, and the compaction arm embeds every promoted turn; the subset is drawn
  once, deterministically, before the run), one jar, the same reader (`gpt-4o-mini-2024-07-18`), reading prompt (E112's
  step-by-step), judge (`gpt-4o-2024-08-06`) and dataset (`longmemeval_s_cleaned.json`).
- Reported: accuracy by distance bin (0–50, 51–100, 101–200, 201–400, 401+ turns) and overall,
  per type; `compactions`, `messages_folded`, `records_promoted` per question, read from
  `/config`'s session counters before and after each question; the reader's history tokens.
- The arms are compared bin by bin; the headline is the 401+ bin, where forgetting bites. Nothing
  is adopted: the setting under test is the session policy, and the curve is the result whatever
  its shape.
- Kill criterion: a run whose `/config` does not report the arm's `sessionAutoCompact`,
  `sessionMaxTokens` and `sessionKeepRecent` as the arm's `require` block states them stops before
  the first question; a question whose counters do not move under the compaction arm although its
  transcript exceeded the budget is a defect, not a data point.
- Under the compaction arm, a question whose recall returns no memories although turns were promoted is a
  defect, not a data point (the local smoke caught exactly this: the session lived in the default
  tenant and the search read another; fixed before any run).

## Protocol (frozen)

| element | value | source |
|---|---|---|
| conversations | LongMemEval-S, a stratified subset of 150 questions (25 per type, `--seed 20261102`, the same 150 in every replicate and both arms); every session in date order, every user and assistant turn replayed; evidence positions from `has_answer` | `run_longsession.py turns_of`, `--subset` |
| server surface | `POST /api/v1/sessions/{id}/messages` per turn; `/config` counters | `SessionController` |
| raw arm | `MEMORY_SESSION_AUTO_COMPACT=false`; the reader sees the newest raw turns that fit the context limit | `ls-raw.json` |
| compact arm | `MEMORY_SESSION_AUTO_COMPACT=true`, budget 8,000 estimated tokens, keep-recent 4, summarizer `gpt-4o-mini-2024-07-18`; the reader sees the summary, the raw window and the top-20 recalled memories | `ls-compact.json` |
| reader / judge | E112's: `gpt-4o-mini-2024-07-18` with the step-by-step prompt; `gpt-4o-2024-08-06` per-type judge | `lme_protocol.json` |
| replicates | n=3 per arm, `replicates.sh`, one box type | W0.2 |

## Log

- 2026-11-02 a one-question local smoke of the compaction arm: 550 turns replayed in 2,902 s, 17
  compactions, 542 turns folded, 445 records promoted, summary present, 8 raw turns kept, judged
  correct; `recalled=0` exposed the tenant mismatch fixed above.
- 2026-11-02 the local two-question smoke replayed at ~0.2 turns/s on the laptop (every promoted
  turn is embedded, and assistant turns are long), so the arm runs on a stratified subset with
  questions replayed concurrently (`--workers`), per-session counts taken from each append's reply.
- 2026-11-02 server: sessions over REST with counters (`SessionController`, `SessionCounters`,
  `TurnExtractor`); harness: `run_longsession.py` with `check_longsession.py` as the self-check.
- 2026-11-03 not run: the queue stage for this arm (raw and compact, n=3) was to follow BEAM; the
  OpenAI account ran out of credits at about 00:46Z and the owner stopped all spend at 01:05Z, so
  the stage never started. The protocol and decision rule above stand for a later run.

## Regeneration (#303)

**Not run.** `replicates-ls-raw.json` and `replicates-ls-compact.json` were never written, not lost:
they are the manifests of the runs above, which never started (see Log). No git revision holds
either file, and there is no `raw/`. This record reports no number. When the manifests are absent
`regenerate.sh` says so and exits 0 instead of failing on a missing file;
`benchmark-results/regenerate_records.py --check` runs it in CI and lists the record as not run.
