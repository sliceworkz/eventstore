"""A repository's code scan configuration, .github/code-scan.yaml, and the rules lock of the Software Factory."""
from __future__ import annotations

import os
from dataclasses import dataclass, field

import yaml

HERE = os.path.dirname(os.path.abspath(__file__))
RULES_LOCK = os.path.join(HERE, "rules.lock")
DOCKERFILE = os.path.join(HERE, "semgrep", "Dockerfile")
SLICEWORKZ_RULES = os.path.join(HERE, "sliceworkz-rules")


class ConfigError(Exception):
    """A configuration the scan refuses to run with; a repository fixes it, whatever the gate says."""


@dataclass(frozen=True)
class Exclusion:
    rule: str
    reason: str


@dataclass(frozen=True)
class Config:
    rulesets: tuple[str, ...]
    exclusions: tuple[Exclusion, ...] = ()
    ignore: tuple[str, ...] = field(default=())

    def exclusion(self, rule: str) -> Exclusion | None:
        return next((e for e in self.exclusions if e.rule == rule), None)


@dataclass(frozen=True)
class RulesLock:
    repository: str
    commit: str
    rulesets: dict[str, tuple[str, ...]]
    exclude_folders: tuple[str, ...]


def _strings(value, what: str) -> tuple[str, ...]:
    if value is None:
        return ()
    if not isinstance(value, list) or not all(isinstance(v, str) and v.strip() for v in value):
        raise ConfigError(f"{what} must be a list of non-empty strings")
    return tuple(v.strip() for v in value)


def load_lock(path: str = RULES_LOCK) -> RulesLock:
    with open(path, encoding="utf-8") as f:
        data = yaml.safe_load(f) or {}
    commit = str(data.get("commit", ""))
    if len(commit) != 40 or any(c not in "0123456789abcdef" for c in commit):
        raise ConfigError(f"{path}: commit must be a full commit id")
    rulesets = {str(k): _strings(v, f"{path}: rulesets.{k}") for k, v in (data.get("rulesets") or {}).items()}
    if not rulesets:
        raise ConfigError(f"{path}: no rulesets")
    return RulesLock(repository=str(data["repository"]), commit=commit, rulesets=rulesets,
                     exclude_folders=_strings(data.get("exclude-folders"), f"{path}: exclude-folders"))


def parse(data, lock: RulesLock, source: str = ".github/code-scan.yaml") -> Config:
    """The configuration, checked: a ruleset the lock does not know, an exclusion without a reason or a key nobody
    reads is refused, so a mistake does not silently scan less than the repository thinks it does."""
    if not isinstance(data, dict):
        raise ConfigError(f"{source}: expected a mapping with rulesets:")
    unknown = set(data) - {"rulesets", "exclude-rules", "paths"}
    if unknown:
        raise ConfigError(f"{source}: unknown keys {', '.join(sorted(unknown))}")
    rulesets = _strings(data.get("rulesets"), f"{source}: rulesets")
    if not rulesets:
        raise ConfigError(f"{source}: rulesets: names no rule set ({', '.join(sorted(lock.rulesets))})")
    for name in rulesets:
        if name not in lock.rulesets:
            raise ConfigError(f"{source}: unknown rule set {name!r}; known: {', '.join(sorted(lock.rulesets))}")
    exclusions: list[Exclusion] = []
    for i, entry in enumerate(data.get("exclude-rules") or []):
        where = f"{source}: exclude-rules[{i}]"
        if not isinstance(entry, dict) or set(entry) - {"id", "reason"}:
            raise ConfigError(f"{where} must have id: and reason: only")
        rule, reason = str(entry.get("id") or "").strip(), str(entry.get("reason") or "").strip()
        if not rule:
            raise ConfigError(f"{where} has no id")
        if not reason:
            raise ConfigError(f"{where} ({rule}) has no reason: every rule left out says why")
        if any(e.rule == rule for e in exclusions):
            raise ConfigError(f"{where}: {rule} is excluded twice")
        exclusions.append(Exclusion(rule, reason))
    paths = data.get("paths") or {}
    if not isinstance(paths, dict) or set(paths) - {"ignore"}:
        raise ConfigError(f"{source}: paths: takes ignore: only")
    return Config(rulesets=rulesets, exclusions=tuple(exclusions),
                  ignore=_strings(paths.get("ignore"), f"{source}: paths.ignore"))


def load(path: str, lock: RulesLock) -> Config:
    if not os.path.isfile(path):
        raise ConfigError(f"{path} does not exist: a repository's code scan is configured there")
    with open(path, encoding="utf-8") as f:
        try:
            data = yaml.safe_load(f)
        except yaml.YAMLError as e:
            raise ConfigError(f"{path}: {e}") from e
    return parse(data, lock, path)


def image(dockerfile: str = DOCKERFILE) -> str:
    """The Semgrep image, as the Dockerfile Dependabot keeps current names it, digest included."""
    with open(dockerfile, encoding="utf-8") as f:
        for line in f:
            if line.strip().upper().startswith("FROM "):
                ref = line.split()[1]
                if "@sha256:" not in ref:
                    raise ConfigError(f"{dockerfile}: the image must be pinned by digest")
                return ref
    raise ConfigError(f"{dockerfile} names no image")
