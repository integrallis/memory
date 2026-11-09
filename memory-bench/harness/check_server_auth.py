#!/usr/bin/env python3
"""Self-check for server_auth.py (#187): where the harness finds the memory-server's API token, in
which order, whether the caller named it or the harness found it (#315), and that it stops rather
than sending requests without one. Pure: temporary files only, no server. Which server each token
may go to is checked against stand-in servers in test_server_auth_scope.py.

    python3 check_server_auth.py
"""

import tempfile
from pathlib import Path

import server_auth

TOKEN = "check-server-auth-token-0123456789abcdef"


def refused(env, home, contains):
    try:
        server_auth.resolve(env, home)
    except server_auth.NoToken as stop:
        assert contains in str(stop), f"expected {contains!r} in {stop}"
        return
    raise AssertionError(f"expected a stop for env={env}")


def main():
    with tempfile.TemporaryDirectory() as tmp:
        home = Path(tmp) / "home"
        home.mkdir()
        data = Path(tmp) / "data"
        data.mkdir()

        # Nothing anywhere: a stop that names every way to supply one, including the opt-out.
        refused({}, home, "MEMORY_AUTH=none")

        # The explicit opt-out sends no header, and says so.
        token, source, named = server_auth.resolve({"MEMORY_AUTH": "none"}, home)
        assert token is None and "MEMORY_AUTH=none" in source and not named, (token, source)
        refused({"MEMORY_AUTH": "off"}, home, "'token' or 'none'")

        # ~/.memory/token, where a server without a data directory writes it: found, not named.
        (home / ".memory").mkdir()
        (home / ".memory" / "token").write_text("home-token\n")
        assert server_auth.resolve({}, home) == ("home-token", f"token from {home / '.memory' / 'token'}", False)

        # The data directory's token outranks the home one; it is a local server's, so found.
        (data / "token").write_text("data-token\n")
        token, source, named = server_auth.resolve({"MEMORY_DATA_DIR": str(data)}, home)
        assert token == "data-token" and "MEMORY_DATA_DIR" in source and not named, (token, source)

        # A named file outranks both and is named; an unreadable or empty one is a stop, not a fallback.
        named = Path(tmp) / "named"
        named.write_text(f"  {TOKEN}  \n")
        env = {"MEMORY_TOKEN_FILE": str(named), "MEMORY_DATA_DIR": str(data)}
        assert server_auth.resolve(env, home) == (TOKEN, f"token from MEMORY_TOKEN_FILE={named}", True)
        refused({"MEMORY_TOKEN_FILE": str(Path(tmp) / "absent")}, home, "cannot read")
        (Path(tmp) / "empty").write_text("\n")
        refused({"MEMORY_TOKEN_FILE": str(Path(tmp) / "empty")}, home, "is empty")

        # MEMORY_TOKEN outranks every file.
        env = {"MEMORY_TOKEN": "direct", "MEMORY_TOKEN_FILE": str(named)}
        assert server_auth.resolve(env, home) == ("direct", "token from MEMORY_TOKEN", True)

        # The source never carries the token.
        for env in ({"MEMORY_TOKEN": TOKEN}, {"MEMORY_TOKEN_FILE": str(named)}):
            assert TOKEN not in server_auth.resolve(env, home)[1]
    print("server_auth: resolution order, opt-out and refusals OK")


if __name__ == "__main__":
    main()
