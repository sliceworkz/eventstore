# Code scanning

Every push and pull request is scanned with Semgrep CE by the code scan of the Sliceworkz Software Factory, in the
`code-scan` job of `.github/workflows/ci.yaml`. A finding of severity error fails the job, a required check on `develop`, so a pull request adding one cannot merge; warnings and info are only reported. It reports in annotations on the findings' lines, the job summary,
the `code-scan-reports` artifact, and alerts under *Security → Code scanning*, where GitHub opens and closes them as
findings come and go. On a pull request only what the pull request adds is reported. **The reference, with how to
configure it and deal with a finding: `docs/code-scanning.md` in `sliceworkz/software-factory`.**

This repository is public, so it cannot use the Software Factory's action, which lives in a private repository. It
keeps a copy in `.github/actions/code-scan/`, which the Software Factory replaces through a pull request with each of
its releases. **Never edit the copy**: the action refuses to run a copy that differs from its manifest.

*Release 2 · Tag* scans the release too, before anything is built or changed: the commit about to be released,
whole. A scan that cannot run stops the release with nothing changed, so no release goes out unscanned; its findings
are in that run's summary and `code-scan-reports` artifact, and one of severity error stops the release the same way. *Release 3 · Publish* scans the tag
again and attaches its `findings.json` to the GitHub release, beside the SBOM: the record of what the release was
scanned with and found.

## What is scanned here

`.github/code-scan.yaml` names the rule sets: Java, Python, Bash, Dockerfiles, the GitHub Actions workflows, and
secrets. Tests (`src/test`) are not scanned, nor the copy of the code scan, which is scanned in the Software Factory.

## What was decided

**Rules left out**, each with its reason in `.github/code-scan.yaml`:

| Rule | Why |
|---|---|
| `string-concat-in-list` | Long messages split over lines on purpose. |

**Findings suppressed on their line**, each with its reason in the `nosemgrep` comment there: `ElementTree` on this repository's own pom files (`.github/scripts/pin-own-releases.py`).

## Dealing with a finding

Fix it; or, when it is harmless in that one place, suppress it on its line with
`nosemgrep: <rule id> -- <why>`; or, when the rule does not fit this repository, leave it out in
`.github/code-scan.yaml` with its reason, and add it to the table above.
