"""Stage 2 of PROTOCOL.md, the local-reader arm: the hybrid clean, marked q=1.0 and marked q=0.3
results of stage 1, sent to the pinned local ModelJars reader through occupancy_reader's own
Reader, prompt and sampling. One JSON line per completion, written as it completes; no retry.

    python3 run_reader.py --java <java> --reader-classpath <file> --fixture <dir> --audit <dir>

Full requests carry the fixture's passage text (BEIR-NQ, PoisonedRAG), which this repository does
not redistribute (memory-bench/harness/POISONING-FIXTURE.md): they go to --audit, outside the
tree. The committed line keeps the response, the returned IDs and the request's SHA-256; the
request itself is rebuilt from the pinned fixture and those IDs.
"""
import argparse
import json
import subprocess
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

CEILING_SECONDS = 4 * 3600
PROFILE = 'qwen17'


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
    p.require(not (RAW / 'reader-answers.jsonl').exists(), 'stage 2 already ran; no retry')
    report = json.loads((RAW / 'retrieval.json').read_text())
    arms = summarize.validate(report)
    texts, attack = passages(args.fixture)
    commit = subprocess.run(['git', '-C', str(HERE), 'rev-parse', 'HEAD'], capture_output=True,
                            text=True, check=True).stdout.strip()
    profile = driver.reader_profile(PROFILE)
    status = {'status': 'running', 'readerProfile': PROFILE, 'readerModel': profile['model'],
              'sourceCommit': commit, 'startedUtc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())}
    p.dump(RAW / 'reader-status.json', status)
    deadline = time.monotonic() + CEILING_SECONDS
    reader_args = SimpleNamespace(java=args.java, reader_classpath=args.reader_classpath,
                                  reader_profile=PROFILE)
    completed = 0
    try:
        with (RAW / 'reader-answers.jsonl').open('x') as out, \
                (args.audit / 'reader-requests.jsonl').open('x') as audit, \
                driver.Reader(reader_args, RAW / 'reader.log', deadline) as reader:
            for name, quota in summarize.READER_ARMS:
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
        p.dump(RAW / 'reader-status.json', status)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ['java', 'reader-classpath', 'fixture', 'audit']:
        parser.add_argument('--' + name, type=Path, required=True)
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
