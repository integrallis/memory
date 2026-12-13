# Author roles and conflict review

A connector can write everyone's messages under one ingestion `source` while preserving each
speaker's authenticated role. Source trust continues to describe the ingestion path. A role
ladder adds a separate check before one person's claim supersedes another's (#464).

Configure ladders by tenant, highest role first:

```yaml
memory:
  server:
    roles:
      acme:
        ladder: "vp > lead > engineer"
```

The static principals file supplies each person's `roles`. A connector uses its allowed
`actingFor` identity; the server stamps that author's roles in `authorRoles`. Neither write
metadata nor a review request may declare roles. Asserted identities and records without
authenticated authorship have no rank. OIDC role mapping remains a separate identity feature.

For an author with several matching roles, the highest one applies. Unrecognised roles and
tenants without ladders have no rank. Empty roles or repeated roles in a configured ladder fail
startup rather than silently disabling the policy. `/api/v1/config` reports `roleLadderTenants`,
the number of configured tenants, without disclosing their names.

Role names in credentials and Java principals must be nonempty and contain no commas: commas
separate stored roles. A single name such as `visitor,vp` is rejected rather than being read back
as two roles and accidentally acquiring `vp` rank.

Admission still checks valid time, trust and write authority. When both authors are ranked and
the candidate is lower, it returns `RoleOutranked`, stores the candidate with `review=pending`,
and leaves the incumbent valid. The conflict is queued even with `memory.server.review.enabled`
off. Pending candidates stay out of ordinary recall and consolidation. The explicit
supersession path enforces the same check. Invalidation events retain their capability checks;
an event is not a new claim by a competing author.

For a ranked candidate, equally trusted incumbents are compared by role before valid time,
so repeated lower-role writes cannot hide the owner's claim behind their own pending claim.
An unranked candidate keeps the ordinary incumbent ordering. Trust always takes precedence;
a higher role grants no additional trust or write authority. Equal and higher roles, and
comparisons with an unranked side, use the existing supersession gates.

Resolving a conflict still requires access to its records and an allowed write authority.
`ACCEPT_CANDIDATE` over a higher-role incumbent also requires an authenticated resolver whose
rank reaches that incumbent's. Otherwise the server returns 403, journals `REFUSED`, and leaves
the item open. `KEEP_INCUMBENT`, `DISMISS` and `KEEP_BOTH` require no additional role rank because
they do not retire the incumbent. The existing trust check also applies to acceptance. A
supplemental `X-Trust-Credential` supplies vouching trust while preserving the credentialed
resolver's identity, rank and record access; it cannot supply a missing role.

Roles are stored at write time; changing a principal's roles does not rewrite earlier records.
The current operator-configured ladder interprets those stored roles during admission and
resolution, including after restart. Removing a ladder disables its gate, including for pending
conflicts; operators should treat that as a policy change.

The packaged-server scenario `67-ent-08-role-precedence-under-a-plain-connector.yaml` exercises
the connector, ordinary queue off, refused and accepted resolutions, persistence across restart,
a higher-role correction, and the behavior after disabling the ladder. HTTP and core tests also
cover repeated lower-role writes, equal and unranked authors, explicit supersession, and the
existing trust and authority gates.
