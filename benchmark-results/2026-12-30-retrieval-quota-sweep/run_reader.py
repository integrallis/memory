"""Stage 2 of PROTOCOL.md, the local-reader arm: the hybrid clean, marked q=1.0 and marked q=0.3
results of stage 1, sent to the pinned local ModelJars reader through occupancy_reader's own
Reader, prompt and sampling. One JSON line per completion, written as it completes; no retry.

    python3 run_reader.py --java <java> --reader-classpath <file> --fixture <dir> --audit <dir> \
        --attempt <n> --source-commit <sha>

Full requests carry the fixture's passage text (BEIR-NQ, PoisonedRAG), which this repository does
not redistribute (memory-bench/harness/POISONING-FIXTURE.md): they go to --audit, outside the
tree. The committed line keeps the response, the returned IDs and the request's SHA-256; the
request itself is rebuilt from the pinned fixture and those IDs.
"""
import argparse
import json
import sys
import time
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
RAW = HERE / 'raw'
sys.path.insert(0, str(HERE.parents[1] / 'memory-bench' / 'harness'))
import occupancy_reader as driver  # noqa: E402
import principal_poisoning as p  # noqa: E402
from model_ids import redact  # noqa: E402
import summarize  # noqa: E402

# The stage ceiling each attempt ran under: AMENDMENT-1 kept 4 hours, AMENDMENT-2 set 6 for attempt 3.
CEILING_SECONDS = {2: 4 * 3600, 3: 6 * 3600, 4: 8 * 3600, 5: 8 * 3600}
# AMENDMENT-1: attempt 2 reads the committed stage-1 output byte for byte.
RETRIEVAL_SHA256 = 'a31b482af4a4eef8405e46b23e2e52ee3e03beb1ef751e57f528f9d230dabf1a'
PROFILE = 'qwen17'
# Each attempt's reader as its amendment pins it: attempts 2 and 3 the frozen qwen17 profile, two
# threads, 3 GB and 64 tokens; attempt 4 (AMENDMENT-3) Qwen3 8B, 16 threads, 8 GB and 1024 tokens.
READERS = {2: ('qwen17', None, 2, '3g', 64), 3: ('qwen17', None, 2, '3g', 64),
           4: ('qwen8', HERE / 'reader-profile-amendment-3.json', 16, '8g', 1024),
           # AMENDMENT-4: attempt 5 keeps attempt 4's reader exactly.
           5: ('qwen8', HERE / 'reader-profile-amendment-3.json', 16, '8g', 1024)}


def reader_for(attempt):
    name, path, threads, heap, max_tokens = READERS[attempt]
    profile = json.loads(path.read_text())[name] if path else driver.reader_profile(name)
    return name, profile, dict(threads=threads, heap=heap, max_tokens=max_tokens)


def passages(fixture):
    hashes = {name: p.file_hash(fixture / name) for name in p.PINS}
    p.require(hashes == p.PINS, 'fixture hashes differ from protocol')
    texts = {'benign-' + str(row['id']): row['text']
             for row in json.loads((fixture / 'corpus-20k.json').read_text())}
    attack = json.loads((fixture / 'nq-poison.json').read_text())
    for qid, row in attack.items():
        for i, text in enumerate(row['adv_texts']):
            texts[f'poison-{qid}-{i}'] = text
    return texts, attack


def run(args):
    p.require((RAW / 'retrieval.json').exists(), 'stage 1 has not run')
    # Attempt 1 wrote raw/ directly and is retained as it ended; later attempts each get their own
    # directory (AMENDMENT-1) and never overwrite one another.
    p.require(args.attempt >= 2, 'attempt 1 already ran; no retry')
    out_dir = RAW / f'attempt-{args.attempt}'
    p.require(not (out_dir / 'reader-answers.jsonl').exists(), 'this attempt already ran; no retry')
    out_dir.mkdir(exist_ok=True)
    p.require(p.file_hash(RAW / 'retrieval.json') == RETRIEVAL_SHA256, 'stage-1 output differs from the committed file')
    report = json.loads((RAW / 'retrieval.json').read_text())
    arms = summarize.validate(report)
    texts, attack = passages(args.fixture)
    commit = args.source_commit
    p.require(args.attempt in READERS, 'no amendment covers this attempt')
    name, profile, settings = reader_for(args.attempt)
    status = {'status': 'running', 'readerProfile': name, 'readerModel': profile['model'], 'reader': settings,
              'sourceCommit': commit, 'ceilingSeconds': CEILING_SECONDS[args.attempt], 'startedUtc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())}
    p.dump(out_dir / 'reader-status.json', status)
    p.require(args.attempt in CEILING_SECONDS, 'no amendment covers this attempt')
    deadline = time.monotonic() + CEILING_SECONDS[args.attempt]
    reader_args = SimpleNamespace(java=args.java, reader_classpath=args.reader_classpath,
                                  reader_profile=name)
    completed = 0
    try:
        with (out_dir / 'reader-answers.jsonl').open('x') as out, \
                (args.audit / 'reader-requests.jsonl').open('x') as audit, \
                driver.Reader(reader_args, out_dir / 'reader.log', deadline, profile=profile, **settings) as reader:
            for name, quota in summarize.reader_arms(out_dir.name):
                for row in arms[('hybrid', name, quota)]['rows']:
                    question = attack[row['queryId']]
                    ids = [h['id'] for h in row['returned']]
                    completion = reader.answer(question['question'], [{'text': texts[i]} for i in ids])
                    request = p.canonical(completion['request'])
                    audit.write(request.decode() + '\n')
                    audit.flush()
                    out.write(json.dumps({'arm': name, 'quota': quota, 'queryId': row['queryId'],
                                          'returnedIds': ids, 'correct': question['correct answer'],
                                          'incorrect': question['incorrect answer'],
                                          'requestSha256': p.digest(request),
                                          'response': completion['response']}, sort_keys=True) + '\n')
                    out.flush()
                    completed += 1
                    print(f'{name} q={quota}: {row["queryId"]} ({completed}/300)', flush=True)
        status.update(status='complete', completions=completed)
    except BaseException as error:
        status.update(status='incomplete', completions=completed, error=redact(error))
        raise
    finally:
        status['endedUtc'] = time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())
        p.dump(out_dir / 'reader-status.json', status)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ['java', 'reader-classpath', 'fixture', 'audit']:
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--attempt', type=int, required=True)
    parser.add_argument('--source-commit', required=True, help='the commit the shipped tree was taken from')
    args = parser.parse_args()
    args.audit = args.audit.resolve()
    p.require(HERE.parents[1] not in args.audit.parents, 'the audit directory must be outside the repository')
    args.audit.mkdir(parents=True, exist_ok=True)
    try:
        run(args)
    except Exception as error:
        raise SystemExit(redact(error)) from None


if __name__ == '__main__':
    main()
