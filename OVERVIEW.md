# Dependency status of sliceworkz/eventstore

Written by the nightly dependency pipeline after every run (sliceworkz/software-factory, `docs/dependency-updates.md`). Per branch: the vulnerabilities in what its head would ship, and the pipeline PRs waiting; per release line also its last release, scanned from the SBOMs attached to it. Every finding is in `latest/<branch>.json`, every run in `history/`.

| Branch | Last run | Head | Critical | High | Medium | Low | Blocking | Released version | Open PRs | Unreleased updates | SBOMs |
|---|---|---|---:|---:|---:|---:|---:|---|---:|---|---|
| [`develop`](#develop) | 2026-12-15T21:22:09+01:00 | `f1eabde81e` | 0 | 0 | 0 | 0 | 0 | - | 1 | - | ci-artifact (run 49575087249) |
| [`release/0.16`](#release016) | 2026-12-15T21:15:03+01:00 | `16c6f5f5f9` | 0 | 0 | 0 | 0 | 0 | v0.16.0: none critical/high | 0 | **1 since v0.16.0**, can be released | ci-artifact (run 49635009460) |

## develop

No critical or high findings on the branch head.

Pipeline PRs open: [#333](https://github.com/sliceworkz/eventstore/pull/333) (auto-merge, CI green)

## release/0.16

**1 dependency update(s) merged since v0.16.0 (2026-12-13), not released yet**: a patch release (*Release 2 · Tag* on this line) ships them.

**Can be released: 1 dependency update since v0.16.0.**

Release it with [Release 2 · Tag](https://github.com/sliceworkz/eventstore/actions/workflows/create-release-tag-and-bump.yaml) (*Run workflow*, branch `release/0.16`), or:

```bash
gh workflow run create-release-tag-and-bump.yaml --ref release/0.16 -R sliceworkz/eventstore
```

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.16.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.
