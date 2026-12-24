#!/usr/bin/env python3
"""Resolve a validated artifact version without treating a tag's v prefix as part of it."""
import argparse
import os
from pathlib import Path
import re

RELEASE = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?")


def validate(value):
    if not RELEASE.fullmatch(value) or "SNAPSHOT" in value.upper():
        raise ValueError("a non-snapshot semantic artifact version is required")
    return value


def container_version(ref_type, ref_name, declared):
    if ref_type != "tag":
        if not RELEASE.fullmatch(declared):
            raise ValueError("invalid declared artifact version")
        return declared
    if ref_name != "v" + declared:
        raise ValueError("release tag does not match gradle.properties version")
    return validate(declared)


def release_version(ref_type, ref_name, declared, requested, dry_run):
    if dry_run:
        return validate(requested or declared)
    if ref_type != "tag" or requested:
        raise ValueError("live publication requires a matching tag and no version override")
    return container_version(ref_type, ref_name, declared)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--container", action="store_true")
    args = parser.parse_args()
    matches = re.findall(r"^version\s*=\s*(\S+)\s*$", Path("gradle.properties").read_text(), re.M)
    if len(matches) != 1:
        raise ValueError("gradle.properties must declare exactly one version")
    ref_type, ref_name = os.environ.get("GITHUB_REF_TYPE", "branch"), os.environ.get("GITHUB_REF_NAME", "local")
    if args.container:
        value = container_version(ref_type, ref_name, matches[0])
    else:
        dry = os.environ.get("RELEASE_DRY_RUN", "false")
        if dry not in ("true", "false"):
            raise ValueError("RELEASE_DRY_RUN must be true or false")
        value = release_version(ref_type, ref_name, matches[0], os.environ.get("RELEASE_VERSION", ""), dry == "true")
    if os.environ.get("GITHUB_OUTPUT"):
        with open(os.environ["GITHUB_OUTPUT"], "a") as output:
            output.write(f"version={value}\n")
    print(value)


if __name__ == "__main__":
    main()
