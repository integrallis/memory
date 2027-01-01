"""The memory-server's API token, and every harness request to the server (#187, #315).

The server requires `Authorization: Bearer <token>` on every request but its health probes. The
token is taken from the first of:

  MEMORY_AUTH=none     no header at all, for a server started with memory.server.auth=none;
                       the opt-out is explicit on both sides, never inferred
  MEMORY_TOKEN         the token itself                                   (named)
  MEMORY_TOKEN_FILE    a file holding it, such as the server's <data-dir>/token   (named)
  MEMORY_DATA_DIR      the server's data directory, whose token file is read      (found)
  ~/.memory/token      where a server without a data directory writes it          (found)

and when none of them yields one the harness stops with that list rather than sending requests
the server will refuse. Where the token came from is printed once, on stderr; the token never is.

Which server a token may go to is decided by `authorization(url)` and nowhere else, and every
harness request to the server goes through `request()`, which asks it for that request's URL
(#315, the harness side of the CLI's #253):

  - A *found* token is a server's credential on this machine: it goes only to a loopback URL
    (`localhost`, `127.0.0.0/8`, `[::1]`, judged from the URL with no DNS lookup). To any other
    host the request goes without it, and `source(url)` says why. MEMORY_DATA_DIR counts as found:
    the variable names a directory, but the directory is a local server's.
  - A *named* token goes to the server the caller named, but never over plain `http://` to a
    host that is not loopback: that request is refused with InsecureTransport before anything is
    sent. Use the server's https URL, or reach it through a loopback tunnel (`bench-box.sh tunnel`).
  - No redirect is followed, so a server cannot forward a request and its header to another
    origin; a 3xx stops the run with Redirected, naming where it pointed.

The principal conformance runner creates separate ephemeral credentials. It uses
`principal_request()` in this module: a fixed loopback connection, no global token lookup,
and no redirects. Its credentials can never be sent to a caller-selected remote host.
"""

import contextlib
import http.client
import ipaddress
import os
import sys
from pathlib import Path
from urllib.parse import urlsplit

import requests

import model_ids

_resolved = None
_withheld_reported = set()
_REDIRECTS = (301, 302, 303, 307, 308)


class NoToken(SystemExit):
    """No token was found and the opt-out was not given."""


class InsecureTransport(SystemExit):
    """A token would have gone over plain http to a host that is not loopback; nothing was sent."""


class Redirected(SystemExit):
    """The server answered with a redirect, which the harness does not follow."""


def resolve(env=None, home=None):
    """(token or None, where it came from, named). Pure: reads only `env` and files under `home`.
    `named` is true when the caller chose the token (MEMORY_TOKEN, MEMORY_TOKEN_FILE)."""
    env = os.environ if env is None else env
    home = Path.home() if home is None else Path(home)
    auth = env.get("MEMORY_AUTH", "").strip().lower()
    if auth == "none":
        return None, "none: MEMORY_AUTH=none, no Authorization header (the server must run with memory.server.auth=none)", False
    if auth not in ("", "token"):
        raise NoToken(f"MEMORY_AUTH must be 'token' or 'none', not {env.get('MEMORY_AUTH')!r}")
    given = env.get("MEMORY_TOKEN", "").strip()
    if given:
        return given, "token from MEMORY_TOKEN", True
    named = env.get("MEMORY_TOKEN_FILE", "").strip()
    if named:
        return _read(Path(named)), f"token from MEMORY_TOKEN_FILE={named}", True
    data = env.get("MEMORY_DATA_DIR", "").strip()
    if data and (Path(data) / "token").is_file():
        return _read(Path(data) / "token"), f"token from MEMORY_DATA_DIR ({Path(data) / 'token'})", False
    default = home / ".memory" / "token"
    if default.is_file():
        return _read(default), f"token from {default}", False
    raise NoToken(
        "no memory-server API token: set MEMORY_TOKEN, or MEMORY_TOKEN_FILE to the server's"
        f" <data-dir>/token (or MEMORY_DATA_DIR); {default} does not exist. For a server started"
        " with memory.server.auth=none, set MEMORY_AUTH=none."
    )


def _read(path):
    try:
        token = path.read_text(encoding="utf-8").strip()
    except OSError as error:
        raise NoToken(f"cannot read the memory-server token file {path}: {model_ids.redact(error)}") from error
    if not token:
        raise NoToken(f"the memory-server token file {path} is empty")
    return token


def is_loopback(url):
    """Whether `url` names this machine's loopback interface, judged from the URL alone: the name
    `localhost`, or an IPv4 or IPv6 loopback literal (127.0.0.0/8, ::1, ::ffff:127.x). Any other
    name is not loopback, even one that resolves there, since what it resolves to can change
    between this check and the connection."""
    host = urlsplit(url).hostname  # lower-cased, IPv6 brackets removed
    if not host:
        return False
    if host == "localhost":
        return True
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        return False
    mapped = getattr(address, "ipv4_mapped", None)
    return (mapped or address).is_loopback


def _origin(url):
    parts = urlsplit(url)
    return f"{parts.scheme}://{parts.netloc.rpartition('@')[2]}"


def _token():
    global _resolved
    if _resolved is None:
        _resolved = resolve()
        print(f"memory-server auth: {_resolved[1]}", file=sys.stderr, flush=True)
    return _resolved


def authorization(url):
    """The header dict for a request to `url`: the one decision about which credential goes to
    which origin. {} under MEMORY_AUTH=none, and for a found token and a non-loopback URL.
    Raises InsecureTransport, before anything is sent, for any token and a plain-http URL whose
    host is not loopback."""
    token, where, named = _token()
    if token is None:
        return {}
    loopback = is_loopback(url)
    if not named and not loopback:
        origin = _origin(url)
        if origin not in _withheld_reported:
            _withheld_reported.add(origin)
            print(f"memory-server auth: {_withheld(url)}", file=sys.stderr, flush=True)
        return {}
    if not loopback and urlsplit(url).scheme.lower() != "https":
        raise InsecureTransport(
            f"not sending the memory-server API token ({where}) to {_origin(url)}: it is plain http to a"
            " host that is not loopback, so the token would cross the network readable by anyone on"
            " the path. Use the server's https URL, or a loopback tunnel to it. Nothing was sent.")
    return {"Authorization": f"Bearer {token}"}


def _withheld(url):
    return (f"the {_resolved[1]} was not sent to {_origin(url)}: a token file the harness finds on its"
            " own is a local server's, and that host is not loopback; name the remote server's token"
            " with MEMORY_TOKEN_FILE or MEMORY_TOKEN")


def request(method, url, **kwargs):
    """Every harness request to the memory-server: `requests.<method>` with the header
    `authorization(url)` allows, merged over any `headers` given, and redirects never followed."""
    headers = dict(kwargs.pop("headers", None) or {})
    headers.update(authorization(url))
    kwargs.pop("allow_redirects", None)
    response = getattr(requests, method.lower())(url, headers=headers, allow_redirects=False, **kwargs)
    if response.status_code in _REDIRECTS:
        location = response.headers.get("Location")
        raise Redirected(
            f"the memory-server at {_origin(url)} answered HTTP {response.status_code}, a redirect"
            + (f" to {location}" if location else "")
            + ". The harness does not follow redirects, so a request and its token go only to the"
            " server named; point the harness at the server itself.")
    return response


def principal_request(method, port, path, token, *, body=None, timeout=120, with_headers=False):
    """Use a caller-created principal against its local test server, without global token lookup.

    The destination is fixed to 127.0.0.1; only an origin-form path and a port are accepted.
    This does not follow redirects, consult environment credentials, or mutate the shared token.
    Return the raw status/body so conformance callers can retain refused requests too; with
    ``with_headers=True`` also the response headers, as a dict with lower-case names.
    """
    if not isinstance(port, int) or isinstance(port, bool) or not 1 <= port <= 65535:
        raise ValueError("principal test request requires a valid local port")
    if not path.startswith("/") or path.startswith("//") or any(c in path for c in "\r\n"):
        raise ValueError("principal test request requires an origin-form path")
    with contextlib.closing(http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)) as connection:
        headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
        connection.request(method, path, body=body, headers=headers)
        response = connection.getresponse()
        status, raw = response.status, response.read()
        received = {name.lower(): value for name, value in response.getheaders()}
    if status in _REDIRECTS:
        # Do not echo a server-controlled Location, which may contain a credential.
        raise Redirected("the local principal test server answered with a redirect; nothing was forwarded")
    return (status, raw, received) if with_headers else (status, raw)


def get(url, **kwargs):
    return request("GET", url, **kwargs)


def post(url, **kwargs):
    return request("POST", url, **kwargs)


def delete(url, **kwargs):
    return request("DELETE", url, **kwargs)


def source(url=None):
    """Where the token came from, for a result record or a 401 message; never the token. Given a
    URL the token was withheld from, says so."""
    token, where, named = _token()
    if url is not None and token is not None and not named and not is_loopback(url):
        return f"{where}; {_withheld(url)}"
    return where


def reset():
    """Forget the resolved token, so the next request resolves it again (for the self-checks)."""
    global _resolved
    _resolved = None
    _withheld_reported.clear()
