#!/usr/bin/env python3
"""The release notes of a Sliceworkz repository (docs/release-notes.md in sliceworkz/software-factory).

Plain Python, standard library only: it runs from a copy in each repository (.github/release-notes/), which checks
itself against its COPY-MANIFEST.json before it does anything, and here, in the Software Factory, for the trial and
the release train's check.

    write  --version X.Y.Z        Release 2 · Tag: the notes of this version on top of RELEASE-NOTES.md
    body   --version X.Y.Z --out  Release 3 · Publish: the GitHub release body of one version
    trial  --from vA --to vB      the notes of a past release, written and checked, on stdout; nothing is changed
    facts  --from vA --to vB      what the model would be given, on stdout
    check                         one small call to the router: do the URL, the key and the model work

The router is named by three secrets in the environment: RELEASE_NOTES_LLM_URL (Anthropic Messages API compatible,
/v1/messages is appended), RELEASE_NOTES_LLM_KEY and RELEASE_NOTES_LLM_MODEL. None of them is ever printed.
Pull requests are read with GH_TOKEN (pull-requests: read) from GITHUB_API_URL.
"""
from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
# nosemgrep: use-defused-xml -- the poms of our own repositories; ElementTree resolves no external entities
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path

HERE = Path(__file__).resolve().parent
PROMPT = HERE / "prompt.md"
MANIFEST = HERE / "COPY-MANIFEST.json"
NOTES_FILE = "RELEASE-NOTES.md"

BOT = "sliceworkz-software-factory[bot]"
HOUSEKEEPING = re.compile(r"^(bump version|Release version|Prepare for next development|Pin our own libraries|"
                          r"Follow our own libraries|Dependency updates|(Minor|Patch|Major) update)", re.I)
DOC_CAP = 24_000             # characters of one documentation file's diff
INTRODUCTION = ("README.md", "RELEASING.md", "CLAUDE.md")   # what a first release is read from: nothing to compare with
BODY_CAP = 4_000             # characters of one pull request description
FACTS_CAP = 400_000          # characters of the whole bundle; the documentation is cut first
TIMEOUT = 180                # seconds for one call to the router
RETRY_PAUSE = 10             # seconds before the one retry after a timeout or a 5xx
MAX_TOKENS = 8_000

SECTIONS = ["⚠️ Before you upgrade", "🔒 Security", "✨ New", "🚀 Improved", "🐛 Fixed"]
DEPENDENCIES = "📦 Dependencies"
UNDER_THE_HOOD = "🧰 Under the hood"


class Refused(Exception):
    """A release notes step that cannot go on: the message says why, and never holds a secret."""


# --- the copy checks itself -------------------------------------------------------------------------------------

def verify_copy() -> None:
    """A copy refuses to run when a file differs from its manifest: change the script in the Software Factory."""
    if not MANIFEST.exists():
        return                                    # the source, in the Software Factory
    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
    for name, digest in manifest["files"].items():
        path = HERE / name
        actual = hashlib.sha256(path.read_bytes()).hexdigest() if path.exists() else None
        if actual != digest:
            raise Refused(f"release notes copy: {name} was edited or removed; change it in "
                          f"sliceworkz/software-factory (release_notes/) and replace the copy")


# --- git and GitHub ---------------------------------------------------------------------------------------------

def git(repo: str, *args: str) -> str:
    return subprocess.run(["git", "-C", repo, *args], capture_output=True, text=True, check=True).stdout


def release_ref(repo: str, name: str) -> str:
    """The tag of a release named with or without its v (0.2.0, v0.2.0), or any other ref git knows."""
    candidates = [f"v{name}", name] if re.fullmatch(r"\d+\.\d+\.\d+", name) else [name]
    for ref in candidates:
        try:
            git(repo, "rev-parse", "--verify", "--quiet", f"{ref}^{{commit}}")
            return ref
        except subprocess.CalledProcessError:
            continue
    raise Refused(f"no release {name} in {repo}: give a tag such as v0.2.0")


def show(repo: str, ref: str, path: str) -> str | None:
    try:
        return git(repo, "show", f"{ref}:{path}")
    except subprocess.CalledProcessError:
        return None


def version_key(tag: str) -> tuple[int, ...]:
    return tuple(int(p) for p in tag.lstrip("v").split("."))


def previous_tag(repo: str, version: str) -> str | None:
    """The newest release tag below this version, in version order: what Release 3 has always used as baseline."""
    tags = [t for t in git(repo, "tag", "--list", "v*.*.*").split() if re.fullmatch(r"v\d+\.\d+\.\d+", t)]
    below = sorted((t for t in tags if version_key(t) < version_key(version)), key=version_key)
    return below[-1] if below else None


def github(path: str):
    """A GET on the GitHub REST API, or None when it cannot be read (a pull request of a fork, no token)."""
    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    api = os.environ.get("GITHUB_API_URL", "https://api.github.com")
    request = urllib.request.Request(f"{api}/{path}", headers={"Accept": "application/vnd.github+json"})
    if token:
        request.add_header("Authorization", f"Bearer {token}")
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError):
        return None


# --- the facts --------------------------------------------------------------------------------------------------

def files_at(repo: str, ref: str, pattern: str) -> list[str]:
    return [f for f in git(repo, "ls-tree", "-r", "--name-only", ref).splitlines()
            if re.search(pattern, f) and "/node_modules/" not in f and "/target/" not in f and "/src/test/" not in f]


NS = re.compile(r"\{.*?\}")


def pom_versions(repo: str, ref: str) -> dict[str, str]:
    out = {}
    for f in files_at(repo, ref, r"(^|/)pom\.xml$"):
        try:
            root = ET.fromstring(show(repo, ref, f) or "")
        except ET.ParseError:
            continue
        for el in root.iter():
            tag = NS.sub("", el.tag)
            if tag == "properties":
                for p in el:
                    key = NS.sub("", p.tag)
                    if (key.endswith("version") and (p.text or "").strip()
                            and not key.startswith(("project.", "maven.compiler"))):
                        out[key] = p.text.strip()
            if tag in ("dependency", "plugin"):
                kids = {NS.sub("", k.tag): (k.text or "").strip() for k in el}
                version = kids.get("version", "")
                if version and "${" not in version and kids.get("artifactId"):
                    out[f"{kids.get('groupId', '')}:{kids['artifactId']}"] = version
    return out


def npm_versions(repo: str, ref: str) -> dict[str, str]:
    out = {}
    for f in files_at(repo, ref, r"(^|/)package\.json$"):
        try:
            data = json.loads(show(repo, ref, f) or "")
        except json.JSONDecodeError:
            continue
        for section in ("dependencies", "devDependencies"):
            for name, version in (data.get(section) or {}).items():
                out[f"npm:{name}"] = version.lstrip("^~")
    return out


def image_versions(repo: str, ref: str) -> dict[str, str]:
    out = {}
    for f in files_at(repo, ref, r"(^|/)Dockerfile[^/]*$"):
        for line in (show(repo, ref, f) or "").splitlines():
            m = re.match(r"\s*FROM\s+([^\s@:]+)(?::([^\s@]+))?(?:@(\S+))?", line, re.I)
            if m and m.group(1).lower() != "scratch" and not m.group(1).startswith("$"):
                out[f"image:{m.group(1)}"] = (m.group(2) or "latest") + (f" ({m.group(3)[:19]}…)" if m.group(3) else "")
    return out


def dependency_versions(repo: str, ref: str) -> dict[str, str]:
    return {**pom_versions(repo, ref), **npm_versions(repo, ref), **image_versions(repo, ref)}


def dependency_name(key: str) -> str:
    """How a dependency is named in the notes: its artifact or package, a Sliceworkz library as sliceworkz-<name>."""
    if key.startswith("npm:"):
        return key[4:]
    if key.startswith("image:"):
        return f"{key[6:]} (image)"
    if ":" in key:
        return key.split(":", 1)[1]
    name = re.sub(r"[.-]version$", "", key)
    if name.startswith(("sliceworkz.", "sliceworkz-")):
        return "sliceworkz-" + name[len("sliceworkz."):]
    return name.split(".", 1)[1] if name.startswith("maven.") else name


def vex_statements(repo: str, ref: str) -> dict[tuple[str, str], str]:
    text = show(repo, ref, ".vex/openvex.json")
    if not text:
        return {}
    try:
        statements = json.loads(text).get("statements", [])
    except json.JSONDecodeError:
        return {}
    return {(s["vulnerability"]["name"], p["@id"]): s["status"]
            for s in statements for p in s.get("products", []) if "@id" in p}


SEALED = re.compile(r"sealed\s+interface\s+\w*Event\w*")
RECORD = re.compile(r"record\s+(\w+)\s*\(([^)]*)\)", re.S)


def event_records(repo: str, ref: str) -> dict[str, str]:
    out = {}
    for f in files_at(repo, ref, r"\.java$"):
        text = show(repo, ref, f) or ""
        if SEALED.search(text):
            for m in RECORD.finditer(text):
                out[m.group(1)] = " ".join(m.group(2).split())
    return out


def gather(repo: str, slug: str, start: str | None, end: str) -> dict:
    """Everything the notes are written from, read from git and the GitHub API between two refs."""
    span = f"{start}..{end}" if start else end
    commits = []
    for block in git(repo, "log", "--first-parent", "--format=%H%x1f%an%x1f%s%x1f%b%x1e", span).split("\x1e"):
        if not block.strip():
            continue
        sha, author, subject, body = block.strip("\n").split("\x1f")
        m = re.search(r"\(#(\d+)\)\s*$", subject) or re.match(r"Merge pull request #(\d+)", subject)
        commits.append({"sha": sha[:9], "author": author, "subject": subject, "body": body.strip(),
                        "pr": int(m.group(1)) if m else None,
                        "housekeeping": author == BOT or bool(HOUSEKEEPING.match(subject))})
    prs = {}
    for c in commits:
        if c["pr"] and c["pr"] not in prs and not c["housekeeping"]:
            p = github(f"repos/{slug}/pulls/{c['pr']}")
            if p:
                prs[c["pr"]] = {"title": p.get("title", ""), "body": (p.get("body") or "")[:BODY_CAP]}
    before = dependency_versions(repo, start) if start else {}
    after = dependency_versions(repo, end)
    dependencies = sorted((k, before.get(k), after.get(k)) for k in before.keys() | after.keys()
                          if before.get(k) != after.get(k))
    vb, va = (vex_statements(repo, start) if start else {}), vex_statements(repo, end)
    vex = sorted((k, vb.get(k), va.get(k)) for k in vb.keys() | va.keys() if vb.get(k) != va.get(k))
    lines = defaultdict(lambda: [0, 0])
    docs = []
    if start:
        for line in git(repo, "diff", "--numstat", start, end).splitlines():
            added, removed, path = line.split("\t", 2)
            if added == "-":
                continue
            top = path.split("/")[0] if "/" in path else "(root)"
            if "/src/test/" in path or ".test." in path:
                top += " (tests)"
            lines[top][0] += int(added)
            lines[top][1] += int(removed)
        for f in git(repo, "diff", "--name-only", start, end, "--", "*.md").splitlines():
            if "/src/test/" in f or f.startswith(".github/") or f == NOTES_FILE:
                continue
            d = git(repo, "diff", "-U2", start, end, "--", f)
            docs.append((f, d[:DOC_CAP] + ("\n… (cut)" if len(d) > DOC_CAP else "")))
    else:
        for f in INTRODUCTION:
            d = show(repo, end, f)
            if d:
                docs.append((f, d[:DOC_CAP] + ("\n… (cut)" if len(d) > DOC_CAP else "")))
    eb, ea = (event_records(repo, start) if start else {}), event_records(repo, end)
    return {"slug": slug, "start": start, "end": end, "first": start is None, "commits": commits, "prs": prs,
            "dependencies": dependencies, "vex": vex, "lines": dict(lines), "docs": docs,
            "events": {"added": {n: ea[n] for n in ea.keys() - eb.keys()},
                       "removed": {n: eb[n] for n in eb.keys() - ea.keys()},
                       "changed": {n: (eb[n], ea[n]) for n in ea.keys() & eb.keys() if ea[n] != eb[n]}}}


def housekeeping_only(facts: dict) -> bool:
    """Nothing but the App's dependency updates, version bumps and pins since the previous tag. A first release is
    never that: it is introduced, whatever its commits."""
    return not facts.get("first") and all(c["housekeeping"] for c in facts["commits"])


def release_prs(facts: dict) -> set[int]:
    return {c["pr"] for c in facts["commits"] if c["pr"]}


def facts_markdown(facts: dict) -> str:
    if facts.get("first"):
        out = [f"# Facts for {facts['slug']} {facts['end']}: its first release, with no earlier release to compare with",
               "", "Introduce what this release is. The README and CLAUDE.md below say what the project is and does, RELEASING.md",
               "(where there is one) what a release of it contains; the pull requests are what led up to it.", ""]
    else:
        out = [f"# Facts for {facts['slug']} {facts['end']}, since {facts['start']}", ""]
    out += ["## Pull requests and commits (hints: what the authors said)", ""]
    for c in facts["commits"]:
        if c["housekeeping"]:
            continue
        pr = facts["prs"].get(c["pr"]) if c["pr"] else None
        out.append(f"### {('#%d ' % c['pr']) if c['pr'] else ''}{pr['title'] if pr else c['subject']}  [{c['sha']}]")
        if c["body"]:
            out.append(c["body"])
        if pr and pr["body"].strip() and pr["body"].strip() not in c["body"]:
            out += ["", "PR description:", pr["body"]]
        out.append("")
    housekeeping = [c for c in facts["commits"] if c["housekeeping"]]
    out += [f"## Housekeeping commits ({len(housekeeping)}): dependency updates, version bumps, pins", ""]
    out += [f"- {c['subject']}" for c in housekeeping]
    if not facts.get("first"):
        out += ["", "## Dependency versions between the two tags (exact; the script writes the Dependencies section)", ""]
        out += [f"- {dependency_name(k)}: {b or '(new)'} -> {a or '(removed)'}" for k, b, a in facts["dependencies"]]
    out += ["", "## Vulnerability decisions (.vex/openvex.json) that changed", ""]
    out += [f"- {v} on {p}: {b or '(none)'} -> {a or '(withdrawn)'}" for (v, p), b, a in facts["vex"]]
    out += ["", "## Lines changed per module (added / removed)", ""]
    out += [f"- {k}: +{a} / -{d}" for k, (a, d) in sorted(facts["lines"].items(), key=lambda kv: -sum(kv[1]))]
    ev = facts["events"]
    if facts.get("first"):
        ev = {"added": {}, "removed": {}, "changed": {}}      # every record is new: the docs say what they are
    out += ["", "## Records in sealed event interfaces: added, removed, changed (stored names are wire format)", ""]
    out += [f"- added {n}({s})" for n, s in sorted(ev["added"].items())]
    out += [f"- removed {n}({s})" for n, s in sorted(ev["removed"].items())]
    out += [f"- changed {n}: ({b}) -> ({a})" for n, (b, a) in sorted(ev["changed"].items())]
    out += ["", "## What the project is (its README, RELEASING.md and CLAUDE.md as released: the truth for a first release)" if facts.get("first")
            else "## Documentation changes (the truth: the repositories update their docs with every behaviour change)", ""]
    text = "\n".join(out)
    for f, d in facts["docs"]:
        part = f"\n### {f}\n```{'markdown' if facts.get('first') else 'diff'}\n{d}\n```\n"
        if len(text) + len(part) > FACTS_CAP:
            text += f"\n(further documentation changes left out: the facts are capped at {FACTS_CAP} characters)\n"
            break
        text += part
    return text


# --- the sections the script writes itself ----------------------------------------------------------------------

def dependencies_section(facts: dict) -> str:
    """The Dependencies section, from the exact versions. A first release has none: nothing was updated."""
    if not facts["dependencies"] or facts.get("first"):
        return ""
    rows = []
    for key, before, after in facts["dependencies"]:
        name = dependency_name(key)
        change = f"{before} → {after}" if before and after else (f"new, {after}" if after else f"removed (was {before})")
        rows.append((not name.startswith("sliceworkz-"), name.lower(), f"- `{name}` {change}"))
    return f"## {DEPENDENCIES}\n" + "\n".join(r for *_, r in sorted(rows)) + "\n"


def changelog_line(facts: dict) -> str:
    if not facts["start"]:
        return ""
    return f"**Full changelog:** https://github.com/{facts['slug']}/compare/{facts['start']}...{facts['end']}"


def housekeeping_notes(facts: dict) -> str:
    """The notes of a release of dependency updates only, written from the facts: no model is asked."""
    updates = len([c for c in facts["commits"] if c["pr"]])
    parts = ["> **In short:** dependency updates only; nothing else changed.", ""]
    if facts["vex"]:
        parts += [f"## {SECTIONS[1]}"]
        parts += [f"- `{v}` on `{p}`: {b or 'no statement'} → {a or 'statement withdrawn'}" for (v, p), b, a in facts["vex"]]
        parts += [""]
    section = dependencies_section(facts)
    if section:
        parts += [section]
    parts += [f"<details><summary>{UNDER_THE_HOOD}</summary>", "", f"- {updates} dependency update pull requests", "</details>", ""]
    line = changelog_line(facts)
    return "\n".join(parts + ([line] if line else [])).strip() + "\n"


# --- the model --------------------------------------------------------------------------------------------------

def router() -> tuple[str, str, str]:
    values = [os.environ.get(n, "").strip() for n in
              ("RELEASE_NOTES_LLM_URL", "RELEASE_NOTES_LLM_KEY", "RELEASE_NOTES_LLM_MODEL")]
    if not all(values):
        missing = [n for n, v in zip(("RELEASE_NOTES_LLM_URL", "RELEASE_NOTES_LLM_KEY", "RELEASE_NOTES_LLM_MODEL"),
                                     values) if not v]
        raise Refused(f"the release notes secrets are not available to this run: {', '.join(missing)} "
                      f"(organisation secrets, shared with this repository)")
    return values[0].rstrip("/"), values[1], values[2]


def pause() -> None:
    # nosemgrep: arbitrary-sleep -- the pause before the one retry after the router timed out or answered a 5xx
    time.sleep(RETRY_PAUSE)


def call_model(system: str, user: str, max_tokens: int = MAX_TOKENS) -> str:
    url, key, model = router()
    body = json.dumps({"model": model, "max_tokens": max_tokens, "system": system,
                       "messages": [{"role": "user", "content": user}]}).encode("utf-8")
    for attempt in (1, 2):
        request = urllib.request.Request(f"{url}/v1/messages", data=body, method="POST", headers={
            "content-type": "application/json", "anthropic-version": "2023-06-01",
            "x-api-key": key, "authorization": f"Bearer {key}"})
        try:
            with urllib.request.urlopen(request, timeout=TIMEOUT) as response:
                answer = json.load(response)
            text = "".join(b.get("text", "") for b in answer.get("content", []) if b.get("type") == "text")
            if answer.get("stop_reason") == "max_tokens":
                raise Refused("the router's answer was cut off at the token limit")
            return text
        except urllib.error.HTTPError as e:
            detail = e.read(500).decode("utf-8", "replace")
            if e.code >= 500 and attempt == 1:
                pause()
                continue
            raise Refused(f"the router answered {e.code}: {detail.replace(key, '***')}") from None
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as e:
            if attempt == 1:
                pause()
                continue
            raise Refused(f"the router could not be reached or answered no JSON: {type(e).__name__}") from None
    raise Refused("the router did not answer")


def check_router() -> None:
    answer = call_model("Answer with the single word: ready", "Are you ready?", max_tokens=16)
    if not answer.strip():
        raise Refused("the router answered, but with no text")


def tidy(notes: str) -> str:
    """The model's answer as it goes into the file: no code fence around it, no changelog link of its own."""
    notes = notes.strip()
    fence = re.fullmatch(r"```(?:markdown|md)?\n(.*)\n```", notes, re.S)
    if fence:
        notes = fence.group(1).strip()
    return "\n".join(l for l in notes.splitlines() if not l.startswith("**Full changelog:**")).strip()


def check_notes(notes: str, facts: dict) -> list[str]:
    """What is wrong with the model's notes; empty when they may be used."""
    problems = []
    if not re.search(r"(?m)^> \*\*In short:\*\* \S", notes):
        problems.append("no '> **In short:**' line")
    allowed = set(SECTIONS)
    for heading in re.findall(r"(?m)^#{1,6} (.+?)\s*$", notes):
        if heading not in allowed:
            problems.append(f"a heading not in the template: {heading!r}")
    if not any(f"## {s}" in notes for s in SECTIONS) and "<details>" not in notes:
        problems.append("no section at all")
    cited = {int(n) for n in re.findall(r"(?<![\w/])#(\d+)\b", notes)}
    strangers = sorted(cited - release_prs(facts))
    if strangers:
        problems.append(f"pull requests cited that are not in the release: {', '.join('#%d' % n for n in strangers)}")
    return problems


def model_notes(facts: dict) -> str:
    system = PROMPT.read_text(encoding="utf-8")
    notes = tidy(call_model(system, facts_markdown(facts)))
    problems = check_notes(notes, facts)
    if problems:
        raise Refused("the model's notes fail the checks: " + "; ".join(problems))
    section = dependencies_section(facts)
    if section:                                   # before "Under the hood", else at the end
        notes = notes.replace("<details>", section + "\n<details>", 1) if "<details>" in notes else f"{notes}\n\n{section}"
    line = changelog_line(facts)
    return (notes.strip() + ("\n\n" + line if line else "")).strip() + "\n"


def notes_for(facts: dict) -> str:
    return housekeeping_notes(facts) if housekeeping_only(facts) else model_notes(facts)


# --- the file of a release line ---------------------------------------------------------------------------------

def demote(md: str) -> str:
    return re.sub(r"(?m)^(#{1,5}) ", lambda m: "#" + m.group(1) + " ", md)


def promote(md: str) -> str:
    return re.sub(r"(?m)^#(#{1,5}) ", lambda m: m.group(1) + " ", md)


def add_section(path: Path, product: str, version: str, date: str, notes: str, first: bool = False) -> None:
    """This version's notes on top of the release line's file, which its .0 creates; ``first`` when no release of the
    product came before."""
    major, minor, _ = (int(p) for p in version.split("."))
    heading = f"## {version} · {date}"
    section = f"{heading}\n\n{demote(notes).strip()}\n"
    if path.exists():
        text = path.read_text(encoding="utf-8")
        if re.search(rf"(?m)^## {re.escape(version)} ", text):
            raise Refused(f"{version} is already in {path.name}")
        head, sep, rest = text.partition("\n## ")
        text = f"{head.rstrip()}\n\n{section}\n## {rest}" if sep else f"{text.rstrip()}\n\n{section}"
    else:
        if first:
            intro = f"Every release of {major}.{minor}, newest first, from the first release of {product}."
        else:
            previous = f"{major}.{minor - 1}" if minor else f"{major - 1}.x"
            intro = (f"Everything since {previous}, newest first. Coming from {previous} or older: read the whole page, "
                     f"above all every *Before you upgrade*.")
        text = f"# {product} {major}.{minor} release notes\n\n{intro}\n\n{section}"
    path.write_text(text, encoding="utf-8")


def release_body(path: Path, version: str, slug: str) -> str:
    text = path.read_text(encoding="utf-8")
    m = re.search(rf"(?ms)^## {re.escape(version)} · [^\n]*\n(.*?)(?=^## |\Z)", text)
    if not m:
        raise Refused(f"{version} is not in {path.name}")
    line = ".".join(version.split(".")[:2])
    return (promote(m.group(1)).strip() + "\n\n---\n"
            f"All notes of {line}, for upgrading from an earlier release: "
            f"[{NOTES_FILE}](https://github.com/{slug}/blob/release/{line}/{NOTES_FILE})\n")


# --- the commands -----------------------------------------------------------------------------------------------

def summary(text: str) -> None:
    target = os.environ.get("GITHUB_STEP_SUMMARY")
    if target:
        with open(target, "a", encoding="utf-8") as f:
            f.write(text + "\n")


def slug_of(args) -> str:
    slug = args.repository or os.environ.get("GITHUB_REPOSITORY")
    if not slug:
        raise Refused("name the repository (--repository owner/name)")
    return slug


def product_of(slug: str) -> str:
    return slug.split("/")[-1].replace("-", " ").title().replace(" ", "")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    sub = parser.add_subparsers(dest="command", required=True)
    w = sub.add_parser("write")
    w.add_argument("--version", required=True)
    w.add_argument("--repository")
    w.add_argument("--product")
    w.add_argument("--dir", default=".")
    b = sub.add_parser("body")
    b.add_argument("--version", required=True)
    b.add_argument("--out", required=True)
    b.add_argument("--repository")
    b.add_argument("--dir", default=".")
    for name in ("trial", "facts"):
        t = sub.add_parser(name)
        t.add_argument("--from", dest="start", help="the release before it; left out for a first release")
        t.add_argument("--to", dest="end", required=True)
        t.add_argument("--repository")
        t.add_argument("--dir", default=".")
    sub.add_parser("check")
    args = parser.parse_args(argv)
    try:
        verify_copy()
        if args.command == "check":
            check_router()
            print("The router answers with the release notes model.")
        elif args.command == "write":
            if not re.fullmatch(r"\d+\.\d+\.\d+", args.version):
                raise Refused(f"not a release version: {args.version}")
            slug = slug_of(args)
            start = previous_tag(args.dir, args.version)
            facts = gather(args.dir, slug, start, "HEAD")
            facts["end"] = f"v{args.version}"
            notes = notes_for(facts)
            add_section(Path(args.dir) / NOTES_FILE, args.product or product_of(slug), args.version,
                        datetime.datetime.now(datetime.timezone.utc).date().isoformat(), notes, first=start is None)
            summary(f"### Release notes of {args.version}\n\n{notes}")
            print(f"Release notes of {args.version} added to {NOTES_FILE} (since {start or 'nothing: the first release'}, "
                  f"{'from the facts alone' if housekeeping_only(facts) else 'written by the model'}).")
        elif args.command == "body":
            Path(args.out).write_text(release_body(Path(args.dir) / NOTES_FILE, args.version, slug_of(args)),
                                      encoding="utf-8")
        elif args.command in ("trial", "facts"):
            start = release_ref(args.dir, args.start) if args.start else None
            end = release_ref(args.dir, args.end)
            facts = gather(args.dir, slug_of(args), start, end)
            print(facts_markdown(facts) if args.command == "facts" else notes_for(facts))
        return 0
    except Refused as e:
        print(f"::error title=Release notes::{e}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
