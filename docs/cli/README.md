# The `memory` command line

`memory-cli` builds one command, `memory`, that runs either **embedded** over a store directory in
its own process or **remote** against a `memory-server`, with the same commands and the same
output in both modes (#128).

This page documents what the command does in this build. It is checked by `SchemaDriftTest`: every
command the parser defines has a section here, every option is named here, and every option named
here exists. [`schema.json`](schema.json) is the parser's own description of itself, regenerated
with `./gradlew :memory-cli:writeCliSchema` and compared byte for byte by the same test.

## Status

This is phase C0 of #128: the skeleton and the machine contract. It has the global options,
profiles, the effective configuration, the schema and shell completion, and a backend interface
with an embedded and a remote implementation. **It has no command that reads or writes memories
yet.** Remembering, recalling, history, point-in-time reads, explain and diff, interchange, gates
and agent installers are the later phases of #128, each added to both backends at once.

Startup time is not measured yet: the C0 gate asks for it on a bench box, for both the JVM jar and
a native image, and neither number exists.

## Running it

```bash
./gradlew :memory-cli:installDist
memory-cli/build/install/memory/bin/memory --help
```

## Global options

These are accepted before or after any command (`memory -o json config` and
`memory config -o json` are the same).

| Option | Environment | Default | Meaning |
| --- | --- | --- | --- |
| `--store` DIR | `MEMORY_STORE` | `$MEMORY_HOME/store` | Run embedded over the store in DIR. |
| `--server` URL | `MEMORY_SERVER` | none | Run against the memory-server at URL (http or https). |
| `--profile` NAME | `MEMORY_PROFILE` | the current profile | Take settings from a profile. |
| `-o`, `--output` FORMAT | `MEMORY_OUTPUT` | `human` | `human`, `json`, `ndjson` or `yaml`. |
| `--tenant` TENANT | `MEMORY_TENANT` | `default` | The tenant; the server calls it the namespace. |
| `--user` USER | `MEMORY_USER` | the OS user | The user the command acts for. |
| `--agent` AGENT | `MEMORY_AGENT` | none | Act as this agent on the user's behalf. |
| `-h`, `--help` | | | Print help for the command and exit 0. |
| `-V`, `--version` | | | Print the version and exit 0. |

`MEMORY_HOME` (default `~/.memory`) holds the profiles and the default store.

### The server's API token

A memory-server requires its API token on every request (#187). In remote mode the CLI sends it as
`Authorization: Bearer`, taken from the first of: `MEMORY_TOKEN` (the token itself);
`MEMORY_TOKEN_FILE` (a file holding it, such as the server's `<data-dir>/token`); and
`~/.memory/token`, where a server started by the same user without a data directory writes it. The
token is not a setting: profiles do not store it, and `memory config` never prints it. A server that
answers 401 is reported as exit 1 (`ERROR`), with where the CLI looked for the token.

### Precedence

Highest first: a flag, an environment variable, the selected profile, the default. The backend is
chosen as a unit: the highest source naming a store or a server decides the mode, and a lower source
naming the other one is reported as overridden instead of being mixed in. One source naming both is
a usage error.

### The principal

Every command acts as one principal, built with the library's own factories: the user in the
tenant, or, with `--agent`, the agent acting for that user. The embedded backend will call the
`Memory` facade as that principal, as the MCP server does, so attachments, agent isolation (#83)
and the write policy apply exactly as on every other surface.

## Output contract

- Results go to **stdout** and nothing else does. Errors go to **stderr**.
- `json` is one document; `yaml` is the same document as YAML. Every document starts with
  `"v": 1` (the shape version) and `"kind"`.
- `ndjson` writes one line per item for a list-shaped command (each line carries `v` and `kind`),
  and the whole document on one line otherwise. An empty list writes nothing.
- With a machine-readable format an error is a document on stderr:
  `{"v":1,"kind":"error","exit":6,"code":"NOT_FOUND","message":"..."}`.
- `human` is for people and may change between builds; scripts use the other formats.

## Exit codes

| Code | Name | Meaning |
| --- | --- | --- |
| 0 | `OK` | Success. |
| 1 | `ERROR` | Anything else, including a server that cannot be reached, a server's 401 (no API token, or the wrong one), or an answer that is not a memory-server response. |
| 2 | `USAGE` | Unknown command or option, an invalid value, two backends at one level, no command. |
| 3 | `REFUSED` | Refused by policy: access, a read-only attachment, agent isolation, write authority. A server's 403. |
| 4 | `CONFLICT` | A stale content hash (a server's 409 or 412), or a target that already exists. |
| 5 | `GATE_FAILED` | A quality gate failed. Reserved for the gate commands; nothing returns it yet. |
| 6 | `NOT_FOUND` | No such memory, profile or resource. A server's 404. |

## Commands

### `memory`

With no command, prints the usage to stderr and exits 2.

### `memory config`

The effective settings (`profile`, `mode`, `store`, `server`, `tenant`, `user`, `agent`, `output`,
and the `principal` they make), followed by what the backend reports about itself:

- embedded: `build`, `persistence` (the store directory) and `storeExists`;
- remote: the server's own `GET /api/v1/config` for the tenant and user, which includes `build`,
  `persistence` and the scope's construction.

`--show-source` adds where each value came from (`flag`, `env MEMORY_TENANT`, `profile work`,
`current profile`, `default`, `unset`, or `overridden: ...`). `--local` resolves the settings
without contacting the backend. Reading the configuration never writes: a store that does not
exist is reported as `storeExists: false`, not created.

### `memory profile`

Named connection settings, stored as `$MEMORY_HOME/profiles/NAME.json`. On a POSIX file system the
directory is created `0700` and each file is written `0600`, through a temporary file moved into
place. A profile holds `store` or `server`, and any of `tenant`, `user`, `agent`; never the output
format, which describes one invocation rather than a connection. With no subcommand, a usage error.

### `memory profile create`

`memory --server URL --tenant acme profile create work` saves the connection flags given on that
command line as profile `work`. Flags not given are not saved. A store path is saved absolute. An
existing profile is a conflict (exit 4) unless `--force` is given. Names are letters, digits, `.`,
`_` and `-`, starting with a letter or digit.

### `memory profile use`

Makes a profile current: it is used whenever neither `--profile` nor `MEMORY_PROFILE` names one.

### `memory profile list`

Every profile with its settings, the current one marked. List-shaped: one NDJSON line per profile.

### `memory profile show`

One profile; the current one when no name is given. Exit 6 when there is none.

### `memory schema`

The commands, their options and arguments, the output formats, the exit codes and the environment
variables, generated from the parser. With `-o human` it is printed as JSON.

### `memory completion`

`memory completion bash` and `memory completion zsh` print a completion script generated from the
parser (zsh through `bashcompinit`). Other shells are refused with exit 2 rather than given a script
that does not work.

## Parity

`CliParityTest` in `memory-server` boots a real server and runs every command the parser defines
against both an embedded store and that server, comparing exit codes and document shapes; it fails
when a command is added without a parity case.
