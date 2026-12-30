# Retrospective judge-agreement audit (#75)

The historical LongMemEval judge comparison changed both prompt and model in its GPT-5 arm,
but described that difference as a prompt effect. This supplement corrects that interpretation
and supplies the missing agreement matrices from the complete retained data. It is a retrospective
audit, with already visible outcomes, not a new blinded or preregistered model experiment.

[Protocol](PROTOCOL.md) and [input hashes](inputs.json) were committed before this supplement's
report was implemented. The inputs are all three 500-question E112 replicates and both complete
E116 judge arms: 3,000 paired verdicts. No source row is sampled out. No new inference is needed.

[The table](table.md) gives pooled counts; [results.json](results.json) also includes each replicate,
both yes-rates and all six types plus overlapping abstention. Each type includes its abstention
questions. These six types partition the population; the abstention row must not be added to them.
The older table split abstention into separate subtypes and used rounded stored summaries.

The official GPT-4o labels agree with vendor-prompt GPT-4o on 94.87% of retained answers and with
vendor-prompt GPT-5 on 96.73%. The former comparison changes the prompt; the latter changes both
model and prompt. Agreement is not correctness: neither side supplies human ground truth. The
same 500 questions recur in three replicates, so the pooled rows are not independent samples.
These differences cannot correct a vendor's reported score on different answers.

The audit requires complete unique question IDs, unchanged official labels and types, consistent
abstention flags and raw-output parsing, the pinned official judge, and original input hashes.
It does not reconstruct missing served-model receipts: the historical GPT-5 summary identifies
only the 211 resumed responses, and individual verdict rows omit the resolved model ID.

Reproduce from the repository root:

```sh
python3 benchmark-results/2026-12-30-judge-agreement/test_report.py
python3 benchmark-results/2026-12-30-judge-agreement/test_record.py
python3 benchmark-results/2026-12-30-judge-agreement/report.py
python3 benchmark-results/regenerate_records.py --check --record 2026-12-30-judge-agreement
```

The arithmetic tests use ten manually labelled verdict pairs covering all four cells. Retained-data
controls reject changed hashes, relabelled answers and missing questions, including mutations with
updated receipts; the complete report checks partition and pooling consistency. #75 stays open:
this audit does not supply its outstanding LoCoMo re-judging or missing model-call qualification.
