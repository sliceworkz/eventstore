# Dependency status of sliceworkz/eventstore

Written by the nightly dependency pipeline after every run (sliceworkz/software-factory, `docs/dependency-updates.md`). Per branch: the vulnerabilities in what its head would ship, and the pipeline PRs waiting; per release line also its last release, scanned from the SBOMs attached to it. Every finding is in `latest/<branch>.json`, every run in `history/`.

| Branch | Last run | Head | Critical | High | Medium | Low | Blocking | Released version | Open PRs | Unreleased updates | SBOMs |
|---|---|---|---:|---:|---:|---:|---:|---|---:|---|---|
| [`develop`](#develop) | 2026-12-13T18:22:57+01:00 | `0aab1b904b` | 0 | 0 | 0 | 0 | 0 | - | 0 | - | ci-artifact (run 49138706147) |
| [`release/0.16`](#release016) | 2026-12-13T18:22:00+01:00 | `5cc76b4ec7` | 0 | 0 | 0 | 0 | 0 | v0.16.0: none critical/high | 0 | none since v0.16.0 | saved by the previous run (branch head unchanged) |
| [`release/0.15`](#release015) | 2026-12-13T15:15:29+01:00 | `ba17a5a114` | 0 | 0 | 0 | 0 | 0 | v0.15.0: none critical/high | 0 | **4 since v0.15.0**, can be released | ci-artifact (run 49119298524) |

## develop

No critical or high findings on the branch head.

## release/0.16

No dependency updates since v0.16.0 (2026-12-13).

**Nothing to release: no changes since v0.16.0.**

- not ready: CI is still running on 5cc76b4ec7

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.16.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.

## release/0.15

**4 dependency update(s) merged since v0.15.0 (2026-11-26), not released yet**: a patch release (*Release 2 · Tag* on this line) ships them. 1 other change(s) are unreleased too.

**Can be released: 4 dependency updates and 1 other change since v0.15.0.**

- 1 other change since v0.15.0, not dependency updates: review it before tagging

Release it with [Release 2 · Tag](https://github.com/sliceworkz/eventstore/actions/workflows/create-release-tag-and-bump.yaml) (*Run workflow*, branch `release/0.15`), or:

```bash
gh workflow run create-release-tag-and-bump.yaml --ref release/0.15 -R sliceworkz/eventstore
```

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.15.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.
