"""A server that has to be force-killed during cleanup must not hide the failure that started the
cleanup (#390). Each case starts a real child process that ignores SIGTERM, on a real port, with a
real log file; nothing is mocked."""
import sys
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace

import principal_poisoning as p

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

if __name__ == '__main__':
    unittest.main()
