# PUT contract clarification before any server experiment

Source inspection after freezing the protocol found that the existing PUT endpoint deliberately
refuses subject/predicate/object changes and retains the old structured claim. A new structured
claim value must be posted as a new memory. Sending a counterfactual target in the text alone
would therefore create an inconsistent workload, not measure a valid claim edit.

For PUT, replace the text with the published native `question` followed by the original target,
keeping the original subject, predicate and object unchanged as PUT requires. The original
cloze-plus-answer and this question-plus-answer are two mechanically rendered representations of
the same published fact. Require different text for every selected PUT. DELETE is unchanged.
Preserve the native new target in the workload for provenance but do not send it on PUT.

Every population, order, sample count, fork, configuration, latency threshold and overlap rule
remains unchanged. This amendment is based on the endpoint's documented source contract before
running either a server control or a timing arm. It does not follow any latency outcome.
