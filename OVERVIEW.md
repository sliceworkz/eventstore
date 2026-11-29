# Dependency status of sliceworkz/eventstore

Written by the nightly dependency pipeline after every run (sliceworkz/software-factory, `docs/dependency-updates.md`). Per branch: the vulnerabilities in what its head would ship, and the pipeline PRs waiting; per release line also its last release, scanned from the SBOMs attached to it. Every finding is in `latest/<branch>.json`, every run in `history/`.

| Branch | Last run | Head | Critical | High | Medium | Low | Blocking | Released version | Open PRs | Unreleased updates | SBOMs |
|---|---|---|---:|---:|---:|---:|---:|---|---:|---|---|
| [`develop`](#develop) | 2026-11-28T10:50:29+01:00 | `31a2594575` | 0 | 0 | 0 | 0 | 0 | - | 0 | - | ci-artifact (run 46131150788) |
| [`release/0.15`](#release015) | 2026-11-29T09:00:03+01:00 | `cbac9dd415` | 0 | 0 | 0 | 0 | 0 | v0.15.0: none critical/high | 1 | none since v0.15.0 | ci-artifact (run 45892575937) |
| [`release/0.14`](#release014) | 2026-11-29T09:00:02+01:00 | `7755a815e7` | 0 | 0 | 0 | 0 | 0 | v0.14.0: none critical/high | 1 | **3 since v0.14.0**, can be released | ci-artifact (run 45879490759) |

## develop

No critical or high findings on the branch head.

## release/0.15

No dependency updates since v0.15.0 (2026-11-26).

**Nothing to release: no changes since v0.15.0.**

- pipeline PR #314 waits for review: its updates are not in this release

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.15.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.

Pipeline PRs open: [#314](https://github.com/sliceworkz/eventstore/pull/314) (review, CI green)

## release/0.14

**3 dependency update(s) merged since v0.14.0 (2026-11-20), not released yet**: a patch release (*Release 2 · Tag* on this line) ships them.

**Can be released: 3 dependency updates since v0.14.0.**

- pipeline PR #313 waits for review: its updates are not in this release

Release it with [Release 2 · Tag](https://github.com/sliceworkz/eventstore/actions/workflows/create-release-tag-and-bump.yaml) (*Run workflow*, branch `release/0.14`), or:

```bash
gh workflow run create-release-tag-and-bump.yaml --ref release/0.14 -R sliceworkz/eventstore
```

Automatic release: off (`release.automatic: never` in the policy).

No critical or high findings in the released v0.14.0 (scanned from the SBOMs attached to it).

No critical or high findings on the branch head.

Pipeline PRs open: [#313](https://github.com/sliceworkz/eventstore/pull/313) (review, CI green)
