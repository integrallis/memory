# Corrected facts alongside recalled history (#520)

Freeze before running. This is a component qualification of the already-shipped, off-by-default
`append-current-version` switch, not a reader-quality, extraction, model-editing or latency claim.
It measures the conditional contract: once an old version is recalled, does its current successor
accompany it, with correct annotations, and does a context budget explicitly flag a correction that cannot fit?

Use every native requested edit in two published datasets:

- CounterFact, 21,919 cases / edits, official ROME download
  https://rome.baulab.info/data/dsets/counterfact.json,
  SHA-256 d017056125178a13728594e66a801357a8db9ed7973a7425554bb4271de9fc6f.
- MQuAKE-T at repository commit fb43dadc2d8cd19d08ce81c63d957b59deb3f3cd,
  https://raw.githubusercontent.com/princeton-nlp/MQuAKE/fb43dadc2d8cd19d08ce81c63d957b59deb3f3cd/datasets/MQuAKE-T.json,
  SHA-256 58500a1d4aaf9e036c23a1d9dd6be2d73d693e35a695614842f211ea5aff59f2.
  This exact file has 1,868 cases/edits; its README describes 1,825. Use and report the actual
  complete pinned file, not a trimmed population matching the prose.

Preflight found unique case IDs, one `{}` subject placeholder per edit, nonblank subject/old/new
values, and different old/new values in every case. Preserve all cases; refuse an invalid input.
CounterFact's new answers are deliberate counterfactuals; MQuAKE-T contains temporal updates.
These are external native changes, not authored examples. Keep source data external, retaining
source links, hashes and per-case evidence. ROME and MQuAKE repositories carry MIT licenses;
do not infer a separate dataset redistribution license from the code license.

Construct each old/new text exactly as the native cloze prompt with its subject substituted,
one space, and the native target string. Import the old record and explicitly supersede it with
the supplied new record. The update relation is supplied by the dataset, not guessed from gold
answers. Use two ordinal phase timestamps, not claimed real-world edit dates: old 2020-01-01,
new 2021-01-01, read-now 2022-01-01, historical validAt 2020-07-01. Each case has a fresh scope
and fresh store. Opaque IDs derive from dataset/case/phase identity, never answer labels.

Use actual SecuredMemoryStore.recall with its normal user principal, BM25 lexical-only retrieval,
k=1, native filled cloze as query, and touch=false. No model vectors or semantic retrieval are
measured; the unused vector index is only required by the current constructor. Confirm the old
record is the baseline hit before assessing the switch. On and off arms share the same immutable
records; changing the switch must not mutate records. Record the effective switch and returned
IDs, version metadata and content hashes. No extraction, summarizer, reader or hosted call.

Pack both recall results through the production ContextAssembler, full-content strategy, default
header, empty profile, actual released Qwen3 tokenizer, and two fixed budgets: 128 and 512 tokens.
Use the same tokenizer marker/descriptor as #135's exact-index-budget record. Record exact used
tokens, included/dropped IDs, rendered-text hash, and whether the historical record appears without
its successor, and whether the rendered text explicitly names that missing successor. An empty packed result is a budget refusal, not successful evidence delivery.

Primary outcomes, separately for each dataset and budget: current-record delivery; historical-only
delivery (flagged and unflagged separately); pair delivery; empty/refused contexts; annotation correctness; token-budget violations.
Pass the component contract only if on returns the exact native successor for every recalled old
record, recall annotations point to served records, every on packed historical-only context explicitly
flags its missing successor, and no budget is exceeded. This follows the issue's existing
"fails or flags" acceptance; it does not promise pair delivery when the budget cannot fit it. Off is the observable control, not a
failure of the feature. Report every case and negative outcome; no parameter adjustment after
observation. This cannot support a generated-answer accuracy or multi-hop reasoning claim.

Three fresh JVM replicates, four-GiB heap, 45-minute ceiling each. Shared developer machine allowed:
no performance claims. Source and runtime hashes, input counts, full per-case outcomes and failed
attempts are retained. Test the instrument first, and independently reconcile raw cases against
the native changes. Any missing case, inconsistent replica or failed provenance check rejects the
record. Existing secured HTTP/E2E on/off tests remain the surface gate; this study does not replace
them or alter the default.
