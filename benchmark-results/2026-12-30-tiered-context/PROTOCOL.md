# Preregistered component qualification for #521

Before collecting outcomes, freeze this protocol, instruments and production source in a clean
commit. This experiment qualifies the optional shipping mechanism, not a recommended policy or
reader quality. No hosted inference, new summaries, model tuning or performance claim.

Population: LongMemEval-S first 125 questions, scored where native has_answer turns exist; retain
all session occurrences for each scored question, no session-ID collapsing. All ten LoCoMo
conversations, exclude category 5 and questions without resolvable evidence. Source hashes and
strict expected counts are in prepare.py. Native dates are UTC session dates; no synthetic
within-session timestamps. Full records contain every native speaker turn, preserving order and
LoCoMo's existing image captions. Session IDs are opaque positional hashes, never answer markers.
Gold coverage uses native evidence sessions, not labels inferred from summaries or retrieval.

Attach the authors' published session summaries, where nonblank, to the exact assembled full text
with a SHA-256 source binding. This binding checks version association, not semantic faithfulness.
LME producer label is the published Llama-3.1-8B-Instruct zeroshot cache. LoCoMo's cache does not
identify a producer per summary: use an explicit unspecified-producer label and a dataset-field
prompt identifier, never invent a model identity. Missing summaries stay unavailable and are
counted. Native input and prepared source text remain external.

Retrieve once per unit/question using the real secured BM25 path with recency and touch disabled,
k=100, then pass the same ranked IDs to every arm. Dummy two-dimensional embeddings are unused by
this lexical retrieval. Six arms: full only, full+summary, full+summary+pointer, each with expansion
disabled or enabled. Required IDs are empty in this natural-corpus experiment; functional tests
exercise mandatory full delivery and refusal. No gold label affects packing or expansion choices.

Initial context budgets are 512 and 2048 under the shipping server/facade's four-characters-per-token
estimator. This is explicitly an estimated-context budget, not a tokenizer bound and not a combined
question/chat budget. All headers, provenance, UUID window text, notices and selected representations
count. Count actual initial text and expanded tool text separately with the pinned in-process Qwen3
0.6B tokenizer, and report estimates alongside actual tokens. Actual-token overruns of the estimated
ceiling are descriptive, not suppressed. This does not qualify four characters as an exact estimator.

Expansion-enabled arms call the real memory_expand catalog tool on the first three selected
non-full entries, in presented order, through the actual issued principal/scope window. Disabled
arms make no calls. No gold-based expansion oracle. Record attempted/successful calls and exact
rendered response character counts, estimated costs, actual tokenizer costs, and aggregate initial
plus expansion costs. Full expansion is additional content, not constrained to the initial ceiling;
coverage gains cannot be reported as equal-total-budget superiority. The real REST/HTTP-MCP E2E
scenario independently establishes that both clients share the same window authorization.

Use three fresh 4-GiB JVM replicas, at most 45 minutes each, recording exact source, artifact,
instrument, dataset and policy hashes. Stop and preserve any failed attempt. No subset shrinking,
silent retries or deadline extensions. This shared host supplies no latency result.

Report per dataset/arm/budget: population, tier counts, dropped/empty fraction, any/all native gold
session availability by citation, full-source gold availability before/after expansion, normalized
answer substring containment, expansion frequency/cost, initial actual-token overrun fraction, and
all per-case identities and text hashes. A pointer's session ID only earns citation coverage, never
full-source availability. Derivative citation and substring matching are diagnostic proxies.

Independent acceptance: exact predefined population and candidate equality; initial estimator
budget respected; tiers/flags/source provenance and required empty set verified; every expansion
issued, successful and exactly the current native source; semantic choices repeat across replicas;
all rendered hashes and estimator costs reconstructed from native inputs. Actual-token costs are
observations from the pinned ModelTokenizer runtime; CI validates their arithmetic but does not
independently retokenize without model weights. Random production UUIDs may change
actual tokenizer cost across replicas; retain them in expired synthetic window receipts, validate
format/uniqueness, and report all three actual costs. Never seed or weaken production window IDs.
Functional controls separately test inaccessible/changed/erased/unissued/expired windows. No
positive quality threshold is required for an off-by-default mechanism; reader effectiveness,
summary faithfulness and adaptive expansion choice remain unmeasured.
