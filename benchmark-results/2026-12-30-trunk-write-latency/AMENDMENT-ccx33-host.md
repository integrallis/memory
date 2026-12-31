# Host amendment, 2026-12-30 — before the capacity pilot

The [capacity amendment](AMENDMENT-vps-capacity.md) named one Hetzner ccx43 in Ashburn. The
account this study runs under allows one dedicated server of at most eight cores at a time (the
limit recorded by earlier bench sessions on this account), so a sixteen-core ccx43 is not
available. This amendment substitutes the host and nothing else. It is written and committed
before any pilot or qualification interval exists on any VPS; no outcome informed it.

Host: one Hetzner ccx33 in fsn1 — 8 dedicated vCPU, 32 GB RAM, 240 GB local disk, Ubuntu 24.04.
Live provider price read from `hcloud server-type describe ccx33` on 2026-12-30: EUR 0.2612/hour
gross in fsn1. Maximum lifetime 24 hours (about EUR 6.30 plus its IPv4 address), no volumes, no
floating IPs, no snapshots. The heap stays -Xmx8g and the embedder stays at two workers, both of
which fit inside 32 GB and eight cores unchanged. Firewall: TCP/22 from the operator address only.
The server carries a `delete-by` label equal to the `--delete-by` deadline passed to `run.py`.

Source delivery: `run.py` refuses a dirty or absent git checkout, so the box clones the public
repository and checks out the exact commit under test; no laptop files are copied to the host.
JDK 25 comes from the Ubuntu `openjdk-25-jdk-headless` package; its exact `java -version` is
retained in the receipt. No credentials or API keys are placed on the host and no hosted model is
called.

Everything else in the [protocol](PROTOCOL.md), the [PUT-contract correction](AMENDMENT-put-contract.md)
and the capacity amendment is unchanged: the native MQuAKE population, write trace, warmups, fork
order, model, workers, heap, idle-host gate, disk headroom, contention coverage, the one-hour pilot
limit, the fixed 50% contingency, the one-hour evidence reserve, the 22-hour qualification ceiling
and the material-signal threshold. If the pilot's projection exceeds the remaining capacity, the
full run is refused and that refusal is the result; the population is not reduced and the host
lifetime is not extended without a further amendment approved by the owner.
