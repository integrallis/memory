# NLTK data for the chunker self-checks

Install the harness dependencies, including `nltk==3.10.4`, then provision its
sentence-tokenizer data explicitly:

```sh
python memory-bench/harness/chunker_data.py --fetch
python memory-bench/harness/check_chunker_data.py
python memory-bench/harness/check_chunker.py
```

The default cache is `build/harness-nltk`; `MEMORY_NLTK_CACHE` selects another
directory. Only `--fetch` contacts the network. It downloads `punkt` and
`punkt_tab` from the pinned `nltk_data` commit recorded in `chunker_data.py`, checks
their exact sizes and SHA-256 digests, and retains the archives. Missing data or
an invalid cached archive is an error; no unverified fallback is used.

The self-checks use NLTK's real downloader with a locally generated index inside
its explicit data directory. That lets the upstream chunker's legacy
`nltk.download('punkt')` call resolve locally, including its `punkt_tab` successor.
Socket connections are refused during the chunker check. The separate data check
exercises cold extraction, a warm cache and rejection of a corrupted archive.

`run_memory_bench.py` and its verbatim upstream chunking function are unchanged.
This setup configures the self-check process; benchmark runs retain their existing
provisioning contract. CI caches only the pinned archives and verifies them on
every run, before executing the offline checks. A transient data-host failure is
therefore reported in the explicit provisioning step, rather than during chunking.
