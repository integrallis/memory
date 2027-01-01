"""Derive the relation inventory from MQuAKE-CF-3k-v2's published rewrites (#53). No inference.

Usage: python3 inventory.py <MQuAKE-CF-3k-v2.json>  -> writes mquake-relations.json beside this file.
Source: github.com/princeton-nlp/MQuAKE @ fb43dadc2d8cd19d08ce81c63d957b59deb3f3cd,
datasets/MQuAKE-CF-3k-v2.json, SHA-256 f82091cbb668cef8f2537f79f1768af1840184450b347ff8c344336090ddc71e,
MIT licence (Copyright (c) 2023 Princeton Natural Language Processing). Each case's
requested_rewrite names a Wikidata relation_id and the cloze prompt the dataset states it with.
"""
import hashlib
import json
import sys
from pathlib import Path

SOURCE_SHA256 = 'f82091cbb668cef8f2537f79f1768af1840184450b347ff8c344336090ddc71e'


def inventory(cases):
    prompts = {}
    for case in cases:
        for rewrite in case.get('requested_rewrite', []):
            prompts.setdefault(rewrite['relation_id'], set()).add(rewrite['prompt'])
    return {relation: sorted(found) for relation, found in sorted(prompts.items())}


if __name__ == '__main__':
    raw = Path(sys.argv[1]).read_bytes()
    if hashlib.sha256(raw).hexdigest() != SOURCE_SHA256:
        raise SystemExit('MQuAKE-CF-3k-v2.json differs from the pinned download')
    out = Path(__file__).resolve().parent / 'mquake-relations.json'
    out.write_text(json.dumps(inventory(json.loads(raw)), indent=2, sort_keys=True) + '\n')
