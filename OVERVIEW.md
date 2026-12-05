# Dependency status of sliceworkz/eventstore

Written by the nightly dependency pipeline after every run (sliceworkz/software-factory, `docs/dependency-updates.md`). Per branch: the vulnerabilities in what its head would ship, and the pipeline PRs waiting; per release line also its last release, scanned from the SBOMs attached to it. Every finding is in `latest/<branch>.json`, every run in `history/`.

| Branch | Last run | Head | Critical | High | Medium | Low | Blocking | Released version | Open PRs | Unreleased updates | SBOMs |
|---|---|---|---:|---:|---:|---:|---:|---|---:|---|---|
| [`develop`](#develop) | 2026-12-05T10:08:08+01:00 | `ced710b2d3` | 0 | 0 | 0 | 0 | 0 | - | 0 | - | ci-artifact (run 47336935614) |
| [`release/0.15`](#release015) | 2026-12-05T09:32:01+01:00 | `f0fc96de6f` | 0 | 0 | 0 | 0 | 0 | v0.15.0: none critical/high | 0 | **2 since v0.15.0**, can be released | ci-artifact (run 46696898740) |

## develop

No critical or high findings on the branch head.

## release/0.15

**2 dependency update(s) merged since v0.15.0 (2026-11-26), not released yet**: a patch release (*Release 2 · Tag* on this line) ships them.

**Can be released: 2 dependency updates since v0.15.0.**

Release it with [Release 2 · Tag](https://github.com/sliceworkz/eventstore/actions/workflows/create-release-tag-and-bump.yaml) (*Run workflow*, branch `release/0.15`), or:

```bash
gh workflow run create-release-tag-and-bump.yaml --ref release/0.15 -R sliceworkz/eventstore
```

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.15.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.
