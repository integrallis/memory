# Native package-manager qualification

The `native-image` workflow tests Homebrew on Apple Silicon and Scoop on Windows after the native
build matrix succeeds. Each job downloads both actual package binaries, calculates their SHA-256
checksums and renders the production templates. It retains those public-URL manifests as artifacts.
A separate test copy changes only its download URL to a loopback HTTP server serving the same bytes.
The qualification uses `v0.0.0` for a PR candidate and the actual version on a tag.

The real installer must first reject an incorrect checksum for the checksum-mismatch reason.
Then the correct package must install, run `memory --version` and a JSON `config` command, and
uninstall. Homebrew also runs the formula's `test` block. Scoop uses a pinned source checkout,
its bundled executable shims and isolated directories, with automatic Scoop updates disabled.
These tests do not call an installer script that fetches an unpinned implementation.

The successful receipt names the tested Git commit, manager, template tag and executable version.
The release-assets job depends on both package-manager jobs. Failure in either prevents asset
publication. No public tap, bucket, tag or release is created by this qualification.

Local fixture tests require no package-manager installation:

```sh
python3 packaging/test/test_manager_fixture.py
python3 packaging/test/test_templates.py
```

`smoke.py` refuses real installation outside disposable GitHub Actions runners. Published packages
in `integrallis/homebrew-tap` and `integrallis/scoop-bucket`, and their checks against an actual
public release, remain the outstanding acceptance work for #405 and #406.
