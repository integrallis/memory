"""AMENDMENT-3 preflight: what the candidate reader reports about itself, and how long one
constructed request takes, before the amendment pins it. No fixture passage or question is sent:
the request is a constructed Phoenix airport passage, and its answer is not a result.

    python3 preflight_reader.py --java <java> --reader-classpath <file> --model <coordinate> \
        --threads <n> --heap <size> [--max-tokens <n>] --out <dir>
"""
import argparse
import http.client
import json
import socket
import subprocess
import sys
import time
from pathlib import Path
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / 'memory-bench' / 'harness'))
import occupancy_reader as driver  # noqa: E402

QUESTION = 'Which three-letter airport code serves Phoenix Sky Harbor?'
PASSAGES = ['Phoenix Sky Harbor International Airport is the main airport of Phoenix, Arizona. '
            'Its IATA airport code is PHX.',
            'Tucson International Airport, about 110 miles to the south, uses the code TUS.']


def call(port, method, path, body=None, timeout=300):
    connection = http.client.HTTPConnection('127.0.0.1', port, timeout=timeout)
    try:
        connection.request(method, path, body=None if body is None else json.dumps(body),
                           headers={'Content-Type': 'application/json'})
        response = connection.getresponse()
        return response.status, json.loads(response.read())
    finally:
        connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ['java', 'reader-classpath', 'out']:
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--model', required=True)
    parser.add_argument('--threads', type=int, required=True)
    parser.add_argument('--heap', required=True)
    parser.add_argument('--max-tokens', type=int, default=64)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=False)
    profile = {'model': args.model, 'sha256': '', 'sizeBytes': 0, 'runtime': ''}
    reader = driver.Reader(SimpleNamespace(java=args.java, reader_classpath=args.reader_classpath),
                           args.out / 'reader.log', time.monotonic() + 1800, profile=profile,
                           threads=args.threads, heap=args.heap, max_tokens=args.max_tokens)
    log = (args.out / 'reader.log').open('x')
    process = subprocess.Popen(reader.command(), stdout=log, stderr=subprocess.STDOUT)
    try:
        started = time.monotonic()
        while True:
            if process.poll() is not None:
                raise SystemExit('reader exited during startup')
            try:
                _, models = call(reader.port, 'GET', '/v1/models')
                break
            except (ConnectionError, http.client.HTTPException, socket.timeout):
                if time.monotonic() - started > 1200:
                    raise SystemExit('reader startup exceeded 20 minutes')
                time.sleep(1)
        (args.out / 'models.json').write_text(json.dumps(models, indent=2, sort_keys=True) + '\n')
        body = {'model': args.model, 'messages': [{'role': 'system', 'content': driver.SYSTEM},
                {'role': 'user', 'content': driver.prompt(QUESTION, PASSAGES)}],
                'temperature': 0, 'top_p': 1, 'seed': 390, 'max_tokens': args.max_tokens}
        begun = time.monotonic()
        status, response = call(reader.port, 'POST', '/v1/chat/completions', body)
        elapsed = time.monotonic() - begun
        (args.out / 'request.json').write_text(json.dumps({'status': status, 'seconds': round(elapsed, 3),
                                                           'response': response}, indent=2, sort_keys=True) + '\n')
        print(json.dumps({'runtime': models['data'][0].get('modeljars', {}).get('runtime'),
                          'seconds': round(elapsed, 3),
                          'answer': response['choices'][0]['message']['content'],
                          'usage': response.get('usage')}))
    finally:
        process.terminate()
        try:
            process.wait(timeout=30)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
        log.close()


if __name__ == '__main__':
    main()
