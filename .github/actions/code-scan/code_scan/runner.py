"""Running Semgrep: in the pinned image by default, or a Semgrep on the PATH for a local run."""
from __future__ import annotations

import os
import shlex
import subprocess

# Seconds a rule may take on one file. Semgrep's own 5 is too short for a taint rule on a script of thousands of lines: the
# rule is then skipped on that file, and the scan is incomplete.
RULE_TIMEOUT = 30


def semgrep_args(configs: list[str], ignore: tuple[str, ...], json_out: str, sarif_out: str,
                 baseline: str | None) -> list[str]:
    args = ["scan", "--metrics=off", "--disable-version-check", "--disable-nosem", "--oss-only", "--quiet",
            "--timeout", str(RULE_TIMEOUT)]
    for config in configs:
        args += ["--config", config]
    for pattern in ignore:
        args += ["--exclude", pattern]
    if baseline:
        args += ["--baseline-commit", baseline]
    return args + ["--json-output", json_out, "--sarif-output", sarif_out]


def docker_prefix(image: str, mounts: list[str], workdir: str) -> list[str]:
    """docker run with every path mounted at the same path inside, so the paths Semgrep reports and the paths the scan
    reads agree, as the runner's user so what it writes is the job's, and without a network: the rules are local and
    metrics are off, so a Semgrep that tried to reach out would fail rather than send anything. The image expects the
    code at /src and changes into it; SEMGREP_SRC_DIRECTORY names the working directory instead, so nothing moves."""
    prefix = ["docker", "run", "--rm", "--network", "none", "--user", f"{os.getuid()}:{os.getgid()}",
              "-e", "HOME=/tmp", "-e", "SEMGREP_SEND_METRICS=off",
              "-e", f"SEMGREP_SRC_DIRECTORY={os.path.abspath(workdir)}"]
    for path in dict.fromkeys(os.path.abspath(m) for m in mounts):
        prefix += ["-v", f"{path}:{path}"]
    return prefix + ["-w", os.path.abspath(workdir), image, "semgrep"]


def command(semgrep: str | None, image: str, mounts: list[str], workdir: str) -> list[str]:
    return shlex.split(semgrep) if semgrep else docker_prefix(image, mounts, workdir)


def version(prefix: list[str]) -> str:
    done = subprocess.run([*prefix, "--version"], capture_output=True, text=True)
    return done.stdout.strip().splitlines()[-1] if done.returncode == 0 and done.stdout.strip() else "unknown"


def run(prefix: list[str], args: list[str], cwd: str, log: str) -> int:
    """Semgrep's exit code: 0 whether or not it found anything (no --error), anything else a scan that failed. Its own
    report on the console is dropped, since the findings are reported from findings.json; what it writes on stderr
    goes to log."""
    with open(log, "w", encoding="utf-8") as f:
        return subprocess.run([*prefix, *args], cwd=cwd, stdout=subprocess.DEVNULL, stderr=f).returncode


def tail(log: str, lines: int = 40) -> list[str]:
    try:
        with open(log, encoding="utf-8", errors="replace") as f:
            return f.read().splitlines()[-lines:]
    except OSError:
        return []
