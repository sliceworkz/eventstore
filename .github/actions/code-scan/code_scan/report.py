"""What a scan tells the people reading its run: an annotation per finding on its line, and the job summary."""
from __future__ import annotations

from .findings import SEVERITIES

ANNOTATIONS_PER_LEVEL = 10   # what GitHub shows per step and level; the rest is in the summary and the artifact
_COMMAND = {"error": "error", "warning": "warning", "info": "notice"}
_HEADING = {"error": "Errors", "warning": "Warnings", "info": "Info"}


def _escape_data(value: str) -> str:
    return value.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def _escape_property(value: str) -> str:
    return _escape_data(value).replace(":", "%3A").replace(",", "%2C")


def annotations(document: dict) -> list[str]:
    """Workflow commands, the most severe first, at most ANNOTATIONS_PER_LEVEL per level."""
    lines = []
    for level in SEVERITIES:
        for f in [f for f in document["findings"] if f["severity"] == level][:ANNOTATIONS_PER_LEVEL]:
            props = ",".join(f"{k}={_escape_property(str(v))}" for k, v in (
                ("file", f["path"]), ("line", f["line"]), ("endLine", f.get("endLine", f["line"])),
                ("title", f["rule"])))
            lines.append(f"::{_COMMAND[level]} {props}::{_escape_data(f['message'])}")
    return lines


def _cell(value) -> str:
    return str(value).replace("|", "\\|").replace("\n", " ")


def _link(document: dict, server: str, path: str, line: int) -> str:
    if not (server and "/" in document.get("repository", "") and document.get("commit")):
        return f"`{path}:{line}`"
    return f"[`{path}:{line}`]({server}/{document['repository']}/blob/{document['commit']}/{path}#L{line})"


def summary(document: dict, server: str = "https://github.com") -> str:
    counts, scope = document["counts"], document["scope"]
    total = sum(counts[s] for s in SEVERITIES)
    what = "added by this change" if scope["kind"] == "changes" else "in the code"
    out = ["## Code scan", ""]
    if total == 0:
        out.append(f"No findings {what}: {document['scannedFiles']} files scanned with "
                   f"{', '.join(document['rulesets'])}.")
    else:
        out.append(f"**{total} finding{'s' if total != 1 else ''} {what}**: "
                   + ", ".join(f"{counts[s]} {s}" for s in SEVERITIES if counts[s])
                   + f". {document['scannedFiles']} files scanned with {', '.join(document['rulesets'])}.")
        shown = sum(min(counts[s], ANNOTATIONS_PER_LEVEL) for s in SEVERITIES)
        if shown < total:
            out.append(f"\n{total - shown} of them are not annotated on their line (GitHub shows "
                       f"{ANNOTATIONS_PER_LEVEL} per level): all are below and in the code-scan-reports artifact.")
        for level in SEVERITIES:
            rows = [f for f in document["findings"] if f["severity"] == level]
            if rows:
                out += ["", f"### {_HEADING[level]}", "", "| Rule | Where | Finding |", "|---|---|---|"]
                out += [f"| `{f['rule']}` | {_link(document, server, f['path'], f['line'])} | {_cell(f['message'])} |"
                        for f in rows]
    if document["suppressed"]:
        out += ["", f"<details><summary>{len(document['suppressed'])} suppressed on their line</summary>", "",
                "| Rule | Where | Reason |", "|---|---|---|"]
        out += [f"| `{s['rule']}` | {_link(document, server, s['path'], s['line'])} | {_cell(s['reason'] or '—')} |"
                for s in document["suppressed"]]
        out += ["", "</details>"]
    if document["excludedRules"]:
        out += ["", f"<details><summary>{len(document['excludedRules'])} rules left out in "
                    ".github/code-scan.yaml</summary>", "", "| Rule | Findings left out | Reason |", "|---|---|---|"]
        out += [f"| `{e['rule']}` | {e['findings']} | {_cell(e['reason'])} |" for e in document["excludedRules"]]
        out += ["", "</details>"]
        idle = [e["rule"] for e in document["excludedRules"] if not e["findings"]]
        if idle and document["scope"]["kind"] == "full":
            out += ["", "Left out, and found nothing to leave out: " + ", ".join(f"`{r}`" for r in idle)
                    + ". A rule whose id changed is no longer left out under its old one."]
    if document["scanErrors"]:
        out += ["", f"<details><summary>{len(document['scanErrors'])} files or rules Semgrep could not read "
                    "completely</summary>", "",
                "Findings in these may be missing.", "", "| Kind | File | Message |", "|---|---|---|"]
        out += [f"| {_cell(e['type'])} | `{_cell(e['path'] or '—')}` | {_cell(e['message'])} |"
                for e in document["scanErrors"]]
        out += ["", "</details>"]
    tool = document["tool"]
    out += ["", f"<sub>Semgrep {tool['version']}, {tool['rules']}.</sub>", ""]
    return "\n".join(out)


def failed_gate(document: dict, fail_on: str) -> bool:
    """Whether the findings reach the gate: none, error, warning or info (each including the levels above it)."""
    if fail_on == "none":
        return False
    levels = SEVERITIES[:SEVERITIES.index(fail_on) + 1]
    return any(document["counts"][level] for level in levels)
