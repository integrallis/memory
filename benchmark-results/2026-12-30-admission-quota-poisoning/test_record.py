import copy
import json
import shutil
import tempfile
import unittest
from pathlib import Path
import verify_record as v


class EvidenceIntegrityTest(unittest.TestCase):
    def test_record_is_complete_and_unchanged(self):
        v.verify()

    def test_changed_observation_or_manifest_is_refused(self):
        for name in ['status.json', 'publication.json']:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as tmp:
                target = Path(tmp) / 'preflight'
                shutil.copytree(v.HERE / 'preflight', target)
                (target / name).write_text('{}\n')
                with self.assertRaises(ValueError): v.publication(target, v.MANIFESTS['preflight'])

    def test_extra_or_missing_evidence_is_refused(self):
        for extra in [True, False]:
            with self.subTest(extra=extra), tempfile.TemporaryDirectory() as tmp:
                target = Path(tmp) / 'preflight'
                shutil.copytree(v.HERE / 'preflight', target)
                if extra: (target / 'extra.json').write_text('{}')
                else: (target / 'status.json').unlink()
                with self.assertRaises(ValueError): v.publication(target, v.MANIFESTS['preflight'])

    def test_source_artifact_and_protocol_cannot_be_relabelled(self):
        value = json.loads((v.HERE / 'raw/receipt.json').read_text())
        for name in ['sourceCommit', 'bootJarSha256', 'protocolSha256', 'instrumentSha256', 'sharedInstrumentSha256']:
            changed = copy.deepcopy(value); changed[name] = '0' * 64
            with self.subTest(name=name), self.assertRaises(ValueError):
                v.receipt(changed, 'raw', v.digest(v.HERE / 'PROTOCOL.md'))


if __name__ == '__main__': unittest.main()
