"""Semgrep's JSON output turned into findings.json: one small, stable format that the reports, the gate and the
Software Supply Chain Status page read, whatever Semgrep's own output does between versions.

Semgrep runs with --disable-nosem, so it reports the findings a nosemgrep comment would hide too; deciding here which
ones are suppressed is what lets the report list every suppression with its reason, and refuse one without."""
from __future__ import annotations

import hashlib
import os
import re
from dataclasses import dataclass, field

from .config import Config
from .rules import COMMUNITY, SLICEWORKZ

FORMAT_VERSION = 1
SEVERITIES = ("error", "warning", "info")
NO_REASON = "sliceworkz.nosemgrep-without-reason"
_SEVERITY = {"CRITICAL": "error", "HIGH": "error", "ERROR": "error", "MEDIUM": "warning", "WARNING": "warning",
             "LOW": "info", "INFO": "info", "INVENTORY": "info", "EXPERIMENT": "info"}
# a nosemgrep comment as Semgrep reads it, and the reason this scan asks for after the rule ids: nosemgrep: id -- why
_NOSEM = re.compile(r"\bnosem(?:grep)?\b(?:\s*:\s*(?P<ids>[\w.\-]+(?:\s*,\s*[\w.\-]+)*))?(?:\s+--\s*(?P<reason>.*))?")
# the same, where it is a comment and not a word in prose: after a comment marker of one of the languages scanned, or
# at the start of a block comment's continuation line ( * nosemgrep)
_NOSEM_COMMENT = re.compile(r"(?:(?://|#|/\*|<!--|--|;)|^\s*\*)\s*nosem(?:grep)?\b")


@dataclass(frozen=True)
class Nosem:
    ids: tuple[str, ...]   # empty: every rule
    reason: str

    def covers(self, rule: str) -> bool:
        return not self.ids or any(rule == i or rule.endswith("." + i) for i in self.ids)


@dataclass
class Result:
    findings: list[dict] = field(default_factory=list)
    suppressed: list[dict] = field(default_factory=list)
    excluded: dict[str, int] = field(default_factory=dict)
    scan_errors: list[dict] = field(default_factory=list)
    scanned_files: int = 0


def rule_id(check_id: str) -> str:
    """The rule's id without the path of the directory Semgrep read it from: java.jjwt.security.jjwt-none-alg, or
    sliceworkz.<folders>.<id> for a Sliceworkz rule."""
    for marker, prefix in ((SLICEWORKZ + ".", "sliceworkz."), (COMMUNITY + ".", "")):
        at = check_id.rfind(marker)
        if at >= 0:
            return prefix + check_id[at + len(marker):]
    return check_id


def severity(value: str) -> str:
    return _SEVERITY.get(str(value).upper(), "warning")


def nosem_in(line: str) -> Nosem | None:
    m = _NOSEM.search(line)
    if not m:
        return None
    ids = tuple(i.strip() for i in (m.group("ids") or "").split(",") if i.strip())
    return Nosem(ids, (m.group("reason") or "").strip().rstrip("*/->}").strip())


class Sources:
    """The scanned files' lines, read once each."""

    def __init__(self, root: str):
        self.root = root
        self._lines: dict[str, list[str]] = {}

    def lines(self, path: str) -> list[str]:
        if path not in self._lines:
            try:
                with open(os.path.join(self.root, path), encoding="utf-8", errors="replace") as f:
                    self._lines[path] = f.read().splitlines()
            except OSError:
                self._lines[path] = []
        return self._lines[path]

    def line(self, path: str, number: int) -> str:
        lines = self.lines(path)
        return lines[number - 1] if 0 < number <= len(lines) else ""


def _suppression(sources: Sources, path: str, line: int, rule: str) -> Nosem | None:
    """The nosemgrep comment covering a finding: on its first line or on the line above, as Semgrep places it."""
    for number in (line, line - 1):
        nosem = nosem_in(sources.line(path, number))
        if nosem and nosem.covers(rule):
            return nosem
    return None


def fingerprint(rule: str, path: str, text: str, occurrence: int) -> str:
    """Stable while lines move: the rule, the file, the finding's first line as written and which occurrence of that
    line it is. Semgrep CE's own fingerprint needs a login."""
    return hashlib.sha256(f"{rule}\0{path}\0{text.strip()}\0{occurrence}".encode()).hexdigest()[:32]


def normalize(semgrep: dict, config: Config, root: str, nosem_paths: list[str] | None = None) -> Result:
    """The findings of one Semgrep run, with excluded rules dropped and counted, suppressed findings set apart, and a
    finding added for every nosemgrep comment without a rule id or a reason, in nosem_paths (every scanned file when
    None)."""
    sources = Sources(root)
    out = Result()
    seen: dict[tuple[str, str, str], int] = {}
    for r in sorted(semgrep.get("results", []), key=lambda r: (r["path"], r["start"]["line"], r["check_id"])):
        rule, path, line = rule_id(r["check_id"]), r["path"], r["start"]["line"]
        exclusion = config.exclusion(rule)
        if exclusion:
            out.excluded[rule] = out.excluded.get(rule, 0) + 1
            continue
        nosem = _suppression(sources, path, line, rule)
        if nosem:
            out.suppressed.append({"rule": rule, "path": path, "line": line, "reason": nosem.reason})
            continue
        text = sources.line(path, line)
        key = (rule, path, text.strip())
        seen[key] = seen.get(key, 0) + 1
        extra = r.get("extra", {})
        out.findings.append({"rule": rule, "severity": severity(extra.get("severity", "")), "path": path,
                             "line": line, "endLine": r.get("end", {}).get("line", line),
                             "message": " ".join(str(extra.get("message", "")).split()),
                             "fingerprint": fingerprint(rule, path, text, seen[key])})
    scanned = semgrep.get("paths", {}).get("scanned", [])
    out.scanned_files = len(scanned)
    for path in sorted(scanned if nosem_paths is None else set(nosem_paths) & set(scanned)):
        for number, text in enumerate(sources.lines(path), start=1):
            if not _NOSEM_COMMENT.search(text):
                continue
            nosem = nosem_in(text)
            if nosem and (not nosem.ids or not nosem.reason):
                missing = "rule id and no reason" if not nosem.ids and not nosem.reason else \
                    "rule id" if not nosem.ids else "reason"
                out.findings.append({"rule": NO_REASON, "severity": "error", "path": path, "line": number,
                                     "endLine": number,
                                     "message": f"This nosemgrep comment has no {missing}: write "
                                                "'nosemgrep: <rule id> -- <why the finding does not apply here>'.",
                                     "fingerprint": fingerprint(NO_REASON, path, text, 1)})
    for e in semgrep.get("errors", []):
        location = (e.get("spans") or [{}])[0]
        out.scan_errors.append({"type": str(e.get("type", "")).strip("[]'\" ") or "error",
                                "path": e.get("path") or location.get("file"),
                                "message": " ".join(str(e.get("message", "")).split())[:300]})
    out.findings.sort(key=lambda f: (SEVERITIES.index(f["severity"]), f["path"], f["line"], f["rule"]))
    return out


def document(result: Result, config: Config, *, repository: str, commit: str, ref: str, scanned_at: str,
             semgrep_version: str, rules: str, baseline: str | None) -> dict:
    counts = {s: sum(1 for f in result.findings if f["severity"] == s) for s in SEVERITIES}
    counts["suppressed"] = len(result.suppressed)
    counts["excluded"] = sum(result.excluded.values())
    return {
        "formatVersion": FORMAT_VERSION,
        "tool": {"name": "semgrep", "version": semgrep_version, "rules": rules},
        "repository": repository, "commit": commit, "ref": ref, "scannedAt": scanned_at,
        # a pull request's scan lists only what it adds (Semgrep's --baseline-commit); a branch's lists everything
        "scope": {"kind": "changes", "baselineCommit": baseline} if baseline else {"kind": "full"},
        "rulesets": list(config.rulesets),
        "scannedFiles": result.scanned_files,
        "counts": counts,
        "findings": [dict(f, new=bool(baseline)) for f in result.findings],
        "suppressed": result.suppressed,
        "excludedRules": [{"rule": e.rule, "reason": e.reason, "findings": result.excluded.get(e.rule, 0)}
                          for e in config.exclusions],
        "scanErrors": result.scan_errors,
    }
