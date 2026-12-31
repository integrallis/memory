"""Re-derive summary.txt from the two committed result.json files and heap_info.txt files."""
import json
import re
from pathlib import Path

HERE = Path(__file__).resolve().parent


def heap_used_mib(arm):
    text = (HERE / arm / 'heap_info.txt').read_text()
    match = re.search(r'garbage-first heap\s+total reserved \d+K, committed (\d+)K, used (\d+)K', text)
    return int(match.group(2)) // 1024


rows = {arm: json.loads((HERE / arm / 'result.json').read_text()) for arm in ['base', 'fix']}
for arm, row in rows.items():
    assert row['label'] == arm and row['writes'] == 20 and row['rebuilds'] == 21, arm
print('arm   records  trunk versions  current trunks  unpaged /records bytes  data-dir bytes  heap used after GC (MiB)')
for arm, row in rows.items():
    print(f"{arm:<5} {row['records']:>7}  {row['trunkVersions']:>14}  {row['currentTrunks']:>14}  "
          f"{row['unpagedResponseBytes']:>22}  {row['dataDirBytes']:>14}  {heap_used_mib(arm):>24}")
fix = rows['fix']
print(f"fix paged traversal (limit=1000): {fix['pagedPages']} pages, largest {fix['pagedLargestResponseBytes']} bytes, "
      f"equals unpaged list: {fix['pagedEqualsUnpaged']}")
print(f"base paged request: HTTP {rows['base']['pagedStatus']} (no paging before #840)")
