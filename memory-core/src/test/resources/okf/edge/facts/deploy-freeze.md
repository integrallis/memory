---
type: Fact
title: Deploy freeze
description: "The billing service does not deploy on Fridays."
resource: https://example.com/runbooks/billing
tags: [billing, deploys]
generated: { by: user:jordan, at: "2026-03-01T09:00:00Z" }
verified:
  - by: user:riley
    at: "2026-03-05T10:00:00Z"
  - by: user:sam
    at: "2026-02-01T00:00:00Z"
sources:
  - id: ops-review
    resource: https://example.com/reviews/2026-02
    title: Ops review
status: stable
stale_after: 2026-12-31
owner: platform-team
attestation:
  runtime: python3.12
  executor: ci
---
The billing service does not deploy on Fridays, per the ops review[^ops-review].

See [Minimal](minimal.md).
