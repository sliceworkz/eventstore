"""The rules a scan runs: the community rules at the locked commit and the Sliceworkz rules, gathered into one
directory each, holding rule files only."""
from __future__ import annotations

import os
import shutil
import subprocess

from .config import ConfigError, RulesLock, SLICEWORKZ_RULES

COMMUNITY = "semgrep-community-rules"
SLICEWORKZ = "sliceworkz-rules"
_NOT_RULES = (".test.yaml", ".test.yml")


def fetch(lock: RulesLock, cache: str) -> str:
    """A checkout of the community rules at the locked commit, under cache/<commit>, reused when it is there."""
    target = os.path.join(cache, lock.commit)
    if os.path.isdir(os.path.join(target, ".git")) and _head(target) == lock.commit:
        return target
    shutil.rmtree(target, ignore_errors=True)
    os.makedirs(target)
    for args in (["init", "--quiet"], ["remote", "add", "origin", lock.repository],
                 ["fetch", "--quiet", "--depth", "1", "origin", lock.commit],
                 ["-c", "advice.detachedHead=false", "checkout", "--quiet", "FETCH_HEAD"]):
        subprocess.run(["git", *args], cwd=target, check=True)
    if _head(target) != lock.commit:
        raise ConfigError(f"the community rules fetched are not at {lock.commit}")
    return target


def _head(path: str) -> str:
    return subprocess.run(["git", "rev-parse", "HEAD"], cwd=path, capture_output=True, text=True).stdout.strip()


def is_rule_file(name: str) -> bool:
    return name.endswith((".yaml", ".yml")) and not name.endswith(_NOT_RULES)


def _copy_rules(source: str, target: str, skip_folders: tuple[str, ...] = ()) -> int:
    copied = 0
    for root, dirs, files in os.walk(source):
        dirs[:] = sorted(d for d in dirs if d not in skip_folders and not d.startswith("."))
        for name in sorted(files):
            if is_rule_file(name):
                relative = os.path.relpath(os.path.join(root, name), source)
                os.makedirs(os.path.dirname(os.path.join(target, relative)), exist_ok=True)
                shutil.copyfile(os.path.join(root, name), os.path.join(target, relative))
                copied += 1
    return copied


def assemble(lock: RulesLock, checkout: str, rulesets: tuple[str, ...], work: str,
             sliceworkz: str = SLICEWORKZ_RULES) -> list[str]:
    """The rule directories to hand to Semgrep, one --config each: the community rules of the named rule sets, without
    the folders the lock leaves out and without the rules' own test files, and the Sliceworkz rules if there are any.
    The directories' names are what findings.rule_id strips off again."""
    configs = []
    community = os.path.join(work, COMMUNITY)
    shutil.rmtree(community, ignore_errors=True)
    copied = 0
    for name in rulesets:
        for folder in lock.rulesets[name]:
            source = os.path.join(checkout, folder)
            if not os.path.isdir(source):
                raise ConfigError(f"rule set {name}: {folder} is not in the community rules at {lock.commit}")
            copied += _copy_rules(source, os.path.join(community, folder), lock.exclude_folders)
    if copied:
        configs.append(community)
    own = os.path.join(work, SLICEWORKZ)
    shutil.rmtree(own, ignore_errors=True)
    if os.path.isdir(sliceworkz) and _copy_rules(sliceworkz, own):
        configs.append(own)
    if not configs:
        raise ConfigError("no rules to run")
    return configs
