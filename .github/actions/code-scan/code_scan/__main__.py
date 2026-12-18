"""python -m code_scan scan: scan a repository with Semgrep CE and write findings.json, the reports and the summary.
python -m code_scan test-rules: test the Sliceworkz rules against their test files.
python -m code_scan copy / verify-copy: write the copy a repository keeps of the scan, and check one.

Exit codes: 0 a scan that ran (with findings or not, unless the gate says otherwise), 1 findings that reach the gate
(--fail-on), 2 a configuration the scan refuses, 3 a scan that failed."""
from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
from datetime import datetime, timezone

from . import config as C, findings as F, report, rules, runner, sarif


def _git(repo: str, *args: str) -> str:
    done = subprocess.run(["git", *args], cwd=repo, capture_output=True, text=True)
    return done.stdout.strip() if done.returncode == 0 else ""


def _append(path: str | None, text: str) -> None:
    if path:
        with open(path, "a", encoding="utf-8") as f:
            f.write(text)


def scan(a: argparse.Namespace) -> int:
    repo = os.path.abspath(a.repo)
    out = os.path.abspath(a.out)
    os.makedirs(out, exist_ok=True)
    try:
        lock = C.load_lock(a.rules_lock)
        cfg = C.load(os.path.join(repo, a.config), lock)
        image = C.image(a.dockerfile)
    except C.ConfigError as e:
        print(f"::error title=code scan configuration::{e}")
        return 2
    cache = os.path.abspath(a.rules_cache or os.path.join(tempfile.gettempdir(), "code-scan-rules"))
    work = tempfile.mkdtemp(prefix="code-scan-")
    try:
        try:
            checkout = rules.fetch(lock, cache)
            configs = rules.assemble(lock, checkout, cfg.rulesets, work, a.sliceworkz_rules)
        except (C.ConfigError, subprocess.CalledProcessError) as e:
            print(f"::error title=code scan rules::{e}")
            return 3
        raw_json, raw_sarif = os.path.join(work, "semgrep.json"), os.path.join(work, "semgrep.sarif")
        prefix = runner.command(a.semgrep, image, [repo, work], repo)
        log = os.path.join(out, "semgrep.log")
        code = runner.run(prefix, runner.semgrep_args(configs, cfg.ignore, raw_json, raw_sarif, a.baseline_commit),
                          repo, log)
        if code != 0 or not os.path.isfile(raw_json):
            print("::group::Semgrep's log, its last lines")
            for line in runner.tail(log):
                print(line)
            print("::endgroup::")
            print(f"::error title=code scan::Semgrep failed (exit code {code}): its log is above and in the reports")
            return 3
        with open(raw_json, encoding="utf-8") as f:
            semgrep = json.load(f)
        changed = None
        if a.baseline_commit:
            changed = _git(repo, "diff", "--name-only", a.baseline_commit, "HEAD").splitlines()
        result = F.normalize(semgrep, cfg, repo, changed)
        document = F.document(
            result, cfg, repository=a.repository or os.environ.get("GITHUB_REPOSITORY", os.path.basename(repo)),
            commit=a.commit or _git(repo, "rev-parse", "HEAD"),
            ref=a.ref or os.environ.get("GITHUB_REF_NAME", "") or _git(repo, "rev-parse", "--abbrev-ref", "HEAD"),
            scanned_at=datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            semgrep_version=semgrep.get("version") or runner.version(prefix),
            rules=f"semgrep-rules@{lock.commit[:8]}", baseline=a.baseline_commit)
        with open(os.path.join(out, "findings.json"), "w", encoding="utf-8") as f:
            json.dump(document, f, indent=2)
            f.write("\n")
        with open(raw_sarif, encoding="utf-8") as f:
            reported = sarif.reported(json.load(f), document["findings"])
        with open(os.path.join(out, "code-scan.sarif"), "w", encoding="utf-8") as f:
            json.dump(reported, f, indent=2)
        shutil.copyfile(raw_json, os.path.join(out, "semgrep.json"))
    finally:
        shutil.rmtree(work, ignore_errors=True)
    for line in report.annotations(document):
        print(line)
    text = report.summary(document, os.environ.get("GITHUB_SERVER_URL", "https://github.com"))
    with open(os.path.join(out, "summary.md"), "w", encoding="utf-8") as f:
        f.write(text)
    _append(os.environ.get("GITHUB_STEP_SUMMARY"), text)
    counts = document["counts"]
    _append(os.environ.get("GITHUB_OUTPUT"),
            f"findings={sum(counts[s] for s in F.SEVERITIES)}\nerrors={counts['error']}\n"
            f"findings-json={os.path.join(out, 'findings.json')}\nsarif={os.path.join(out, 'code-scan.sarif')}\n")
    print(f"code scan: {counts['error']} error, {counts['warning']} warning, {counts['info']} info, "
          f"{counts['suppressed']} suppressed, {counts['excluded']} excluded -> {out}")
    return 1 if report.failed_gate(document, a.fail_on) else 0


def test_rules(a: argparse.Namespace) -> int:
    """semgrep --test over the Sliceworkz rules, each of which needs a test file beside it, of the same name."""
    folder = os.path.abspath(a.sliceworkz_rules)
    untested, count = [], 0
    for root, _, files in os.walk(folder):
        for name in files:
            if rules.is_rule_file(name):
                count += 1
                stem = os.path.splitext(name)[0]
                if not any(os.path.splitext(f)[0] == stem and not rules.is_rule_file(f) for f in files):
                    untested.append(os.path.relpath(os.path.join(root, name), folder))
    if untested:
        for path in sorted(untested):
            print(f"::error file={os.path.relpath(os.path.join(folder, path))},title=untested rule::"
                  "A Sliceworkz rule needs a test file beside it, of the same name, marking ruleid: and ok: lines")
        return 1
    if not count:
        print("no Sliceworkz rules to test")
        return 0
    try:
        image = C.image(a.dockerfile)
    except C.ConfigError as e:
        print(f"::error title=code scan configuration::{e}")
        return 2
    prefix = runner.command(a.semgrep, image, [folder], folder)
    return subprocess.run([*prefix, "--test", "--metrics=off", "--disable-version-check", folder],
                          cwd=folder).returncode


def copy(a: argparse.Namespace) -> int:
    from . import distribution
    manifest = distribution.build(a.out, version=a.version, commit=a.commit, path=a.path)
    print(f"{len(manifest['files'])} files copied into {a.out}")
    return 0


def verify_copy(a: argparse.Namespace) -> int:
    from . import distribution
    problems = distribution.verify(a.dir)
    for problem in problems:
        print(f"::error title=code scan copy::{problem}: this copy is generated by the Software Factory and is "
              "replaced by its pull requests; change the scan there")
    return 2 if problems else 0


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="python -m code_scan")
    sub = p.add_subparsers(dest="command", required=True)
    s = sub.add_parser("scan", help="scan a repository")
    s.add_argument("--repo", default=".", help="the repository to scan (default: the current directory)")
    s.add_argument("--config", default=".github/code-scan.yaml", help="its configuration, relative to --repo")
    s.add_argument("--out", default="code-scan-reports", help="where findings.json and the reports go")
    s.add_argument("--baseline-commit", default=None, help="report only what was added since this commit")
    s.add_argument("--fail-on", choices=("none", "error", "warning", "info"), default="none")
    s.add_argument("--semgrep", default=None,
                   help="a Semgrep command to run instead of the pinned image, for a local run")
    s.add_argument("--rules-cache", default=None, help="where the community rules are kept between runs")
    s.add_argument("--repository", default=None)
    s.add_argument("--commit", default=None)
    s.add_argument("--ref", default=None)
    s.add_argument("--rules-lock", default=C.RULES_LOCK, help=argparse.SUPPRESS)
    s.add_argument("--dockerfile", default=C.DOCKERFILE, help=argparse.SUPPRESS)
    s.add_argument("--sliceworkz-rules", default=C.SLICEWORKZ_RULES, help=argparse.SUPPRESS)
    t = sub.add_parser("test-rules", help="test the Sliceworkz rules against their test files")
    t.add_argument("--semgrep", default=None, help="a Semgrep command to run instead of the pinned image")
    t.add_argument("--dockerfile", default=C.DOCKERFILE, help=argparse.SUPPRESS)
    t.add_argument("--sliceworkz-rules", default=C.SLICEWORKZ_RULES, help=argparse.SUPPRESS)
    c = sub.add_parser("copy", help="write the copy a repository keeps of the scan")
    c.add_argument("--out", required=True)
    c.add_argument("--version", required=True)
    c.add_argument("--commit", required=True)
    c.add_argument("--path", default=".github/actions/code-scan", help="where the copy sits in the repository")
    v = sub.add_parser("verify-copy", help="check a copy against its manifest")
    v.add_argument("dir")
    a = p.parse_args(argv)
    return {"scan": scan, "test-rules": test_rules, "copy": copy, "verify-copy": verify_copy}[a.command](a)


if __name__ == "__main__":
    sys.exit(main())
