# Changelog fragments

Each pull request records its change in a file of its own here instead of editing `CHANGELOG.md`.
Separate files do not conflict, so merging one pull request no longer leaves the others
conflicting in the changelog.

## Adding an entry

Add `changelog.d/<issue>-<slug>.md`, for example `changelog.d/723-supporting-facts-ids.md`. The
name is lower-case letters and digits joined by single hyphens, ending in `.md`. Start it with the
issue number when there is one; two pull requests for the same issue need different slugs.

The file holds exactly the bullet text the entry would have had at the top of `## Unreleased`:
one or more bullets starting with `- `, continuation lines and nested bullets indented with
spaces, at most one blank line between bullets, and one newline at the end. It has no headings.

```markdown
- The benchmark loads HotpotQA and 2WikiMultihopQA again: their document ids are article titles,
  some with commas, which a record id may not hold since #696 (#723).
```

Do not edit `CHANGELOG.md`. The `changelog` workflow fails a pull request that changes it, and
fails a fragment that breaks these rules. To run the same check locally:

```bash
python3 tools/changelog/changelog.py check --base "$(git merge-base origin/main HEAD)"
```

## At release

The release pull request runs

```bash
python3 tools/changelog/changelog.py assemble --version <version> --date <YYYY-MM-DD>
```

which writes a `## <version> - <date>` section into `CHANGELOG.md`: the fragments in filename
order (digit runs compared as numbers), then any text still under `## Unreleased`. It deletes the
fragments it wrote. That pull request carries the `changelog-release` label, which allows it to
change `CHANGELOG.md`. A published version section must still stay byte for byte as it was, and
no fragment may remain.
