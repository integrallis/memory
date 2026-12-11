# #726 provider re-index scaling

## Frozen experiment plan

Hypothesis, recorded before changing production code: re-indexing every busy provider scans all
shared conversations, so S providers with one distinct conversation each cost O(S squared).
Remembering each provider's indexed conversations should make that pass O(S).

Acceptance: all LangChain4j correctness tests pass, including the forced claim/re-index race and
the new unrelated-conversation lock regression. At S=2,048 the candidate's mean time for one full
re-index pass must be at most half the control's. Increasing S from 512 to 2,048 must cost no more
than 6x in the candidate. These are component timings, not chat-request latency or model quality.

Control: main at 1866b6a37f4b62f8b750ee968d7bcc9b8b81c6ed. Candidate changes only the provider scope
index. JMH 1.37, one thread, S=128/512/2,048, two fresh forks per arm in alternating order,
two 1-second warmup iterations and three 1-second measurement iterations, 512 MiB fixed heap.
Initialization is outside measurement; no claim about cold-start time. Setup uses a fixed clock,
deterministic invocation IDs and one pending turn per provider, with no inference or model weights.
The same harness checks pending-turn preservation and complete index release in both arms before
timing. Record its output and hash, runtime/dependency hashes, hardware/JVM, UTC interval, raw JMH
JSON and logs. Run only after local builds finish and the host is idle.

Results pending.
