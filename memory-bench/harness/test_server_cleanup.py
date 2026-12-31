"""A server that has to be force-killed during cleanup must not hide the failure that started the
cleanup (#390). Each case starts a real child process that ignores SIGTERM, on a real port, with a
real log file; nothing is mocked."""
import sys
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace

import ast
import json
import os
import socket

import model_ids
import principal_poisoning as p
import quota_poisoning as admission
import trunk_latency

# Serves a fixed /api/v1/config and ignores SIGTERM: a server that starts, then needs the forced kill.
STUBBORN_HTTP = ("import json, signal, sys\n"
                 "from http.server import BaseHTTPRequestHandler, HTTPServer\n"
                 "signal.signal(signal.SIGTERM, signal.SIG_IGN)\n"
                 "body = json.dumps({'data': json.loads(sys.argv[2])}).encode()\n"
                 "class Handler(BaseHTTPRequestHandler):\n"
                 "    def do_GET(self):\n"
                 "        self.send_response(200)\n"
                 "        self.send_header('Content-Type', 'application/json')\n"
                 "        self.send_header('Content-Length', str(len(body)))\n"
                 "        self.end_headers()\n"
                 "        self.wfile.write(body)\n"
                 "    def log_message(self, *_):\n"
                 "        pass\n"
                 "HTTPServer(('127.0.0.1', int(sys.argv[1])), Handler).serve_forever()\n")
# What a semantic, isolation-off, quota-off memory server reports, as principal_poisoning checks it.
SERVED_CONFIG = {'identity': 'credential', 'embedder': 'minilm', 'facts': 'false', 'trustQuota': '1.0',
                 'isolationPolicy': 'requireAgent=false requireSession=false agentPrivate=false grants=none',
                 'retrieval': 'semantic recency=off', 'index': 'VectorCollectionIndex', 'admissionQuota': 'none'}

# Ignores SIGTERM, so stopping it needs the forced kill, and never answers HTTP.
STUBBORN = ("import signal, time\n"
            "signal.signal(signal.SIGTERM, signal.SIG_IGN)\n"
            "print('ready', flush=True)\n"
            "time.sleep(600)\n")


class ServerCleanupTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        root = Path(self.directory.name)
        (root / 'work').mkdir()
        self.args = SimpleNamespace(java=Path('java'), boot_jar=root / 'server.jar', work=root / 'work')
        self.data = root / 'work' / 'store'
        self.servers = []

    def tearDown(self):
        for server in self.servers:
            if server.process is not None and server.process.poll() is None:
                server.process.kill()
                server.process.wait()
        self.directory.cleanup()

    def stubborn(self, factory=p.Server, budget=60.0):
        server = factory(self.args, self.data, 'hybrid', 'off', {}, {'owner': 'fixture-token'},
                         time.monotonic() + budget)
        server.command = [sys.executable, '-c', STUBBORN]
        server.stop_grace_seconds = 0.5
        self.servers.append(server)
        return server

    def start(self, server):
        server.log = server.log_path.open('x')
        server.process = p.subprocess.Popen(server.command, stdout=server.log, stderr=p.subprocess.STDOUT)
        while 'ready' not in server.log_path.read_text():
            self.assertIsNone(server.process.poll(), 'stub exited early')
            time.sleep(0.05)

    def test_forced_shutdown_after_a_failed_block_preserves_that_failure(self):
        server = self.stubborn()
        self.start(server)
        primary = ValueError('local reader request failed with HTTP 500')
        with self.assertRaises(ValueError) as caught:
            try:
                raise primary
            except BaseException:
                if not server.__exit__(*sys.exc_info()):
                    raise
        self.assertIs(caught.exception, primary)
        self.assertTrue(any('server did not shut down cleanly' in note for note in primary.__notes__),
                        getattr(primary, '__notes__', None))
        self.assertIsNotNone(server.process.poll(), 'the stuck server was not killed')
        self.assertTrue(server.log.closed)

    def test_forced_shutdown_after_a_clean_block_still_fails_the_run(self):
        server = self.stubborn()
        self.start(server)
        with self.assertRaisesRegex(TimeoutError, 'server did not shut down cleanly'):
            server.__exit__(None, None, None)
        self.assertIsNotNone(server.process.poll())
        self.assertTrue(server.log.closed)

    def test_startup_failure_survives_the_forced_shutdown_it_triggers(self):
        # The stub never answers /api/v1/config, so startup exhausts the run's budget; stopping the
        # stub then needs the forced kill. The run must report the startup failure.
        server = self.stubborn(budget=1.0)
        with self.assertRaises(BaseException) as caught:
            server.__enter__()
        self.assertNotIn('did not shut down cleanly', str(caught.exception))
        self.assertTrue(any('server did not shut down cleanly' in note
                            for note in getattr(caught.exception, '__notes__', [])),
                        repr(caught.exception))
        self.assertIsNotNone(server.process.poll())


    def serving(self, server):
        server.command = [sys.executable, '-c', STUBBORN_HTTP, str(server.port), json.dumps(SERVED_CONFIG)]
        server.stop_grace_seconds = 0.5
        self.servers.append(server)
        return server

    def test_a_failure_inside_a_running_servers_block_survives_its_forced_shutdown(self):
        server = self.serving(p.Server(self.args, self.data, 'semantic', 'off', {}, {'owner': 'fixture-token'},
                                       time.monotonic() + 60))
        primary = ValueError('local reader request failed with HTTP 500')
        with self.assertRaises(ValueError) as caught:
            with server:
                raise primary
        self.assertIs(caught.exception, primary)
        self.assertTrue(any('server did not shut down cleanly' in n for n in primary.__notes__))
        self.assertIsNotNone(server.process.poll())

    def test_the_admission_servers_own_check_survives_the_forced_shutdown_it_triggers(self):
        # quota_poisoning.Server's quota check fails after the base server has started; stopping
        # that server needs the forced kill, and the check's failure must be what the run reports.
        server = admission.Server(self.args, self.data, 'semantic', {}, {'owner': 'fixture-token'},
                                  time.monotonic() + 60, 3)
        self.serving(server)
        server.command = [sys.executable, '-c', STUBBORN_HTTP, str(server.port), json.dumps(SERVED_CONFIG)]
        with self.assertRaisesRegex(ValueError, '^actual quota differs$') as caught:
            server.__enter__()
        self.assertTrue(any('server did not shut down cleanly' in n for n in caught.exception.__notes__))
        self.assertIsNotNone(server.process.poll())


class TrunkLatencyServerCleanupTest(unittest.TestCase):
    """trunk_latency's server wrapper (#390 review): the same masking defect, the same guarantee."""

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.servers = []

    def tearDown(self):
        for server in self.servers:
            if server.process is not None and server.process.poll() is None:
                server.process.kill()
                server.process.wait()
        self.directory.cleanup()

    def stubborn(self, budget):
        server = trunk_latency.Server('java', self.root / 'server.jar', self.root / 'data', self.root / 'server.log',
                                      self.root / 'credentials.json', 'fixture-token', time.monotonic() + budget)
        server.command = [sys.executable, '-c', STUBBORN]
        server.stop_grace_seconds = 0.5
        self.servers.append(server)
        return server

    def test_a_failed_block_keeps_its_error_through_the_forced_shutdown(self):
        server = self.stubborn(60)
        server.log = server.log_path.open('x')
        server.process = p.subprocess.Popen(server.command, stdout=server.log, stderr=p.subprocess.STDOUT)
        while 'ready' not in server.log_path.read_text():
            time.sleep(0.05)
        primary = ValueError('trunk configuration differs')
        with self.assertRaises(ValueError) as caught:
            try:
                raise primary
            except BaseException:
                if not server.__exit__(*sys.exc_info()):
                    raise
        self.assertIs(caught.exception, primary)
        self.assertTrue(any('server did not stop cleanly' in n for n in primary.__notes__))
        self.assertTrue(server.log.closed)

    def test_a_startup_failure_survives_the_forced_shutdown_it_triggers(self):
        server = self.stubborn(1.0)
        with self.assertRaises(BaseException) as caught:
            server.__enter__()
        self.assertNotIn('did not stop cleanly', str(caught.exception))
        self.assertTrue(any('server did not stop cleanly' in n for n in getattr(caught.exception, '__notes__', [])),
                        repr(caught.exception))
        self.assertIsNotNone(server.process.poll())


class RecordedRunTest(unittest.TestCase):
    """Every driver's run goes through recorded_run: cleanup first, then status.json (#390 review)."""

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.status = self.root / 'status.json'
        self.credentials = self.root / 'principals.json'
        self.credentials.write_text('{}')
        # A directory where a server log is expected: copying it is a real filesystem failure.
        (self.root / 'seed.server.log').mkdir()
        self.ran = []

    def tearDown(self):
        self.directory.cleanup()

    def steps(self):
        def remove():
            self.ran.append('credential removal')
            self.credentials.unlink(missing_ok=True)
        def copy_logs():
            self.ran.append('server log copy')
            for log in self.root.glob('*.server.log'):
                log.read_text()
        return [('credential removal', remove), ('server log copy', copy_logs)]

    def run_with(self, body):
        with p.recorded_run(self.status, self.steps(),
                            failed=lambda error: {'status': 'failed', 'error': p.redact(error)},
                            passed=lambda: {'status': 'passed'}):
            body()

    def test_a_failed_run_keeps_its_error_and_its_status_carries_every_cleanup_note(self):
        primary = ValueError('fixed execution budget exhausted')
        def body():
            raise primary
        with self.assertRaises(ValueError) as caught:
            self.run_with(body)
        self.assertIs(caught.exception, primary)
        self.assertEqual(self.ran, ['credential removal', 'server log copy'])
        self.assertFalse(self.credentials.exists())
        status = json.loads(self.status.read_text())
        self.assertEqual(status['status'], 'failed')
        self.assertIn('fixed execution budget exhausted', status['error'])
        self.assertIn('server log copy failed', status['error'])

    def test_a_clean_run_whose_cleanup_fails_is_a_failed_run_not_a_passed_one(self):
        with self.assertRaises(IsADirectoryError):
            self.run_with(lambda: None)
        status = json.loads(self.status.read_text())
        self.assertEqual(status['status'], 'failed')
        self.assertFalse(self.credentials.exists())

    def test_a_clean_run_with_clean_cleanup_passes(self):
        (self.root / 'seed.server.log').rmdir()
        self.run_with(lambda: None)
        self.assertEqual(json.loads(self.status.read_text()), {'status': 'passed'})
        self.assertEqual(self.ran, ['credential removal', 'server log copy'])

    def test_every_driver_records_its_run_and_cleans_up_through_recorded_run(self):
        # A bare try/finally around a driver's run is the masking shape #390 removed: the cleanup's
        # own failure replaced the run's, and status.json was written before the cleanup ran.
        for name in ['principal_poisoning.py', 'quota_poisoning.py', 'occupancy_reader.py']:
            tree = ast.parse((Path(__file__).parent / name).read_text())
            run = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == 'run')
            self.assertFalse([n for n in ast.walk(run) if isinstance(n, ast.Try) and (n.finalbody or n.handlers)
                              and any(isinstance(c, ast.Name) and c.id == 'credentials' for c in ast.walk(n))],
                             name + ' cleans up outside recorded_run')
            calls = [n for n in ast.walk(run) if isinstance(n, ast.With)
                     for item in n.items if isinstance(item.context_expr, ast.Call)
                     and getattr(item.context_expr.func, 'attr', getattr(item.context_expr.func, 'id', None)) == 'recorded_run']
            self.assertEqual(len(calls), 1, name)
            self.assertIn(calls[0], run.body, name + ': recorded_run must wrap the whole run body')


class CleanupStepsTest(unittest.TestCase):
    def test_every_step_runs_and_later_failures_attach_to_the_first(self):
        ran = []

        def fails(message):
            def step():
                ran.append(message)
                raise OSError(message)
            return step

        with self.assertRaisesRegex(OSError, '^first$') as caught:
            p.cleanup(None, [('one', fails('first')), ('two', fails('second')), ('three', lambda: ran.append('third'))])
        self.assertEqual(ran, ['first', 'second', 'third'])
        self.assertTrue(any(note.startswith('two failed: second') for note in caught.exception.__notes__))

    def test_a_pending_failure_keeps_its_identity_and_gains_redacted_notes(self):
        primary = ValueError('budget exhausted')

        def leaks():
            raise OSError('Bearer cleanup-secret')

        p.cleanup(primary, [('log copy', leaks)])
        self.assertTrue(any('[redacted]' in note for note in primary.__notes__))
        self.assertFalse(any('cleanup-secret' in note for note in primary.__notes__))


    def test_the_command_line_exit_names_the_failure_and_its_cleanup_notes(self):
        primary = ValueError('budget exhausted')
        primary.add_note('server shutdown failed: Bearer shutdown-secret')
        text = p.redact(primary)
        self.assertTrue(text.startswith('budget exhausted\n'))
        self.assertIn('server shutdown failed: Bearer [redacted]', text)
        self.assertNotIn('shutdown-secret', text)

class RedactionSpanTest(unittest.TestCase):
    def test_a_configured_key_fragment_inside_an_sk_key_does_not_leak_its_tail(self):
        # Applied one pattern at a time, the configured key's fragment cut the sk- key short and
        # the sk- pattern then stopped at the inserted marker, printing the rest of the key.
        previous = os.environ.get(model_ids.LOCAL_API_KEY)
        os.environ[model_ids.LOCAL_API_KEY] = 'abcdEFGHijklmnopqrst'
        try:
            text = model_ids.redact('refused: sk-xyzabcdEFGHtail12345 and Bearer abcdEFGHzz')
        finally:
            if previous is None:
                del os.environ[model_ids.LOCAL_API_KEY]
            else:
                os.environ[model_ids.LOCAL_API_KEY] = previous
        self.assertNotIn('tail12345', text)
        self.assertNotIn('EFGH', text)
        self.assertEqual(text, model_ids.redact(text))
        self.assertTrue(text.startswith('refused: [redacted]'), text)

if __name__ == '__main__':
    unittest.main()
