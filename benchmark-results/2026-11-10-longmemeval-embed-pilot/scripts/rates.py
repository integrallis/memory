import csv, os
base = os.path.join(os.path.dirname(__file__), 'pilot-out/out')
summary = {}
for line in open(os.path.join(os.path.dirname(__file__), 'manifest/summary.tsv')).read().splitlines()[1:]:
    j, d, h, t, c = line.split('\t'); summary[j] = (int(t), int(c))
N, C = summary['union']
print(f"manifest: {N} texts, {C} chars, mean {C/N:.1f} chars/text")
for split in ['8x1', '4x2', '2x4']:
    rows = list(csv.DictReader(open(f'{base}/pilot-{split}/timing.tsv'), delimiter='\t'))
    steady = rows[1:]
    t = sum(int(r['texts']) for r in steady); c = sum(int(r['chars']) for r in steady)
    s = sum(float(r['seconds']) for r in steady)
    allt = sum(int(r['texts']) for r in rows); alls = sum(float(r['seconds']) for r in rows)
    rate = t / s; crate = c / s
    h_texts = N / rate / 3600; h_chars = C / crate / 3600
    print(f"{split}: chunks {len(rows)} (steady {len(steady)}), steady {t} texts / {c} chars in {s:.1f}s"
          f" = {rate:.3f} texts/s, {crate:.0f} chars/s (sample mean {c/t:.0f} chars/text);"
          f" all chunks {allt/alls:.3f} texts/s; full job at this rate: {h_texts:.1f} h by texts, {h_chars:.1f} h by chars")
