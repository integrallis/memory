"""Export unchanged native GIST float32 arrays for Memory's cosine adapters.

The file's Euclidean neighbour labels are deliberately not used. Memory's actual brute-force
cosine index supplies the oracle for the same unmodified training and query vectors.
"""
import argparse
import hashlib
import json
import struct
from pathlib import Path

PIN = '8e95831936bfdbfa0a56086942e2cf98cd703517c67f985914183eb4cdbf026a'
SIZE = 3844648288
URL = 'https://ann-benchmarks.com/gist-960-euclidean.hdf5'
DOWNLOAD_URL = 'https://huggingface.co/datasets/FrontierCS2/FrontierCS-2-assets/resolve/61feab77c39b4658928f529fc7a023ee8287666b/ann-benchmarks/gist-960-euclidean.hdf5'


def digest(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def export_chunks(path, rows, dimensions, chunks):
    if rows < 1 or dimensions < 1:
        raise ValueError('positive shape required')
    row_bytes = dimensions * 4
    expected = rows * row_bytes
    copied = 0
    with path.open('xb') as output:
        output.write(struct.pack('<4I', 0x4D564543, 1, rows, dimensions))
        for chunk in chunks:
            if not chunk or len(chunk) % row_bytes or copied + len(chunk) > expected:
                raise ValueError('chunk has partial or extra rows')
            output.write(chunk)
            copied += len(chunk)
    if copied != expected:
        raise ValueError('missing native rows')
    return {'rows': rows, 'dimensions': dimensions, 'bytes': path.stat().st_size,
            'sha256': digest(path), 'format': 'memory-vector-matrix-v1-little-endian-float32'}


def export(source, output):
    # Only the qualification runner needs h5py. Unit tests use exact binary chunks.
    import h5py
    import numpy as np
    if source.stat().st_size != SIZE or digest(source) != PIN:
        raise ValueError('published HDF5 pin differs')
    output.mkdir(parents=True, exist_ok=False)
    result = {'sourceUrl': URL, 'downloadUrl': DOWNLOAD_URL, 'sourceSha256': PIN, 'sourceBytes': SIZE,
              'sourceMetric': 'euclidean', 'measuredMetric': 'cosine',
              'h5pyVersion': h5py.__version__, 'numpyVersion': np.__version__, 'files': {}}
    with h5py.File(source, 'r') as data:
        if data.attrs.get('distance') not in ('euclidean', b'euclidean'):
            raise ValueError('source metric differs')
        for name, count in [('train', 1_000_000), ('test', 1_000)]:
            matrix = data[name]
            if matrix.shape != (count, 960) or matrix.dtype.kind != 'f' or matrix.dtype.itemsize != 4:
                raise ValueError('source population or precision differs')
            zero_rows = []
            def chunks():
                for start in range(0, count, 4096):
                    # Endianness conversion only; source and target both have float32 precision.
                    native = np.asarray(matrix[start:start + 4096], dtype='<f4')
                    if not np.isfinite(native).all(): raise ValueError('nonfinite native row')
                    zero_rows.extend((np.flatnonzero(np.all(native == 0, axis=1)) + start).tolist())
                    yield native.tobytes(order='C')
            filename = 'train.bin' if name == 'train' else 'queries.bin'
            result['files'][filename] = export_chunks(output / filename, count, 960, chunks())
            result['files'][filename]['zeroRows'] = zero_rows
    (output / 'manifest.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    export(args.source, args.output)
