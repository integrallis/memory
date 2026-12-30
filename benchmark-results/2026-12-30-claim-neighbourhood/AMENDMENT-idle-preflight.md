# Idle-host preflight correction

The first JMH attempt was stopped because its runner omitted the operator runbook's idle-host
preflight. All produced files are retained as unqualified evidence. No timing value was inspected
to choose the implementation, thresholds, workload, forks or iteration counts.

The original protocol's busy-host allowance is withdrawn: it cannot override the runbook.
Before a fresh timing attempt, require the last three two-second CPU samples to show at least
90% idle, no other active qualification/build/model process, and adequate free disk space.
Record the samples and host inventory. Check again after the build and correctness oracle,
immediately before JMH. A failed preflight stops without timing and remains a retained attempt.
Do not stop the user's applications to manufacture an idle host.

This changes measurement readiness only. Full-scan/indexed semantics, corpus sizes, alternating
order, forks, warm-up/measurement durations and adoption criteria stay as originally frozen.
