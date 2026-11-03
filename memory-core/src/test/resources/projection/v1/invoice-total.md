---
type: "semantic"
name: "invoice-total"
description: "The March invoice total is 42.50."
generated:
  by: "authority:PIPELINE"
  at: "2026-03-20T10:00:00Z"
attestation:
  runtime: "memory-builtin/1"
  computation: "sum"
  executor: "billing-batch"
  attester: "pipeline:invoices"
  inputs: "net|40.00;tax|2.50"
  output: "42.50"
memory.id: "invoice-total"
memory.tenant: "acme"
memory.scope: "jordan"
memory.contentHash: "4e59d3dee2db9cd7a3d982f54fed4a53e36980f52f4da15e32cb4663b60b031f"
memory.validFrom: "2026-03-20T10:00:00Z"
memory.recordedAt: "2026-03-20T10:00:00Z"
memory.metadata:
  "attestation.attester": "pipeline:invoices"
  "attestation.computation": "sum"
  "attestation.executor": "billing-batch"
  "attestation.inputs": "net|40.00;tax|2.50"
  "attestation.output": "42.50"
  "attestation.runtime": "memory-builtin/1"
---
The March invoice total is 42.50.
