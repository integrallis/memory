# Memory types and per-type policy

`MemoryTypeSpec` describes a type's identity, display name, TTL, forgetting policy and
`MemoryTypePolicy`. `MemoryTypeProvider` supplies application types through the service-provider
interface; `TypeRegistry` refuses duplicate identifiers. This page replaces an early coverage
proposal with the current contract.

## Policy fields

`MemoryTypePolicy` supports optional `extractClaims` and `retrieveNum` overrides. An unset field
inherits the server or request setting. A type declaration cannot promise an unsupported
retrieval, admission or consolidation behavior.

Which types participate in claim supersession is configured through the profile's
`admission.supersede-types`, not through a second type-policy flag. See
[profiles](../profiles.md) for declarative configuration and [the REST API](../rest-api.md) for
inspection of the running configuration.

## Adding a capability

A new policy field needs an implementation on every applicable path, configuration reporting,
and a surface test showing what changes when it is enabled. A value carried by a record but
never read by the engine is not an implemented feature. Library-only extension points must have
an explicit reason in the reachability allowlist.

Functional coverage establishes that a type policy is applied. Any quality claim for a combination
of policies needs its own [benchmark evidence](../evidence.md); existing results for inherited
settings do not qualify a new mix.
