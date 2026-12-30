# Published trajectory input preflight (#295)

This is input preparation, not an X1 result or a frozen retrieval protocol. No outcome gate,
embedding choice or production default is decided by it. The X1 protocol must be committed before
computing any retrieval metric. No hosted models or paid machines are used.

The Python task identities and sequence order come from
[agents-never-forget](https://github.com/thomasjoshi/agents-never-forget/tree/74a38a90baace25635f3827ee2f98caff24b3768),
`data/SWE-Bench-CL-Curriculum.json`, SHA-256
`91bc39a769b6218419bd44308650e5d2c846ecd3e6f7a6c086f74a37b6db90f7`.
Its 273 tasks span eight repositories. The repository is MIT-licensed. Its published curriculum
order must not be described as necessarily chronological; the file contains explicit sequence
positions and difficulty metadata.

The second input is [SWE-bench Multilingual](https://huggingface.co/datasets/SWE-bench/SWE-bench_Multilingual/tree/846e647b9f33c0b51b739d005d13d85493c9af09),
MIT-licensed, revision `846e647b9f33c0b51b739d005d13d85493c9af09`. Parquet SHA-256:
`92abca7cb527b41a9f66d03a26ce441ff7319e3a49f985998fd56be4bb9b08b2`.
Use every task from the six Java repositories: apache/druid, apache/lucene, google/gson,
javaparser/javaparser, projectlombok/lombok and reactivex/rxjava, including tasks whose patches
change documentation. Repository membership is fixed before reading outcome labels.

Published DeepSeek V3.2 submissions exist for both populations:

- [Verified artifacts](https://github.com/SWE-bench-submissions/verified_20260217_mini-v2.0.0_deepseek-3-2-high/tree/33b79307e9ea919d81038a079ad7aba6dfa3396a),
  revision `33b79307e9ea919d81038a079ad7aba6dfa3396a`, mini-SWE-agent 2.0.0.
- [Multilingual artifacts](https://github.com/SWE-bench-submissions/multilingual_20260213_mini-v2.0.0a0_deepseek-3-2/tree/556e80da7a0d52334a975840edcad924c7d62f58),
  revision `556e80da7a0d52334a975840edcad924c7d62f58`, mini-SWE-agent 2.0.0a0.

These were chosen for paired public artifact availability and an open-model submission, not by
retrieval outcomes. The agent revisions differ and must remain a limitation of any comparison.
Read trajectories as data; never execute submitted shell commands, patches or evaluation scripts.
The artifact repositories do not expose a root license in the inspected trees. Keep downloaded
trajectories, patches and reports outside the Apache source repository. A content-hash manifest
records exactly what was fetched; input availability does not establish evaluation completeness.
