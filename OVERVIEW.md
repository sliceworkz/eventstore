# Dependency status of sliceworkz/eventstore

Written by the nightly dependency pipeline after every run (sliceworkz/software-factory, `docs/dependency-updates.md`). Per branch: the vulnerabilities in what its head would ship, and the pipeline PRs waiting; per release line also its last release, scanned from the SBOMs attached to it. Every finding is in `latest/<branch>.json`, every run in `history/`.

| Branch | Last run | Head | Critical | High | Medium | Low | Blocking | Released version | Open PRs | Unreleased updates | SBOMs |
|---|---|---|---:|---:|---:|---:|---:|---|---:|---|---|
| [`develop`](#develop) | 2026-12-06T09:54:53+01:00 | `2573173431` | 0 | 0 | 0 | 0 | 0 | - | 0 | - | ci-artifact (run 47506183911) |
| [`release/0.15`](#release015) | 2026-12-07T10:05:46+01:00 | `8e39d76ad4` | 0 | 0 | 0 | 0 | 0 | v0.15.0: none critical/high | 1 | **2 since v0.15.0**, not ready | ci-artifact (run 47506224085) |

## develop

No critical or high findings on the branch head.

## release/0.15

**2 dependency update(s) merged since v0.15.0 (2026-11-26), not released yet**: a patch release (*Release 2 · Tag* on this line) ships them. 1 other change(s) are unreleased too.

**Not ready to release: 1 thing to settle first.**

- not ready: pipeline PR #323 is about to merge: release after it, so its updates are in
- 1 other change since v0.15.0, not dependency updates: review it before tagging

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.15.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.

Pipeline PRs open: [#323](https://github.com/sliceworkz/eventstore/pull/323) (auto-merge, CI green)
