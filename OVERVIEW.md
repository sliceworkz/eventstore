# Dependency status of sliceworkz/eventstore

Written by the nightly dependency pipeline after every run (sliceworkz/software-factory, `docs/dependency-updates.md`). Per branch: the vulnerabilities in what its head would ship, and the pipeline PRs waiting; per release line also its last release, scanned from the SBOMs attached to it. Every finding is in `latest/<branch>.json`, every run in `history/`.

| Branch | Last run | Head | Critical | High | Medium | Low | Blocking | Released version | Open PRs | Unreleased updates | SBOMs |
|---|---|---|---:|---:|---:|---:|---:|---|---:|---|---|
| [`develop`](#develop) | 2026-11-29T09:49:40+01:00 | `1e30f31224` | 0 | 0 | 0 | 0 | 0 | - | 1 | - | ci-artifact (run 46136209324) |
| [`release/0.15`](#release015) | 2026-11-29T09:40:42+01:00 | `f960854a01` | 0 | 0 | 0 | 0 | 0 | v0.15.0: none critical/high | 0 | **1 since v0.15.0**, can be released | ci-artifact (run 46242886317) |
| [`release/0.14`](#release014) | 2026-11-29T09:40:49+01:00 | `2f9061a8d4` | 0 | 0 | 0 | 0 | 0 | v0.14.0: none critical/high | 0 | **4 since v0.14.0**, can be released | ci-artifact (run 46242891694) |

## develop

No critical or high findings on the branch head.

Pipeline PRs open: [#315](https://github.com/sliceworkz/eventstore/pull/315) (auto-merge, CI green)

## release/0.15

**1 dependency update(s) merged since v0.15.0 (2026-11-26), not released yet**: a patch release (*Release 2 · Tag* on this line) ships them.

**Can be released: 1 dependency update since v0.15.0.**

Release it with [Release 2 · Tag](https://github.com/sliceworkz/eventstore/actions/workflows/create-release-tag-and-bump.yaml) (*Run workflow*, branch `release/0.15`), or:

```bash
gh workflow run create-release-tag-and-bump.yaml --ref release/0.15 -R sliceworkz/eventstore
```

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.15.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.

## release/0.14

**4 dependency update(s) merged since v0.14.0 (2026-11-20), not released yet**: a patch release (*Release 2 · Tag* on this line) ships them.

**Can be released: 4 dependency updates since v0.14.0.**

Release it with [Release 2 · Tag](https://github.com/sliceworkz/eventstore/actions/workflows/create-release-tag-and-bump.yaml) (*Run workflow*, branch `release/0.14`), or:

```bash
gh workflow run create-release-tag-and-bump.yaml --ref release/0.14 -R sliceworkz/eventstore
```

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.14.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.
