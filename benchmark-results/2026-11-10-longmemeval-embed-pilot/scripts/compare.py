"""Byte-identity of vectors two EmbeddingCache files share (format: writeUTF key, int dim, dim BE floats)."""
import struct, sys, os

def read(path):
    out = {}
    with open(path, 'rb') as f:
        data = f.read()
    i = 0
    while i < len(data):
        (n,) = struct.unpack_from('>H', data, i); i += 2
        key = data[i:i + n].decode(); i += n
        (d,) = struct.unpack_from('>i', data, i); i += 4
        out[key] = data[i:i + 4 * d]; i += 4 * d
    return out

S = os.path.dirname(os.path.abspath(__file__))
V = '8abc2805873cd76c6771768874f08411.vec'
# The datasets directory sits beside the repository; PROJECTS_DIR overrides, as in run-c3c5.sh.
PROJECTS = os.environ.get('PROJECTS_DIR') or os.path.abspath(os.path.join(S, '..', '..', '..', '..'))
ref = read(os.path.join(PROJECTS, 'memory-datasets', 'embeddings', 'q184-2026-11-05', 'gemma-300m', 'none', 'longmemeval', V))
pairs = [(f'box held-{s} vs E130 cache', f'{S}/pilot-out/out/held-{s}/{V}', None) for s in ['8x1', '4x2', '2x4', '4x2-maxbits256']]
pairs.append(('laptop held vs E130 cache', f'{S}/laptop-held/{V}', None))
if len(sys.argv) > 1:
    pairs = [(sys.argv[1], sys.argv[2], sys.argv[3])]
for label, a, b in pairs:
    left = read(a); right = ref if b is None else read(b)
    shared = [k for k in left if k in right]
    same = sum(1 for k in shared if left[k] == right[k])
    print(f'{label}: {len(left)} in a, {len(shared)} shared, {same} byte-identical, {len(shared) - same} differ')
