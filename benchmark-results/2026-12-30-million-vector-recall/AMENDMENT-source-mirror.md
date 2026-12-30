# Source availability amendment, before any published retrieval run

The original ANN-Benchmarks HTTPS endpoint returns HTTP 403 to a HEAD request from the developer
host. The local file remains available and its full SHA-256 was checked when freezing the protocol.
Use the unmodified public mirror at
`https://huggingface.co/datasets/FrontierCS2/FrontierCS-2-assets/resolve/61feab77c39b4658928f529fc7a023ee8287666b/ann-benchmarks/gist-960-euclidean.hdf5`.
Its pinned-revision HEAD request returned HTTP 200 and Content-Length 3,844,648,288. The mirror's
published file inventory gives the same SHA-256 as the local original. The runner must still hash
the entire downloaded file against the protocol's unchanged pin before exporting or querying it.

Only transport changes. Native arrays, populations, geometry, source-file digest, query order,
HNSW parameters and acceptance thresholds are unchanged. No published retrieval or timing outcome
has been observed. The receipt retains both the original source and pinned mirror URLs.
