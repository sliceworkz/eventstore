# Dependency status of sliceworkz/eventstore

Written by the nightly dependency pipeline after every run (sliceworkz/software-factory, `docs/dependency-updates.md`). Per branch: the vulnerabilities in what its head would ship, and the pipeline PRs waiting; per release line also its last release, scanned from the SBOMs attached to it. Every finding is in `latest/<branch>.json`, every run in `history/`.

| Branch | Last run | Head | Critical | High | Medium | Low | Blocking | Released version | Open PRs | Unreleased updates | SBOMs |
|---|---|---|---:|---:|---:|---:|---:|---|---:|---|---|
| [`develop`](#develop) | 2026-12-21T08:18:18+01:00 | `3258cdd488` | 0 | 0 | 0 | 0 | 0 | - | 0 | - | ci-artifact (run 50591917790) |
| [`release/0.16`](#release016) | 2026-12-22T08:06:46+01:00 | `3bab0cfb8a` | 0 | 0 | 0 | 0 | 0 | v0.16.0: none critical/high | 0 | **3 since v0.16.0**, can be released | ci-artifact (run 50588345479) |

## develop

No critical or high findings on the branch head.

## release/0.16

**3 dependency update(s) merged since v0.16.0 (2026-12-13), not released yet**: a patch release (*Release 2 · Tag* on this line) ships them.

**Can be released: 3 dependency updates since v0.16.0.**

Release it with [Release 2 · Tag](https://github.com/sliceworkz/eventstore/actions/workflows/create-release-tag-and-bump.yaml) (*Run workflow*, branch `release/0.16`), or:

```bash
gh workflow run create-release-tag-and-bump.yaml --ref release/0.16 -R sliceworkz/eventstore
```

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.16.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.
