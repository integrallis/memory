"""Which credential the harness sends to which server (#315, the harness side of #253).

The token files the harness finds on its own (`~/.memory/token`, `MEMORY_DATA_DIR/token`) are a
local server's credential: they go to a loopback server only (`localhost`, `127.0.0.0/8`, `[::1]`,
judged from the URL without a DNS lookup). A token the caller names (`MEMORY_TOKEN`,
`MEMORY_TOKEN_FILE`) goes to the server named, over https when that server is not loopback; plain
http to a non-loopback host is refused before anything is sent. No redirect is followed.

Every case observes the `Authorization` header a stand-in HTTP server actually received. The
"remote" stand-ins listen on one of this machine's non-loopback IPv4 addresses, as another host
would; the https one serves a certificate made for that address with `openssl`. When the machine
has no such address the remote cases are skipped with that reason, unless
HARNESS_REQUIRE_REMOTE=1 (set in CI), where a skip would hide that they never ran, so they fail.

    python -m pytest -v -rs test_server_auth_scope.py
"""

import ipaddress
import os
import shutil
import socket
import ssl
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest

import server_auth

FOUND_TOKEN = "found-local-token-0123456789abcdef0123"
NAMED_TOKEN = "named-remote-token-0123456789abcdef0123"
NONE = "<no Authorization header>"
HARNESS = Path(__file__).resolve().parent


class StandIn(ThreadingHTTPServer):
    """An HTTP(S) server that records the Authorization header of every request it receives, and
    answers 200, or a 307 to `redirect_to` when that is set."""

    daemon_threads = True

    def __init__(self, host, tls=None, redirect_to=None):
        family = socket.AF_INET6 if ":" in host else socket.AF_INET
        self.address_family = family
        self.received = []
        self.redirect_to = redirect_to
        super().__init__((host, 0), _Recorder)
        if tls is not None:
            self.socket = tls.wrap_socket(self.socket, server_side=True)
        self.scheme = "https" if tls is not None else "http"
        self.host = host
        self.thread = threading.Thread(target=self.serve_forever, daemon=True)
        self.thread.start()

    def url(self, path="/api/v1/config"):
        host = f"[{self.host}]" if ":" in self.host else self.host
        return f"{self.scheme}://{host}:{self.server_address[1]}{path}"

    def close(self):
        self.shutdown()
        self.server_close()


class _Recorder(BaseHTTPRequestHandler):
    def _answer(self):
        self.server.received.append(self.headers.get("Authorization", NONE))
        if self.server.redirect_to:
            self.send_response(307)
            self.send_header("Location", self.server.redirect_to)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        body = b'{"success":true,"data":{}}'
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    do_GET = do_POST = do_DELETE = _answer

    def log_message(self, *_):
        pass


def _non_loopback_ipv4():
    """One of this machine's own non-loopback IPv4 addresses that a server can bind, or None."""
    candidates = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
            probe.connect(("192.0.2.1", 9))  # TEST-NET-1; a UDP connect sends nothing
            candidates.append(probe.getsockname()[0])
    except OSError:
        pass
    try:
        candidates += [info[4][0] for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET)]
    except OSError:
        pass
    for address in candidates:
        ip = ipaddress.ip_address(address)
        if ip.is_loopback or ip.is_unspecified:
            continue
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as bound:
                bound.bind((address, 0))
            return address
        except OSError:
            continue
    return None


REMOTE = _non_loopback_ipv4()


def _need_remote():
    if REMOTE is None:
        reason = "this machine has no bindable non-loopback IPv4 address, so no stand-in can play a remote server"
        if os.environ.get("HARNESS_REQUIRE_REMOTE") == "1":
            pytest.fail(f"HARNESS_REQUIRE_REMOTE=1 but {reason}")
        pytest.skip(reason)
    return REMOTE


@pytest.fixture
def env(monkeypatch, tmp_path):
    """A clean token environment: no MEMORY_* variables, no proxies, a HOME of our own, and the
    module's cached resolution cleared. Returns the home directory."""
    for name in list(os.environ):
        if name.startswith("MEMORY_") or name.lower() in ("http_proxy", "https_proxy", "all_proxy", "no_proxy"):
            monkeypatch.delenv(name, raising=False)
    home = tmp_path / "home"
    home.mkdir()
    monkeypatch.setenv("HOME", str(home))
    monkeypatch.setattr(Path, "home", classmethod(lambda cls: home))
    server_auth.reset()
    yield home
    server_auth.reset()


def _found_token(home):
    (home / ".memory").mkdir()
    (home / ".memory" / "token").write_text(FOUND_TOKEN + "\n")


def _named_file(tmp_path):
    path = tmp_path / "named-token"
    path.write_text(NAMED_TOKEN + "\n")
    return path


@pytest.fixture
def servers():
    started = []

    def start(host, **kwargs):
        server = StandIn(host, **kwargs)
        started.append(server)
        return server

    yield start
    for server in started:
        server.close()


@pytest.fixture(scope="module")
def remote_tls(tmp_path_factory):
    """A server TLS context and a CA file for a certificate issued to REMOTE's IP address."""
    address = _need_remote()
    openssl = shutil.which("openssl")
    if openssl is None:
        if os.environ.get("HARNESS_REQUIRE_REMOTE") == "1":
            pytest.fail("HARNESS_REQUIRE_REMOTE=1 but openssl is not on PATH, so no https stand-in")
        pytest.skip("openssl is not on PATH, so no certificate for the https stand-in")
    directory = tmp_path_factory.mktemp("tls")
    key, cert = directory / "key.pem", directory / "cert.pem"
    subprocess.run([openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-keyout", str(key), "-out", str(cert), "-subj", f"/CN={address}",
                    "-addext", f"subjectAltName=IP:{address}",
                    "-addext", "basicConstraints=critical,CA:TRUE",
                    "-addext", "keyUsage=critical,digitalSignature,keyCertSign"],
                   check=True, capture_output=True)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)
    return context, str(cert)


# --- which hosts are loopback, from the URL alone -------------------------------------------------

@pytest.mark.parametrize("url,loopback", [
    ("http://localhost:8080/x", True),
    ("http://LOCALHOST:8080", True),
    ("http://127.0.0.1:8080", True),
    ("http://127.200.3.4", True),
    ("http://[::1]:8080/api", True),
    ("http://[::ffff:127.0.0.1]:8080", True),
    ("https://localhost.example.com", False),   # a name, not loopback, whatever it resolves to
    ("http://127.0.0.1.nip.io", False),
    ("http://localhost.", False),
    ("http://10.0.0.5:8080", False),
    ("http://[::2]", False),
    ("http://0.0.0.0:8080", False),
    ("http:///nohost", False),
])
def test_loopback_is_judged_from_the_url_without_dns(url, loopback, monkeypatch):
    def no_dns(*_args, **_kwargs):
        raise AssertionError("is_loopback must not resolve names")
    monkeypatch.setattr(socket, "getaddrinfo", no_dns)
    monkeypatch.setattr(socket, "gethostbyname", no_dns)
    assert server_auth.is_loopback(url) is loopback


# --- a token file the harness finds on its own: loopback only ---------------------------------------

def test_found_token_goes_to_a_loopback_server(env, servers):
    _found_token(env)
    server = servers("127.0.0.1")
    assert server_auth.request("GET", server.url()).status_code == 200
    assert server.received == [f"Bearer {FOUND_TOKEN}"]


def test_found_token_goes_to_localhost_by_name(env, servers):
    _found_token(env)
    server = servers("127.0.0.1")
    url = server.url().replace("127.0.0.1", "localhost")
    assert server_auth.request("GET", url).status_code == 200
    assert server.received == [f"Bearer {FOUND_TOKEN}"]


def test_found_token_goes_to_ipv6_loopback(env, servers):
    _found_token(env)
    try:
        server = servers("::1")
    except OSError as error:
        pytest.skip(f"this machine cannot bind [::1]: {error}")
    assert server_auth.request("GET", server.url()).status_code == 200
    assert server.received == [f"Bearer {FOUND_TOKEN}"]


def test_found_token_is_withheld_from_a_remote_http_server(env, servers, capsys):
    _found_token(env)
    server = servers(_need_remote())
    assert server_auth.request("GET", server.url()).status_code == 200
    assert server.received == [NONE]
    assert "not loopback" in server_auth.source(server.url())
    assert FOUND_TOKEN not in capsys.readouterr().err + server_auth.source(server.url())


def test_found_token_is_withheld_from_a_remote_https_server(env, servers, remote_tls):
    _found_token(env)
    context, ca = remote_tls
    server = servers(_need_remote(), tls=context)
    assert server_auth.request("GET", server.url(), verify=ca).status_code == 200
    assert server.received == [NONE]


def test_data_dir_token_is_found_not_named(env, servers, tmp_path, monkeypatch):
    data = tmp_path / "data"
    data.mkdir()
    (data / "token").write_text(FOUND_TOKEN)
    monkeypatch.setenv("MEMORY_DATA_DIR", str(data))
    local = servers("127.0.0.1")
    remote = servers(_need_remote())
    server_auth.request("GET", local.url())
    server_auth.request("GET", remote.url())
    assert local.received == [f"Bearer {FOUND_TOKEN}"]
    assert remote.received == [NONE]


# --- a token the caller names: the named server, never over plain http off the machine -------------

@pytest.mark.parametrize("how", ["MEMORY_TOKEN", "MEMORY_TOKEN_FILE"])
def test_named_token_goes_to_a_remote_https_server(how, env, servers, remote_tls, tmp_path, monkeypatch):
    _found_token(env)  # present, and outranked by the named token
    monkeypatch.setenv(how, NAMED_TOKEN if how == "MEMORY_TOKEN" else str(_named_file(tmp_path)))
    context, ca = remote_tls
    server = servers(_need_remote(), tls=context)
    assert server_auth.request("POST", server.url(), json={}, verify=ca).status_code == 200
    assert server.received == [f"Bearer {NAMED_TOKEN}"]


@pytest.mark.parametrize("how", ["MEMORY_TOKEN", "MEMORY_TOKEN_FILE"])
def test_named_token_over_plain_http_to_a_remote_host_is_refused_before_sending(
        how, env, servers, tmp_path, monkeypatch, capsys):
    monkeypatch.setenv(how, NAMED_TOKEN if how == "MEMORY_TOKEN" else str(_named_file(tmp_path)))
    server = servers(_need_remote())
    with pytest.raises(server_auth.InsecureTransport) as refusal:
        server_auth.request("GET", server.url())
    assert server.received == [], "nothing may reach the server"
    assert "plain http" in str(refusal.value)
    assert NAMED_TOKEN not in str(refusal.value) + capsys.readouterr().err


def test_named_token_goes_to_a_loopback_http_server(env, servers, monkeypatch):
    monkeypatch.setenv("MEMORY_TOKEN", NAMED_TOKEN)
    server = servers("127.0.0.1")
    server_auth.request("DELETE", server.url())
    assert server.received == [f"Bearer {NAMED_TOKEN}"]


# --- redirects are never followed with the token ----------------------------------------------------

def test_a_redirect_to_another_origin_is_not_followed(env, servers, monkeypatch):
    monkeypatch.setenv("MEMORY_TOKEN", NAMED_TOKEN)
    elsewhere = servers(_need_remote())
    redirecting = servers("127.0.0.1", redirect_to=elsewhere.url())
    with pytest.raises(server_auth.Redirected) as stop:
        server_auth.request("GET", redirecting.url())
    assert redirecting.received == [f"Bearer {NAMED_TOKEN}"]
    assert elsewhere.received == [], "the redirect target must never be contacted"
    assert elsewhere.url() in str(stop.value)
    assert NAMED_TOKEN not in str(stop.value)


def test_a_redirect_on_the_same_host_is_not_followed_either(env, servers):
    _found_token(env)
    target = servers("127.0.0.1")
    redirecting = servers("127.0.0.1", redirect_to=target.url())
    with pytest.raises(server_auth.Redirected):
        server_auth.request("POST", redirecting.url(), json={})
    assert target.received == []


# --- the opt-out, and the one path every harness request takes --------------------------------------

def test_auth_none_sends_no_header_anywhere(env, servers, monkeypatch):
    _found_token(env)
    monkeypatch.setenv("MEMORY_AUTH", "none")
    server = servers("127.0.0.1")
    server_auth.request("GET", server.url())
    assert server.received == [NONE]


def test_explicit_principals_are_local_and_do_not_use_environment_tokens(env, servers, monkeypatch):
    monkeypatch.setenv("MEMORY_TOKEN", NAMED_TOKEN)
    server = servers("127.0.0.1")
    for token in ("principal-owner", "principal-hostile", "principal-victim"):
        status, body = server_auth.principal_request("POST", server.server_address[1],
                                                     "/api/v1/memories", token, body=b"{}")
        assert status == 200 and body == b'{"success":true,"data":{}}'
    assert server.received == ["Bearer principal-owner", "Bearer principal-hostile", "Bearer principal-victim"]
    assert server_auth._resolved is None


def test_explicit_principal_never_follows_a_redirect(env, servers):
    target = servers("127.0.0.1")
    redirecting = servers("127.0.0.1", redirect_to=target.url("/principal-secret"))
    with pytest.raises(server_auth.Redirected) as stop:
        server_auth.principal_request("GET", redirecting.server_address[1], "/api/v1/config", "principal-secret")
    assert redirecting.received == ["Bearer principal-secret"]
    assert target.received == []
    assert "principal-secret" not in str(stop.value)


@pytest.mark.parametrize("path", ["https://example.test/", "//example.test/", "/a\r\nb"])
def test_explicit_principal_rejects_non_origin_paths_before_connecting(path, monkeypatch):
    def unexpected(*args, **kwargs):
        pytest.fail("invalid target attempted a connection")
    monkeypatch.setattr(server_auth.http.client, "HTTPConnection", unexpected)
    with pytest.raises(ValueError, match="origin-form"):
        server_auth.principal_request("GET", 1234, path, "principal-secret")


def test_every_harness_request_to_the_server_goes_through_server_auth():
    """No harness script builds its own memory-server Authorization header or reads the token file:
    server_auth owns both token discovery and the fixed-loopback ephemeral-principal path."""
    offenders = []
    for script in sorted(list(HARNESS.glob("*.py")) + list((HARNESS.parent / "vps").glob("*.py"))):
        # The self-checks exercise these on purpose; every other script is a client of the server.
        if script.name == "server_auth.py" or script.name.startswith(("check_", "test_")):
            continue
        text = script.read_text(encoding="utf-8")
        for needle in ("server_auth.headers(", "server_auth.resolve(", ".memory/token", '".memory"',
                       "'.memory'", "MEMORY_TOKEN", "MEMORY_DATA_DIR"):
            if needle in text:
                offenders.append(f"{script.name}: {needle}")
        # The only other Authorization header in the harness is a model vendor's API key.
        if "Authorization" in text and script.name != "extract_claim_graph.py":
            offenders.append(f"{script.name}: builds an Authorization header")
    assert not offenders, offenders
