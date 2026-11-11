# Provenance

`acme_retail/`, `crypto_bitcoin/`, `ga4/` and `stackoverflow/` are the published OKF bundles of
`github.com/GoogleCloudPlatform/knowledge-catalog`, directory `okf/bundles/`, at commit
`0aa870cd87e97bfd9420fb99cc7400bba3f5822f` (fetched 2026-11-10). They are the bundles of the
owner of the normative OKF v0.2 specification (`okf/SPEC.md`, last changed at `62432a0`), copied as
test fixtures for the OKF importer and validator (#367).

Every `.md` file under those four directories was copied unmodified; `SHA256SUMS.txt` lists their
SHA-256 digests, which match the digests recorded when the bundles were first probed
(`memory-research/research/okf-knowledge-compiler-2026-11-10/google-bundles-sha256.txt`). Files that
are not markdown were not copied: each bundle's generated `viz.html` viewer and
`acme_retail/attesters/sql_equality.py`. An OKF reader reads only `.md` files, so the concepts are
the same with or without them. `acme_retail`'s attester `resource` therefore names a file that is
not present here.

The upstream repository carries no `NOTICE` file. Its license, the Apache License 2.0, is copied
verbatim from `okf/LICENSE.md` at the same commit into `LICENSE.md` beside this file.
