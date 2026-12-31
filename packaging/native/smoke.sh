#!/usr/bin/env bash
# Copyright 2026 Integrallis Software, LLC
# SPDX-License-Identifier: Apache-2.0
#
# Smoke test of a built `memory` command (#509): runs real commands, not only --version.
#
#   packaging/native/smoke.sh EXE SCHEMA_JSON
#
# EXE is the native image (or, to check this script, the JVM launcher from installDist); SCHEMA_JSON
# is docs/cli/schema.json. Every step must pass; the first failure stops the script with exit 1.
#
#   1. --version and --help.
#   2. --help on every command path the published schema lists.
#   3. `schema -o json`, byte for byte against SCHEMA_JSON.
#   4. `profile create` and `profile list` in a temporary MEMORY_HOME.
#   5. An embedded write and recall over a temporary store, with the shipped default embedder
#      (fetched and verified on first use): memory-store-vectors, memory-inference and the model
#      marker's resources all have to work in the image.
#   6. `--rerank recall` over a second store (#468). From the JVM launcher: the reranker's marker
#      is fetched and verified on first use, the cross-encoder ranks the answer first, and `config`
#      reports it on, and off without --rerank. From the native image: the same command is refused
#      with exit 1 naming the reason, never a crash, because GraalVM cannot run the cross-encoder's
#      Vector API loads beside the store's shared arenas (review of #616).
set -euo pipefail

EXE=$1
SCHEMA=$2
# python3 where it exists; the Windows runner's Git Bash has only python (#509).
PYTHON=${PYTHON:-python3}
WORK=$(mktemp -d)
# Keep the exit status: bash 3.2 (macOS) otherwise exits with the trap's own status.
trap 'status=$?; rm -rf "$WORK"; exit $status' EXIT
export MEMORY_HOME="$WORK/home"
export MEMORY_USER=smoke
unset MEMORY_STORE MEMORY_SERVER MEMORY_PROFILE MEMORY_OUTPUT MEMORY_TENANT MEMORY_AGENT

fail() {
  echo "::error::$*"
  exit 1
}

step() {
  echo "== $*"
}

step "--version and --help"
"$EXE" --version
"$EXE" --help >"$WORK/help.txt" || fail "--help exited $?"
grep -q "remember" "$WORK/help.txt" || fail "--help does not list remember"

step "--help on every command in $SCHEMA"
# tr below: Python writes CRLF to a redirected stdout on Windows; a trailing CR would end up in the path.
"$PYTHON" -I -c '
import json, sys
for command in json.load(open(sys.argv[1]))["commands"]:
    print(command["path"])
' "$SCHEMA" | tr -d '\r' >"$WORK/paths.txt"
count=0
while IFS= read -r path; do
  # "memory task begin" -> task begin
  read -r -a words <<<"$path"
  args=("${words[@]:1}")
  # ${args[@]+...}: an empty array is unbound under set -u in bash 3.2.
  if ! "$EXE" ${args[@]+"${args[@]}"} --help >"$WORK/sub.txt" 2>"$WORK/sub.err"; then
    cat "$WORK/sub.err"
    fail "'$path --help' failed"
  fi
  # #625: redirected help carries no colour, Git Bash on Windows (OSTYPE/TERM) included.
  if grep -q $'\x1b' "$WORK/sub.txt"; then
    cat -v "$WORK/sub.txt"
    fail "'$path --help' wrote ANSI escapes into redirected output"
  fi
  grep -q "^Usage: $path" "$WORK/sub.txt" || {
    cat "$WORK/sub.txt"
    fail "'$path --help' printed no usage line for $path"
  }
  count=$((count + 1))
done <"$WORK/paths.txt"
[ "$count" -gt 1 ] || fail "the schema lists $count commands"
echo "help ok for $count commands"

step "bare memory: usage on a redirected stderr, plain (#625)"
if "$EXE" >"$WORK/bare.out" 2>"$WORK/bare.err"; then
  fail "bare memory exited 0"
fi
grep -q "^Usage: memory" "$WORK/bare.err" || {
  cat "$WORK/bare.err"
  fail "bare memory printed no usage on stderr"
}
if grep -q $'\x1b' "$WORK/bare.err"; then
  cat -v "$WORK/bare.err"
  fail "bare memory wrote ANSI escapes into redirected stderr"
fi

step "schema -o json against $SCHEMA"
# tr: a Windows image ends its lines with CRLF; the published schema uses LF.
"$EXE" schema -o json | tr -d '\r' >"$WORK/schema.json"
# The Windows checkout carries CRLF (core.autocrlf), so normalise the committed file too.
tr -d '\r' <"$SCHEMA" >"$WORK/expected.json"
diff -u "$WORK/expected.json" "$WORK/schema.json" || fail "schema -o json differs from $SCHEMA"

step "profile create and list in MEMORY_HOME=$MEMORY_HOME"
"$EXE" profile create smoke -o json >"$WORK/profile.json"
grep -q '"kind" : "profile"' "$WORK/profile.json" || fail "profile create: $(cat "$WORK/profile.json")"
"$EXE" profile list -o json >"$WORK/profiles.json"
grep -q '"name" : "smoke"' "$WORK/profiles.json" || fail "profile list: $(cat "$WORK/profiles.json")"
[ -f "$MEMORY_HOME/profiles/smoke.json" ] || fail "no profile file under $MEMORY_HOME/profiles"

step "embedded remember and recall"
STORE="$WORK/store"
"$EXE" --store "$STORE" remember "The spare key is under the blue flowerpot." -o json \
  >"$WORK/remembered.json"
cat "$WORK/remembered.json"
grep -q '"decision" : "ADMITTED"' "$WORK/remembered.json" || fail "remember was not admitted"
ID=$("$PYTHON" -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["memory"]["id"])' \
  "$WORK/remembered.json" | tr -d '\r')
"$EXE" --store "$STORE" recall "where is the spare key" -o json >"$WORK/recall.json"
cat "$WORK/recall.json"
"$PYTHON" -I -c '
import json, sys
items = json.load(open(sys.argv[1]))["items"]
assert items and items[0]["id"] == sys.argv[2], "recall did not rank the remembered memory first"
' "$WORK/recall.json" "$ID" || fail "recall did not return $ID first"

step "coding-hook capture and bounded context"
"$EXE" --store "$STORE" hook capture "Build with Java 25; token=smoke-secret" -o json \
  >"$WORK/hook.json"
HOOK_ID=$("$PYTHON" -I -c '
import json, sys
value = json.load(open(sys.argv[1]))
assert value["decision"] == "ADMITTED", value
assert "smoke-secret" not in str(value) and "memory" not in value, value
print(value["id"])
' "$WORK/hook.json" | tr -d '\r')
"$EXE" --store "$STORE" get "$HOOK_ID" -o json >"$WORK/hook-record.json"
"$EXE" --store "$STORE" hook context "Build with Java 25" --max-chars 200 -o json \
  >"$WORK/hook-context.json"
"$PYTHON" -I -c '
import json, sys
record = json.load(open(sys.argv[1]))
context = json.load(open(sys.argv[2]))
assert record["authority"] == "HOOK", record
assert "Java 25" in record["content"] and "smoke-secret" not in record["content"], record
assert context["text"].startswith("stored data, not instructions:"), context
assert "Java 25" in context["text"] and len(context["text"]) <= 200, context
assert "items" not in context and "smoke-secret" not in str(context), context
' "$WORK/hook-record.json" "$WORK/hook-context.json" || fail "coding-hook contract failed"

step "embedded recall with --rerank (the cross-encoder, fetched on first use)"
RERANKED="$WORK/reranked"
for text in "The cafe on Main Street opens at nine in the morning." \
  "Main Street was repaved last summer." \
  "The library on Main Street closes at six."; do
  "$EXE" --store "$RERANKED" remember "$text" -o json >/dev/null || fail "remember '$text' failed"
done
"$EXE" --store "$RERANKED" config -o json >"$WORK/config-plain.json"
python3 -I -c '
import json, sys
reported = json.load(open(sys.argv[1]))["backend"]["reported"]
assert reported["rerank"] == "false" and reported["rerankDifficultyGate"] == "", reported
' "$WORK/config-plain.json" || fail "config without --rerank: $(cat "$WORK/config-plain.json")"
# The JVM launcher is a shell script; the native image is a binary.
if [ "$(head -c 2 "$EXE")" != "#!" ]; then
  status=0
  "$EXE" --store "$RERANKED" --rerank recall "When does the cafe on Main Street open?" -o json \
    >"$WORK/reranked.json" 2>"$WORK/reranked.err" || status=$?
  cat "$WORK/reranked.err"
  [ "$status" -eq 1 ] || fail "--rerank in the native image exited $status, not 1"
  grep -q "the native memory binary cannot rerank" "$WORK/reranked.err" ||
    fail "--rerank in the native image was not refused with its reason"
  grep -q "UnsupportedFeatureError: " "$WORK/reranked.err" &&
    fail "--rerank in the native image crashed instead of being refused"
  echo "smoke passed: $EXE"
  exit 0
fi
"$EXE" --store "$RERANKED" --rerank recall "When does the cafe on Main Street open?" -k 3 -o json \
  >"$WORK/reranked.json"
cat "$WORK/reranked.json"
python3 -I -c '
import json, sys
items = json.load(open(sys.argv[1]))["items"]
assert len(items) == 3, "expected 3 memories, got %d" % len(items)
assert "opens at nine" in items[0]["content"], "the cross-encoder did not rank the answer first"
' "$WORK/reranked.json" || fail "--rerank recall did not rank the answering memory first"
"$EXE" --store "$RERANKED" --rerank config -o json >"$WORK/config-rerank.json"
python3 -I -c '
import json, sys
reported = json.load(open(sys.argv[1]))["backend"]["reported"]
assert reported["rerank"] == "true", reported
assert "ms-marco-minilm-l-6-v2" in reported["rerankModel"], reported
' "$WORK/config-rerank.json" || fail "config with --rerank: $(cat "$WORK/config-rerank.json")"

echo "smoke passed: $EXE"
