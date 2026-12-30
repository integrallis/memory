# Dream stage proposal applicability (#28)

Freeze before measuring proposals. This is a component measurement of the four shipped heuristic
stages, not an extracted-fact, applied-generation, retrieval or reader-quality experiment. #31's
reader-quality comparison remains separate. The stages are off by default; no default changes.

Inputs: the complete native transcripts in the first 125 LongMemEval-S cases, including unlabelled
cases, and every session/turn in all 10 LoCoMo conversations. Published input hashes are
`d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442` (LongMemEval-S) and
`79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4` (LoCoMo-10).
Source links/licenses are pinned in the repository's existing harness protocols. LoCoMo is
CC BY-NC 4.0, LongMemEval MIT; keep the native text outside the repository. Retain only identities,
counts, content hashes and proposal structure, never copies of native dialogue.

One independent immutable Generation per LME case or LoCoMo conversation. Each turn is one
EPISODIC record, containing its native text without a role prefix. Keep its native speaker/role
as metadata. Its scope retains its session; all sessions belong to the conversation's benchmark
principal. This is a snapshot-shaped input to Dream.propose, not a claim that admission would
preserve duplicate records. Do not label raw turns as extracted semantic facts. Transcript text is
identical to record text. Preserve every occurrence, even repeated text or repeated native session
IDs. Stored session/record IDs are opaque SHA-256 prefixes of dataset/unit/session/turn ordinals.

Use the native session timestamp for every turn in that session, interpreted as UTC because the
files do not provide a zone. Do not invent finer event times. This means the strict temporal test
cannot act between two turns with the same native timestamp; report that limitation rather than
claiming no same-session stale statements exist. LoCoMo's two human speakers both use USER message
role, with native speaker metadata retained; LME keeps USER/ASSISTANT. No claims about cross-speaker
write authority, classification accuracy or generated pattern usefulness follow from this scope.

Arms: no stages; each of duplicate-merge, stale-invalidation, verification-backfill and pattern-notes
alone; and all four together in production order. Each arm uses Dream.propose and its production
citation/conflict checks on the same unchanged Generation and transcripts. Use a fixed clock at
2030-01-01 for proposed records, not a native event timestamp. Record selected stages, original
hashes, operations, targets/survivors, citations, replacement identity/content hash and provenance.
Never apply or accept a proposal. A stage that runs and proposes nothing is reported as such.

Outcomes: per corpus and arm, conversations visited, records/transcripts/turns observed, proposals
with changes, changes per named stage and operation, and proposed replacement characters. Compare
with the no-stage identity control. Preserve the combined pipeline's conflict-filtered counts
separately from standalone stage counts. No quality adoption threshold is inferred from frequency.

Conformance gate: every selected stage is reported; every change names a selected stage and an
allowed non-deleting operation; citations resolve to exact native record hashes or valid transcript
spans; targets and survivors belong to the same unit; no input hash changes. Three fresh JVMs must
produce identical per-unit observations. No missing population, dropped unit, failed execution or
unexplained replica difference is accepted. Independently reconcile structure and corpus coverage
before publishing counts. Existing core ablation, secured HTTP and booted-server on/off scenarios
remain the surface checks; their synthetic fixtures are functional controls only.

Run three fresh JVMs, four-GiB heap, 45-minute ceiling each on the shared development machine.
No models, embeddings, generation, hosted calls or paid resources. No timing/performance claim.
Record source/runtime/instrument hashes, platform, JVM and all process exit statuses. Preserve all
failed attempts. Do not alter stages, samples or temporal rules in response to proposal counts.

Preflight before source freeze found five blank native turns. They remain in the input, because
MemoryRecord permits blank content. A functional regression reproduced vacuous pattern notes:
empty text matches every unrelated session. The measured candidate excludes blank sources from
pattern-note proposals; it preserves the records/transcripts themselves. This source correction
and its test precede every published proposal run. No native proposal counts were inspected.
