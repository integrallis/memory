- Changelog entries are fragments: a pull request adds `changelog.d/<issue>-<slug>.md` holding the
  bullet text it would have put under `## Unreleased`, and no longer edits `CHANGELOG.md`.
  `tools/changelog/changelog.py assemble`, run in the release pull request, writes the fragments
  into the version's section and deletes them. The `changelog` workflow fails a malformed fragment
  and a pull request that changes `CHANGELOG.md` without the `changelog-release` label; with the
  label, a published version section must be unchanged and no fragment may remain. A live release
  run refuses a tag whose version has no `CHANGELOG.md` section or whose fragments are still
  pending. The public vocabulary check now covers `changelog.d/`. The entries already under
  `## Unreleased` stay there and are released with the first version.
