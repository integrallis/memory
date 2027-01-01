#!/usr/bin/env bash
# The #447 stages (README.md, "Stages"). Each stage refuses to run before its prerequisite exists.
#   PY=<python with torch 2.2.2, transformers 4.44.2, rouge-score 0.1.2>
#   SAMSUM_CSV, DIALOGSUM_CSV = the pinned test.csv files; WORK = a directory outside the repository
#   run.sh items | reference | candidate <slug> | ladder
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
: "${PY:?}" "${WORK:?}"
ITEMS="$WORK/items.jsonl"
mkdir -p "$HERE/scores" "$HERE/raw"

items() {
  : "${SAMSUM_CSV:?}" "${DIALOGSUM_CSV:?}"
  "$PY" -I "$HERE/select_items.py" "$SAMSUM_CSV" "$DIALOGSUM_CSV" 100 "$ITEMS"
  "$PY" -I -c "import hashlib,json,sys; print(json.dumps({'items.jsonl': hashlib.sha256(open(sys.argv[1],'rb').read()).hexdigest(), 'keys': [json.loads(l)['key'] for l in open(sys.argv[1])]}, indent=1))" "$ITEMS" > "$HERE/inputs.json"
}

check_items() {
  test -f "$ITEMS" || { echo "stage 1 (items) has not run" >&2; exit 1; }
  "$PY" -I -c "import hashlib,json,sys; assert hashlib.sha256(open(sys.argv[1],'rb').read()).hexdigest()==json.load(open(sys.argv[2]))['items.jsonl'], 'items.jsonl differs from inputs.json'" "$ITEMS" "$HERE/inputs.json"
}

reference() {
  check_items
  "$PY" -I "$HERE/score.py" "$ITEMS" gold gold "$HERE/scores/gold.jsonl"
  "$PY" -I "$HERE/score.py" "$ITEMS" shuffled shuffled "$HERE/scores/shuffled.jsonl"
  "$PY" -I "$HERE/report.py" "$ITEMS" "$HERE"
}

check_valid() {
  check_items
  test -f "$HERE/results.json" || { echo "stage 2 (reference) has not run" >&2; exit 1; }
  "$PY" -I -c "import json,sys; sys.exit(0 if json.load(open(sys.argv[1]))['metricValid'] else 1)" "$HERE/results.json" \
    || { echo "the metric validity gate failed; no candidate runs" >&2; exit 1; }
}

summaries() { # <slug> <items file>
  local coordinate
  coordinate="$("$PY" -I -c "import json,sys; print(next(c['coordinate'] for c in json.load(open(sys.argv[1]))['candidates'] if c['slug']==sys.argv[2]))" "$HERE/ladder.json" "$1")"
  local rc=0
  "$REPO/gradlew" -p "$REPO" --max-workers=2 -q :memory-spring-ai-session:dialogueSummaryRun \
    -Pargs="$2 $HERE/raw/$1.jsonl $coordinate" > "$WORK/$1.log" 2>&1 || rc=$?
  if [ "$rc" -ne 0 ]; then
    grep -v '^WARNING' "$WORK/$1.log" | tail -5 >&2
    "$PY" -I -c "import json,sys; json.dump({'reason': 'runner exit ' + sys.argv[1], 'log': open(sys.argv[2]).read()[-2000:]}, open(sys.argv[3],'w'), indent=1)" "$rc" "$WORK/$1.log" "$HERE/scores/$1.stopped.json"
    return 1
  fi
  "$PY" -I "$HERE/score.py" "$2" "$1" "$HERE/raw/$1.jsonl" "$HERE/scores/$1.jsonl"
}

candidate() { # <slug>
  check_valid
  local slug="$1" block="$WORK/$1.block.jsonl"
  "$PY" -I -c "
import json,sys
rows=[json.loads(l) for l in open(sys.argv[1]) if l.strip()]
with open(sys.argv[2],'w') as out:
  for d in ('samsum','dialogsum'):
    for r in [r for r in rows if r['dataset']==d][:25]: out.write(json.dumps(r, ensure_ascii=False)+'\n')" "$ITEMS" "$block"
  summaries "$slug" "$block" || return 0
  local rc=0
  "$PY" -I "$HERE/report.py" "$block" "$HERE" --futility "$slug" > "$WORK/$slug.futility.txt" || rc=$?
  cat "$WORK/$slug.futility.txt"
  if [ "$rc" -eq 4 ]; then
    "$PY" -I -c "import json,sys; json.dump({'reason': 'futility', 'screen': open(sys.argv[1]).read()}, open(sys.argv[2],'w'), indent=1)" "$WORK/$slug.futility.txt" "$HERE/scores/$slug.stopped.json"
    return 0
  fi
  [ "$rc" -eq 0 ] || exit "$rc"
  summaries "$slug" "$ITEMS" || return 0
}

ladder() {
  check_valid
  for slug in $("$PY" -I -c "import json,sys; print(' '.join(c['slug'] for c in json.load(open(sys.argv[1]))['candidates']))" "$HERE/ladder.json"); do
    if [ ! -f "$HERE/scores/$slug.stopped.json" ]; then candidate "$slug"; fi
    "$PY" -I "$HERE/report.py" "$ITEMS" "$HERE"
    if "$PY" -I -c "import json,sys; sys.exit(0 if json.load(open(sys.argv[1]))['winner'] else 1)" "$HERE/results.json"; then
      echo "winner: $slug; no larger candidate runs"
      return 0
    fi
  done
  echo "no candidate qualified"
}

case "${1:-}" in
  items) items ;;
  reference) reference ;;
  candidate) candidate "$2"; "$PY" -I "$HERE/report.py" "$ITEMS" "$HERE" ;;
  ladder) ladder ;;
  *) sed -n 2,6p "$0"; exit 2 ;;
esac
