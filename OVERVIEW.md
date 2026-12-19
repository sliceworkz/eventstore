# Dependency status of sliceworkz/eventstore

Written by the nightly dependency pipeline after every run (sliceworkz/software-factory, `docs/dependency-updates.md`). Per branch: the vulnerabilities in what its head would ship, and the pipeline PRs waiting; per release line also its last release, scanned from the SBOMs attached to it. Every finding is in `latest/<branch>.json`, every run in `history/`.

| Branch | Last run | Head | Critical | High | Medium | Low | Blocking | Released version | Open PRs | Unreleased updates | SBOMs |
|---|---|---|---:|---:|---:|---:|---:|---|---:|---|---|
| [`develop`](#develop) | 2026-12-19T00:43:17+01:00 | `9cb5602049` | 0 | 0 | 0 | 0 | 0 | - | 0 | - | ci-artifact (run 50410785961) |
| [`release/0.16`](#release016) | 2026-12-19T06:47:35+01:00 | `16c6f5f5f9` | 0 | 0 | 0 | 0 | 0 | v0.16.0: none critical/high | 1 | **1 since v0.16.0**, not ready | ci-artifact (run 49635009460) |

## develop

No critical or high findings on the branch head.

## release/0.16

**1 dependency update(s) merged since v0.16.0 (2026-12-13), not released yet**: a patch release (*Release 2 · Tag* on this line) ships them.

**Not ready to release: 1 thing to settle first.**

- not ready: pipeline PR #338 is about to merge: release after it, so its updates are in

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.16.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.

Pipeline PRs open: [#338](https://github.com/sliceworkz/eventstore/pull/338) (auto-merge, CI green)
