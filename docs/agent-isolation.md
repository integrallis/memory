# Agents as principals: isolation conformance (#83)

An agent acting for a user is a principal of its own. The isolation policy (`IsolationPolicy`,
configured by `memory.server.isolation.*`) can require that every write name its agent and/or
session, and can make what an agent writes private to that agent: another agent reads it only
through an explicit `AgentGrant` (`reader>owner:cap`), and at most `cap` of the owner's memories per
read. Every grant use (`GRANT_USED`) and every withheld read (`ACCESS_DENIED`) is a journal line
carrying the reader's authority. Everything is off by default, which is the configuration every
measurement in `benchmark-results/EVIDENCE.md` used.

Enforcement is in `SecuredMemoryStore`, on every read path (both recalls, `get`, `history`, `since`)
and on every write path (admission, supersession), so no surface can route around it.

## Conformance table

Each row is one parameterized case of `AgentIsolationTest.conformanceCell` (memory-security). The
memory is written under agent `planner` unless the row says otherwise; the grant, when present, is
`coder>planner:5`.

| reader | memory's owner | agent-private | grant | visible |
|---|---|---|---|---|
| agent `planner` (the owner) | `planner` | on | — | yes |
| agent `coder` | `planner` | off | — | yes |
| agent `coder` | `planner` | on | none | no |
| agent `coder` | `planner` | on | `coder>planner` | yes |
| agent `reviewer` | `planner` | on | `coder>planner` (names another reader) | no |
| user `jordan` (whom the agents act for) | `planner` | on | — | yes |
| agent `coder` | no agent (the user's own memory) | on | — | yes |

Beyond the table:

| behaviour | test |
|---|---|
| `requireAgent` refuses a write without an agent component, at the store (`MissingScopeComponentException`) | `AgentIsolationTest.aPolicyRequiringTheAgentComponentRefusesAWriteWithoutOneAtTheStore` |
| a denied read is an `ACCESS_DENIED` journal line naming reader and owner | `AgentIsolationTest.withoutAGrantAnotherAgentsMemoriesAreNotReturnedAndTheDenialIsJournalled` |
| a grant's cap bounds what is read, and the use is a `GRANT_USED` line | `AgentIsolationTest.aGrantLetsAnotherAgentReadUpToItsCapAndTheUseIsJournalled` |
| the same three over HTTP (`agentId` on store and search requests), and `/config` | `AgentIsolationHttpTest` (memory-server) |

## Not yet measured

The issue's two measurements are not run here: the poisoning fixture (#56) with a hostile agent
principal (contamination must be 0 without a grant), and the evaluator's overhead against the
E112 arm's `search_ms`. Both need a measurement run; spend on the campaign is stopped.
