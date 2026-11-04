"""The memory-server's API token, for every harness request to the server (#187).

The server requires `Authorization: Bearer <token>` on every request but its health probes. The
token is taken from the first of:

  MEMORY_AUTH=none     no header at all, for a server started with memory.server.auth=none;
                       the opt-out is explicit on both sides, never inferred
  MEMORY_TOKEN         the token itself
  MEMORY_TOKEN_FILE    a file holding it, such as the server's <data-dir>/token
  MEMORY_DATA_DIR      the server's data directory, whose token file is read
  ~/.memory/token      where a server without a data directory writes it

and when none of them yields one the harness stops with that list rather than sending requests
the server will refuse. Where the token came from is printed once, on stderr; the token never is.
"""

import os
import sys
from pathlib import Path

_resolved = None


class NoToken(SystemExit):
    """No token was found and the opt-out was not given."""


def resolve(env=None, home=None):
    """(token or None, where it came from). Pure: reads only `env` and files under `home`."""
    env = os.environ if env is None else env
    home = Path.home() if home is None else Path(home)
    auth = env.get("MEMORY_AUTH", "").strip().lower()
    if auth == "none":
        return None, "none: MEMORY_AUTH=none, no Authorization header (the server must run with memory.server.auth=none)"
    if auth not in ("", "token"):
        raise NoToken(f"MEMORY_AUTH must be 'token' or 'none', not {env.get('MEMORY_AUTH')!r}")
    given = env.get("MEMORY_TOKEN", "").strip()
    if given:
        return given, "token from MEMORY_TOKEN"
    named = env.get("MEMORY_TOKEN_FILE", "").strip()
    if named:
        return _read(Path(named)), f"token from MEMORY_TOKEN_FILE={named}"
    data = env.get("MEMORY_DATA_DIR", "").strip()
    if data and (Path(data) / "token").is_file():
        return _read(Path(data) / "token"), f"token from MEMORY_DATA_DIR ({Path(data) / 'token'})"
    default = home / ".memory" / "token"
    if default.is_file():
        return _read(default), f"token from {default}"
    raise NoToken(
        "no memory-server API token: set MEMORY_TOKEN, or MEMORY_TOKEN_FILE to the server's"
        f" <data-dir>/token (or MEMORY_DATA_DIR); {default} does not exist. For a server started"
        " with memory.server.auth=none, set MEMORY_AUTH=none."
    )


def _read(path):
    try:
        token = path.read_text(encoding="utf-8").strip()
    except OSError as error:
        raise NoToken(f"cannot read the memory-server token file {path}: {error}") from error
    if not token:
        raise NoToken(f"the memory-server token file {path} is empty")
    return token


def headers():
    """The header dict every request to the server carries: {} only under MEMORY_AUTH=none."""
    global _resolved
    if _resolved is None:
        _resolved = resolve()
        print(f"memory-server auth: {_resolved[1]}", file=sys.stderr, flush=True)
    token = _resolved[0]
    return {"Authorization": f"Bearer {token}"} if token else {}


def source():
    """Where the token came from, for a result record; never the token."""
    headers()
    return _resolved[1]
