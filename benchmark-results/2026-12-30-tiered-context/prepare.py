"""Full native sessions and author summaries, without answer-marked record identities."""
import hashlib
import json
import re
from datetime import datetime, timezone
from pathlib import Path

INPUTS = {
    'longmemeval-s.json': 'd6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442',
    'locomo10.json': '79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4',
    'longmemeval-index-expansion/merged_cache_session-summ_llama-3.1-8b-instruct_zeroshot.json': 'ad40d77030d13dec2e76fb6e7d0c1c533822e13d20c13bcd34499b1f13ac789d'}


def identity(*parts):
    return hashlib.sha256('\0'.join(map(str, parts)).encode()).hexdigest()[:32]


def stamp(text, pattern):
    return datetime.strptime(text, pattern).replace(tzinfo=timezone.utc).isoformat()


def record(rid, text, at, summary, model, prompt):
    return {'id': rid, 'text': text, 'at': at, 'summary': summary if isinstance(summary, str) and summary.strip() else '',
            'model': model, 'prompt': prompt, 'sourceHash': hashlib.sha256(text.encode()).hexdigest()}


def load(root):
    data = {}
    for name, digest in INPUTS.items():
        path = Path(root) / name
        with path.open('rb') as stream:
            if hashlib.file_digest(stream, 'sha256').hexdigest() != digest:
                raise ValueError('native digest mismatch: ' + name)
        data[name] = json.loads(path.read_text())
    cache = data[list(INPUTS)[2]]
    units = []
    counts = {'lmeScanned': 125, 'lmeWithoutGold': 0, 'locomoCategory5': 0,
              'locomoWithoutGold': 0, 'unresolvedQuestionCitations': 0}
    for n, q in enumerate(data['longmemeval-s.json'][:125]):
        records = []
        gold = []
        for i, (sid, date, turns) in enumerate(zip(q['haystack_session_ids'], q['haystack_dates'], q['haystack_sessions'], strict=True)):
            rid = identity('lme-session', n, i)
            full = '\n'.join(t['role'] + ': ' + t['content'] for t in turns)
            summary = cache.get(sid.replace('answer_', '').replace('noans_', ''), '')
            records.append(record(rid, full, stamp(date, '%Y/%m/%d (%a) %H:%M'), summary,
                                  'meta-llama/Llama-3.1-8B-Instruct', 'LongMemEval/session-summ-zeroshot'))
            if any(t.get('has_answer') for t in turns):
                gold.append(rid)
        if not gold:
            counts['lmeWithoutGold'] += 1
            continue
        units.append({'dataset': 'longmemeval', 'unitId': str(n), 'records': records,
                      'questions': [{'id': str(n), 'text': q['question'], 'gold': gold, 'answer': str(q['answer']),
                                     'at': stamp(q['question_date'], '%Y/%m/%d (%a) %H:%M')}]})
    for n, u in enumerate(data['locomo10.json']):
        records = []
        lookup = {}
        c = u['conversation']
        for key in sorted((k for k in c if re.fullmatch(r'session_\d+', k)), key=lambda k: int(k.split('_')[1])):
            rid = identity('locomo-session', n, key)
            lines = []
            for t in c[key]:
                if t['dia_id'] in lookup:
                    raise ValueError('duplicate native dialogue ID')
                lookup[t['dia_id']] = rid
                text = t['speaker'] + ' said, "' + t['text'] + '"'
                if t.get('blip_caption'):
                    text += ' and shared ' + t['blip_caption']
                lines.append(text)
            records.append(record(rid, '\n'.join(lines), stamp(c[key + '_date_time'], '%I:%M %p on %d %B, %Y'),
                                  u['session_summary'].get(key + '_summary', ''), 'unspecified-published-producer',
                                  'LoCoMo/session_summary'))
        questions = []
        for i, q in enumerate(u['qa']):
            if q['category'] == 5:
                counts['locomoCategory5'] += 1
                continue
            gold = []
            raw = q.get('evidence', [])
            for item in raw if isinstance(raw, list) else [raw]:
                for token in re.split(r'[,;\s]+', str(item).strip()):
                    if not token:
                        continue
                    if token in lookup:
                        gold.append(lookup[token])
                    else:
                        counts['unresolvedQuestionCitations'] += 1
            if not gold:
                counts['locomoWithoutGold'] += 1
                continue
            answer = str(q['answer'])
            if q['category'] == 3:
                answer = answer.split(';')[0].strip()
            questions.append({'id': str(i), 'text': q['question'], 'gold': list(dict.fromkeys(gold)),
                              'answer': answer, 'at': max(r['at'] for r in records)})
        units.append({'dataset': 'locomo', 'unitId': str(n), 'records': records, 'questions': questions})
    if len(units) != 129 or sum(len(u['questions']) for u in units) != 1654:
        raise ValueError('native population mismatch')
    counts['datasets'] = {d: {'units': len(part), 'sessions': sum(len(u['records']) for u in part),
                             'summaries': sum(bool(r['summary']) for u in part for r in u['records'])}
                          for d in ('longmemeval', 'locomo') for part in [[u for u in units if u['dataset'] == d]]}
    expected = {'lmeScanned': 125, 'lmeWithoutGold': 6, 'locomoCategory5': 446,
                'locomoWithoutGold': 5, 'unresolvedQuestionCitations': 5,
                'datasets': {'longmemeval': {'units': 119, 'sessions': 5702, 'summaries': 5702},
                             'locomo': {'units': 10, 'sessions': 272, 'summaries': 272}}}
    if counts != expected:
        raise ValueError('native exclusion/session population mismatch')
    return units, counts


def write(root, output):
    units, counts = load(root)
    with Path(output).open('x') as stream:
        for unit in units:
            stream.write(json.dumps(unit, ensure_ascii=False, sort_keys=True) + '\n')
    return counts
