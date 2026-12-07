# Dependency status of sliceworkz/eventstore

Written by the nightly dependency pipeline after every run (sliceworkz/software-factory, `docs/dependency-updates.md`). Per branch: the vulnerabilities in what its head would ship, and the pipeline PRs waiting; per release line also its last release, scanned from the SBOMs attached to it. Every finding is in `latest/<branch>.json`, every run in `history/`.

| Branch | Last run | Head | Critical | High | Medium | Low | Blocking | Released version | Open PRs | Unreleased updates | SBOMs |
|---|---|---|---:|---:|---:|---:|---:|---|---:|---|---|
| [`develop`](#develop) | 2026-12-07T10:53:25+01:00 | `2573173431` | 0 | 0 | 0 | 0 | 0 | - | 1 | - | ci-artifact (run 47506183911) |
| [`release/0.15`](#release015) | 2026-12-07T10:25:23+01:00 | `191a91f298` | 0 | 0 | 0 | 0 | 0 | v0.15.0: none critical/high | 0 | **3 since v0.15.0**, can be released | ci-artifact (run 47788066540) |

## develop

No critical or high findings on the branch head.

Pipeline PRs open: [#324](https://github.com/sliceworkz/eventstore/pull/324) (auto-merge, CI green)

## release/0.15

**3 dependency update(s) merged since v0.15.0 (2026-11-26), not released yet**: a patch release (*Release 2 · Tag* on this line) ships them. 1 other change(s) are unreleased too.

**Can be released: 3 dependency updates and 1 other change since v0.15.0.**

- 1 other change since v0.15.0, not dependency updates: review it before tagging

Release it with [Release 2 · Tag](https://github.com/sliceworkz/eventstore/actions/workflows/create-release-tag-and-bump.yaml) (*Run workflow*, branch `release/0.15`), or:

```bash
gh workflow run create-release-tag-and-bump.yaml --ref release/0.15 -R sliceworkz/eventstore
```

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.15.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.
