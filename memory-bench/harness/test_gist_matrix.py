"""The published matrix exporter must never silently shorten or reshape an input."""
import hashlib
import struct
import tempfile
import unittest
from pathlib import Path
import gist_matrix as m


class MatrixExportTest(unittest.TestCase):
    def test_native_bytes_follow_the_declared_little_endian_header(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'matrix.bin'
            data = struct.pack('<6f', 1, -2, 3, 4, 5, 6)
            manifest = m.export_chunks(path, 2, 3, [data[:12], data[12:]])
            self.assertEqual(path.read_bytes(), struct.pack('<4I', 0x4D564543, 1, 2, 3) + data)
            self.assertEqual(manifest['sha256'], hashlib.sha256(path.read_bytes()).hexdigest())
            self.assertEqual(manifest['bytes'], 40)

    def test_short_extra_and_partial_rows_are_refused(self):
        for data in [bytes(12), bytes(36), bytes(23)]:
            with self.subTest(size=len(data)), tempfile.TemporaryDirectory() as tmp:
                with self.assertRaises(ValueError):
                    m.export_chunks(Path(tmp) / 'bad.bin', 2, 3, [data])

    def test_a_previous_export_is_never_overwritten(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'matrix.bin'
            path.write_bytes(b'previous')
            with self.assertRaises(FileExistsError):
                m.export_chunks(path, 1, 2, [bytes(8)])
            self.assertEqual(path.read_bytes(), b'previous')
