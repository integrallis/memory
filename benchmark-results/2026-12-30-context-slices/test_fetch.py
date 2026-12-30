"""Control corruption and unsafe archive entries without fetching the network."""
import hashlib
import io
from pathlib import Path
import tarfile
import tempfile
import unittest
from fetch_data import extract, fetch


class FetchTest(unittest.TestCase):
    def test_bad_cache_is_not_overwritten(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'cache'
            target.write_bytes(b'wrong')
            with self.assertRaisesRegex(ValueError, 'digest mismatch'):
                fetch(target, 'https://unused.invalid', '0' * 64, 10)
            self.assertEqual(target.read_bytes(), b'wrong')

    def test_extracts_only_one_exact_regular_member(self):
        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp) / 'input.tar.gz'
            body = b'{}'
            digest = hashlib.sha256(body).hexdigest()
            for mode in ('regular', 'symlink', 'duplicate', 'wrong-size'):
                with self.subTest(mode=mode):
                    with tarfile.open(archive, 'w:gz') as tar:
                        entry = tarfile.TarInfo('wanted.json')
                        entry.size = len(body)
                        if mode == 'symlink':
                            entry.type = tarfile.SYMTYPE
                            entry.linkname = '../../outside'
                        tar.addfile(entry, io.BytesIO(body))
                        if mode == 'duplicate':
                            tar.addfile(entry, io.BytesIO(body))
                        extra = tarfile.TarInfo('../../outside')
                        extra.size = len(body)
                        tar.addfile(extra, io.BytesIO(body))
                    target = Path(tmp) / mode
                    if mode == 'regular':
                        extract(archive, target, 'wanted.json', digest, len(body))
                        self.assertEqual(target.read_bytes(), body)
                        self.assertFalse((Path(tmp) / 'outside').exists())
                    else:
                        with self.assertRaises(ValueError):
                            extract(archive, target, 'wanted.json', digest, 3 if mode == 'wrong-size' else 2)
                        self.assertFalse(target.exists())


if __name__ == '__main__':
    unittest.main()
