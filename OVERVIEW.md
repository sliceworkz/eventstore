# Dependency status of sliceworkz/eventstore

Written by the nightly dependency pipeline after every run (sliceworkz/software-factory, `docs/dependency-updates.md`). Per branch: the vulnerabilities in what its head would ship, and the pipeline PRs waiting; per release line also its last release, scanned from the SBOMs attached to it. Every finding is in `latest/<branch>.json`, every run in `history/`.

| Branch | Last run | Head | Critical | High | Medium | Low | Blocking | Released version | Open PRs | Unreleased updates | SBOMs |
|---|---|---|---:|---:|---:|---:|---:|---|---:|---|---|
| [`develop`](#develop) | 2026-12-26T08:18:52+01:00 | `e8f399d56a` | 0 | 0 | 0 | 0 | 0 | - | 0 | - | ci-artifact (run 51276367080) |
| [`release/0.16`](#release016) | 2026-12-26T07:48:05+01:00 | `f469c1c453` | 0 | 0 | 0 | 0 | 0 | v0.16.0: none critical/high | 0 | **4 since v0.16.0**, can be released | ci-artifact (run 51269685910) |

## develop

No critical or high findings on the branch head.

## release/0.16

**4 dependency update(s) merged since v0.16.0 (2026-12-13), not released yet**: a patch release (*Release 2 · Tag* on this line) ships them.

**Can be released: 4 dependency updates since v0.16.0.**

Release it with [Release 2 · Tag](https://github.com/sliceworkz/eventstore/actions/workflows/create-release-tag-and-bump.yaml) (*Run workflow*, branch `release/0.16`), or:

```bash
gh workflow run create-release-tag-and-bump.yaml --ref release/0.16 -R sliceworkz/eventstore
```

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.16.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.
