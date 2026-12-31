- Changelog entries are fragments: a pull request adds `changelog.d/<issue>-<slug>.md` holding the
  bullet text it would have put under `## Unreleased`, and no longer edits `CHANGELOG.md`.
  `tools/changelog/changelog.py assemble`, run in the release pull request, writes the fragments
  into the version's section and deletes them. The `changelog` workflow fails a malformed fragment
  a pull request that changes `CHANGELOG.md` without the `changelog-release` label, and one that
  deletes or changes a fragment already merged. With the label, a published version section must
  be unchanged, no fragment may remain, and every merged fragment and the `## Unreleased` text must
  appear verbatim in the one new section. The checker runs from the base branch's copy. Assembly
  is all or nothing. On a release tag, the Central publish, the container push and the GitHub
  release assets each refuse a version with no or an empty `CHANGELOG.md` section, or with pending
  fragments. The public vocabulary check now covers `changelog.d/`. The entries already under
  `## Unreleased` stay there and are released with the first version.
