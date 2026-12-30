# Preserve repeated dated occurrences

Attempt 2 (source 6045367a2c63154878003d909d3029ad8b4191d1) completed three JVM replicates,
but the independent reporter refused it before reading query scores. The native first-125 slice
contains 42 repeated turn IDs with identical text/labels and different dates. The reused
LongMemEvalEvalSet loader keys its maps only by native session/turn ID and retains the last date;
that does not preserve all dated occurrences as this protocol requires.

Retain all attempt-2 output as rejected, without a selector recommendation. Add a test reproducing
the lost occurrence. The qualification instrument now reads every native session occurrence;
its traceable source ID is `sessionOrdinal + ':' + nativeSessionId + '#' + turnOrdinal`.
Opaque storage identity is the first 32 hex characters of SHA-256 of question ID, NUL and that
source ID. Both the Java input reader and the independent Python reader require exactly 119
labelled questions, 58,885 turn occurrences and 253 labelled occurrences. Do not deduplicate text
or choose a preferred date. All 54,845 distinct embedding texts remain available in the same
unchanged cache. This does not modify the general-purpose historical benchmark loader.

The runner executes the independent population preflight before building or scoring. All arms,
budgets, metrics, decision gates and limits stay frozen. This is a source-identity correction after
independent validation rejected a run, not a response to a selector's score. No aggregate result
from either rejected attempt was used to select this representation or a tuning parameter.
