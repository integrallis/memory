"""Every evidence record re-derives its committed outputs byte for byte (#303).

    python3 benchmark-results/regenerate_records.py --check            # all records; exit 1 on drift
    python3 benchmark-results/regenerate_records.py --check --record g11 # records whose name contains g11

The evidence page has regenerate_table.py --check; this is the same guarantee for the records it does
not render. benchmark-results/regeneration.json says, per record, which commands re-derive its
outputs. The tracked files of the repository are copied to a temporary directory, every step runs
there in its record's directory, and then:

- every step must exit 0;
- every tracked file of the copy must still equal the committed file, and no file may be added
  (a step that rewrites a summary with different bytes, or writes a file nobody committed, fails);
- a step with "stdout" must print exactly that committed file; one with "stdout_in" must print only
  lines that appear verbatim in it (a table pasted into a README).

Nothing is skipped silently. A step whose "requires" files are absent is listed as requiring
external data, with how to fetch them; a generator a record does not run is listed under not_run
with its reason; a record that reports no number is listed with its status. A record directory with
a regenerator (regenerate*.sh, reproduce*.sh, regenerate*.py, summarize*.py) that the manifest does
not cover is a failure, so a new record cannot go unchecked. --require-external turns a missing
external input into a failure (CI fetches the data first, so a missing file there is a defect).

Git history: a step may ask git about the repository (index-scale-impact's inventory.py does).
The copy has no .git, so GIT_DIR points at this repository's. A step's "requires_commits" are
looked up there; when one is absent the step is listed as requiring external data. A step marked
"no_public_source" names an input no fetch can supply: it is listed with that reason and does not
fail under --require-external.
"""
import argparse, filecmp, fnmatch, json, os, shutil, subprocess, sys, tempfile, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.realpath(os.path.join(HERE, ".."))
MANIFEST = os.path.join(HERE, "regeneration.json")
GENERATORS = ("regenerate*.sh", "reproduce*.sh", "regenerate*.py", "summarize*.py")
IGNORED_NEW = ("__pycache__", ".pyc", ".DS_Store")


def tracked_files():
    out = subprocess.run(["git", "-C", REPO, "ls-files", "-z"], capture_output=True, check=True).stdout
    return [p for p in out.decode("utf-8").split("\0") if p]


def git_dir():
    r = subprocess.run(["git", "-C", REPO, "rev-parse", "--absolute-git-dir"], capture_output=True, text=True)
    return r.stdout.strip() if r.returncode == 0 else None


def generators(record_dir):
    return sorted(f for f in os.listdir(record_dir)
                  if os.path.isfile(os.path.join(record_dir, f)) and any(fnmatch.fnmatch(f, g) for g in GENERATORS))


def copy_tree(files, dest):
    for rel in files:
        src = os.path.join(REPO, rel)
        if not os.path.isfile(src):  # deleted in the working tree but still tracked
            continue
        dst = os.path.join(dest, rel)
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        shutil.copy2(src, dst)


def missing_inputs(step):
    """Files named by the step's "requires" that are not present: [(variable, path or None)]."""
    missing = []
    for var, paths in (step.get("requires") or {}).items():
        root = os.environ.get(var)
        if not root:
            missing.append((var, None))
            continue
        missing += [(var, os.path.join(root, p)) for p in paths if not os.path.isfile(os.path.join(root, p))]
    for sha in step.get("requires_commits") or []:
        found = subprocess.run(["git", "-C", REPO, "cat-file", "-e", f"{sha}^{{commit}}"], capture_output=True)
        if found.returncode != 0:
            missing.append(("commit", sha))
    return missing


def run_step(sandbox, record, step, env):
    cwd = os.path.join(sandbox, "benchmark-results", record)
    argv = [sys.executable if a == "python3" else a for a in step["run"]]
    t0 = time.monotonic()
    proc = subprocess.run(argv, cwd=cwd, env=env, capture_output=True)
    seconds = time.monotonic() - t0
    problems = []
    if proc.returncode != 0:
        tail = proc.stderr.decode("utf-8", "replace").strip().splitlines()[-5:]
        problems.append(f"exit {proc.returncode}: " + " | ".join(tail))
    if "stdout" in step:
        committed = open(os.path.join(REPO, "benchmark-results", record, step["stdout"]), "rb").read()
        if proc.stdout != committed:
            problems.append(f"stdout differs from committed {step['stdout']}")
    if "stdout_in" in step:
        text = open(os.path.join(REPO, "benchmark-results", record, step["stdout_in"]), encoding="utf-8").read()
        absent = [l for l in proc.stdout.decode("utf-8", "replace").splitlines() if l.strip() and l.strip() not in text]
        if absent:
            problems.append(f"{len(absent)} printed line(s) not in committed {step['stdout_in']}, first: {absent[0][:160]!r}")
    return seconds, problems


def compare(sandbox, files):
    """(changed, added): tracked files whose bytes differ in the copy, and files only in the copy."""
    changed = [rel for rel in files if os.path.isfile(os.path.join(REPO, rel))
               and not filecmp.cmp(os.path.join(REPO, rel), os.path.join(sandbox, rel), shallow=False)]
    known = set(files)
    added = []
    for dp, dn, fn in os.walk(sandbox):
        dn[:] = [d for d in dn if d not in IGNORED_NEW]
        for f in fn:
            rel = os.path.relpath(os.path.join(dp, f), sandbox).replace(os.sep, "/")
            if rel not in known and not f.endswith(IGNORED_NEW):
                added.append(rel)
    return changed, sorted(added)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--check", action="store_true", help="run every record and exit 1 on any drift (the CI mode)")
    ap.add_argument("--record", action="append", default=[], help="only records whose name contains this")
    ap.add_argument("--require-external", action="store_true",
                    help="a step whose external inputs are absent fails instead of being listed")
    ap.add_argument("--keep", action="store_true", help="keep the temporary copy and print its path")
    args = ap.parse_args()
    if not args.check:
        ap.print_help()
        return 2

    manifest = json.load(open(MANIFEST, encoding="utf-8"))["records"]
    failures, lines = [], []

    # Coverage: every record with a regenerator is in the manifest, every regenerator is accounted for.
    records = sorted(d for d in os.listdir(HERE) if os.path.isdir(os.path.join(HERE, d)) and not d.startswith("."))
    without = []
    for rec in records:
        gens = generators(os.path.join(HERE, rec))
        entry = manifest.get(rec)
        if entry is None:
            if gens:
                failures.append(f"{rec}: has {', '.join(gens)} but no entry in regeneration.json")
            else:
                without.append(rec)
            continue
        run = {a for s in entry.get("steps", []) for a in s["run"]}
        for g in gens:
            if g not in run and g not in (entry.get("not_run") or {}):
                failures.append(f"{rec}: {g} is neither run by a step nor listed under not_run")
    for rec in manifest:
        if rec not in records:
            failures.append(f"regeneration.json names {rec}, which is not a directory under benchmark-results/")

    selected = [r for r in manifest if r in records and (not args.record or any(s in r for s in args.record))]
    files = tracked_files()
    sandbox = tempfile.mkdtemp(prefix="regenerate-records-")
    t0 = time.monotonic()
    copy_tree(files, sandbox)
    env = dict(os.environ)
    env["PATH"] = os.path.dirname(sys.executable) + os.pathsep + env.get("PATH", "")
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    gd = git_dir()
    if gd:
        env["GIT_DIR"] = gd
    lines.append(f"copied {len(files)} tracked files in {time.monotonic() - t0:.1f}s; git history from "
                 f"{'GIT_DIR' if gd else 'nowhere (not a git checkout)'}")

    for rec in selected:
        entry = manifest[rec]
        label = f" [{entry['status']}]" if entry.get("status") else ""
        for step in entry.get("steps", []):
            cmd = " ".join(step["run"])
            missing = missing_inputs(step)
            if missing:
                what = ", ".join(f"${v} unset" if p is None else (f"commit {p}" if v == "commit" else os.path.basename(p))
                                 for v, p in missing)
                if step.get("no_public_source"):
                    # Not obtainable from any public copy: listed with the reason, never a CI failure,
                    # because no fetch step could supply it.
                    msg = f"requires external data ({what}); no public source: {step['no_public_source']}"
                else:
                    msg = f"requires external data ({what}); fetch: {step.get('fetch', 'see the record README')}"
                if args.require_external and not step.get("no_public_source"):
                    failures.append(f"{rec}: {cmd}: {msg}")
                lines.append(f"EXTERNAL {rec}: {cmd}: {msg}")
                continue
            seconds, problems = run_step(sandbox, rec, step, env)
            for p in problems:
                failures.append(f"{rec}: {cmd}: {p}")
            lines.append(f"{'FAIL' if problems else 'ok':8s} {rec}: {cmd} ({seconds:.1f}s){label}")
        for gen, why in (entry.get("not_run") or {}).items():
            lines.append(f"NOT RUN  {rec}: {gen}: {why}")
        if entry.get("partial"):
            lines.append(f"PARTIAL  {rec}: {entry['partial']}")

    changed, added = compare(sandbox, files)
    for rel in changed:
        failures.append(f"{rel}: regenerated bytes differ from the committed file")
    for rel in added:
        failures.append(f"{rel}: written by regeneration but not committed")
    for rec in without:
        lines.append(f"NO GENERATOR {rec}")

    print("\n".join(lines))
    print(f"\n{len(selected)} records checked in {time.monotonic() - t0:.1f}s; "
          f"{len(without)} record directories have no regenerator.")
    if args.keep:
        print(f"copy kept at {sandbox}")
    else:
        shutil.rmtree(sandbox, ignore_errors=True)
    if failures:
        print(f"\nFAILED ({len(failures)}):", file=sys.stderr)
        for f in failures:
            print(f"  {f}", file=sys.stderr)
        return 1
    print("ok: every checked record regenerates to its committed bytes")
    return 0


if __name__ == "__main__":
    sys.exit(main())
