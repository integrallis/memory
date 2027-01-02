"""Re-derives results.json and table.md from the committed scores and the pinned test splits.

    MEMORY_DATASETS=<root> python3 regenerate.py     (fetch first with fetch_data.py)

The items are drawn again by select_items.py into a temporary file, checked against inputs.json,
and report.py decides from scores/ exactly as run.sh did. Nothing here runs a model.
"""
import hashlib
import json
import os
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import report  # noqa: E402
import select_items  # noqa: E402


def main():
    root = Path(os.environ['MEMORY_DATASETS']) / 'cache/dialogue-summary-447'
    with tempfile.TemporaryDirectory() as tmp:
        items = Path(tmp) / 'items.jsonl'
        select_items.main(str(root / 'samsum-test.csv'), str(root / 'dialogsum-test.csv'), '100', str(items))
        pinned = json.load(open(HERE / 'inputs.json'))['items.jsonl']
        if hashlib.sha256(items.read_bytes()).hexdigest() != pinned:
            sys.exit('items.jsonl differs from inputs.json')
        report.main([str(items), str(HERE)])


if __name__ == '__main__':
    main()
