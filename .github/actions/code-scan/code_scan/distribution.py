"""The copy of the code scan a repository that cannot use this private one's action keeps in itself (a public
repository, a project generated from a template): the action, the scan, its pinned image and rules, and a manifest
of what was copied, which the action checks before it runs. A copy is generated here and replaced by a pull request
the Software Factory opens; edited where it is, it refuses to run, so it cannot drift away from what is released."""
from __future__ import annotations

import hashlib
import json
import os
import shutil

from .config import HERE

ROOT = os.path.dirname(HERE)
ACTION = os.path.join(ROOT, ".github", "actions", "code-scan", "action.yml")
REQUIREMENTS = os.path.join(ROOT, "requirements.txt")
MANIFEST = "COPY-MANIFEST.json"
# the parts of the package a copy leaves out: what distributes the copies and updates the rules runs here only
NOT_COPIED = {"sync.py", "distribution.yaml"}

README = """# Code scan (generated)

A copy of the code scan of the Sliceworkz Software Factory, {version} ({commit}), which this repository runs as
`uses: ./{path}`. Every file here is generated: the Software Factory replaces the copy by a pull request when it
releases a new one, and the action refuses to run when a file differs from {manifest}. Change the scan in the
Software Factory, and this repository's configuration in `.github/code-scan.yaml`.
"""


def _sha256(path: str) -> str:
    with open(path, "rb") as f:
        return hashlib.sha256(f.read()).hexdigest()


def _package_files() -> list[tuple[str, str]]:
    """(source, path in the copy) for the scan's package, without caches and without what runs here only."""
    files = []
    for root, dirs, names in os.walk(HERE):
        dirs[:] = sorted(d for d in dirs if d != "__pycache__")
        for name in sorted(names):
            relative = os.path.relpath(os.path.join(root, name), HERE)
            if relative in NOT_COPIED or name.endswith(".pyc"):
                continue
            files.append((os.path.join(root, name), os.path.join("code_scan", relative)))
    return files


def build(target: str, *, version: str, commit: str, path: str) -> dict:
    """Write the copy into target, replacing whatever was there, and answer its manifest."""
    shutil.rmtree(target, ignore_errors=True)
    os.makedirs(target)
    sources = [(ACTION, "action.yml"), (REQUIREMENTS, "requirements.txt")] + _package_files()
    for source, relative in sources:
        os.makedirs(os.path.dirname(os.path.join(target, relative)) or target, exist_ok=True)
        shutil.copyfile(source, os.path.join(target, relative))
    with open(os.path.join(target, "README.md"), "w", encoding="utf-8") as f:
        f.write(README.format(version=version, commit=commit[:12], path=path, manifest=MANIFEST))
    files = {relative: _sha256(os.path.join(target, relative))
             for relative in sorted([r for _, r in sources] + ["README.md"])}
    manifest = {"source": "sliceworkz/software-factory", "version": version, "commit": commit, "files": files}
    with open(os.path.join(target, MANIFEST), "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2)
        f.write("\n")
    return manifest


def verify(target: str) -> list[str]:
    """What differs between a copy and its manifest: files edited, missing or added. Empty for an intact copy."""
    try:
        with open(os.path.join(target, MANIFEST), encoding="utf-8") as f:
            listed = json.load(f)["files"]
    except (OSError, ValueError, KeyError) as e:
        return [f"{MANIFEST} cannot be read: {e}"]
    problems = []
    for relative, digest in sorted(listed.items()):
        full = os.path.join(target, relative)
        if not os.path.isfile(full):
            problems.append(f"{relative} is missing")
        elif _sha256(full) != digest:
            problems.append(f"{relative} was edited")
    for root, dirs, names in os.walk(target):
        dirs[:] = [d for d in dirs if d != "__pycache__"]
        for name in names:
            relative = os.path.relpath(os.path.join(root, name), target)
            if relative != MANIFEST and relative not in listed and not name.endswith(".pyc"):
                problems.append(f"{relative} was added")
    return problems
