# CLAUDE.md

Guidance for Claude Code (claude.ai/code) when working in **`sliceworkz-eventstore-benchmark`**.
This is the full record of what the suite measures, how it measures it, and every figure with its
caveats; the root `CLAUDE.md` carries only a digest of the conclusions. The module README documents
the operator surface -- subcommands, profiles, provisioning, publishing.

## Benchmarking

Measurement lives in **`sliceworkz-eventstore-benchmark`** and never runs during a build: the module
is `src/main` only, so `mvn package` compiles and shades it and runs nothing. It is a
*capacity-characterisation* harness — JMH for operation-level numbers, a separate runner for
sustained load and live latency, both driving one shared `Workload` catalogue over corpora that are
provisioned once and reused. See that module's README for the full picture; what matters from here:

- **Every number is published with a manifest**, and the comparators refuse rather than guess. A
  percentage between two runs on different machines is not a statement about the store, and nothing
  about the two numbers says so. `report --baseline` diffs the same configuration over time and
  refuses when the corpus, targets or environment differ; `compare --a --b` diffs two configurations
  measured here and refuses when the *environment* differs.
- **Curated runs are committed** to `sliceworkz-eventstore-benchmark/results/<version>/<profile>/`,
  one directory per profile, so a figure quoted here or in a README has something behind it that a
  pull request can review. Publishing refuses a Testcontainers run, a run whose store drifted over 2%,
  and — under any flag — a run that failed a correctness check; `--force` keeps a caveated run, with
  the reasons recorded in its report. Publish from the module directory: `report --publish` writes
  relative to the working directory, so a publish issued from the repository root lands in a second
  `results/` tree at the root.
- **The profiles are mostly pairs.** `stream-design-tagged` against `stream-design-per-entity`,
  `read-shapes` against `crowded-store` and `crowded-database`, the three `write-contention-*`
  collision modes. Each pair differs in one property, which is what makes the difference between them
  attributable.

**Three figures quoted in the root and postgres `CLAUDE.md` files are not produced by this suite.**
They were measured ad hoc, outside it, with nothing that can reproduce them. Treat each as a recorded
observation rather than a current measurement, and where one matters, run the profile that would
replace it:

| figure | profile that would re-derive it |
|---|---|
| `~5%` for the append advisory lock | not covered — that is the lock's *uncontended* overhead, which needs a build without it. What the suite measures is the sentence after it, the hot-stream ceiling: see "What a shared append lock costs" below |
| `~175µs / 139KB` vs `~36µs / 69KB` for a fresh vs shared serde | not covered — the suite always shares, since that is what the store does |
| `1230ms → 460ms` for the statement-level append trigger | `ingest-saturation`, and only as a total — the trigger is not timed separately |

One of those three has no profile behind it, deliberately: a per-trigger time is a property of a
snapshot rather than of a throughput, and inventing a workload to produce a
number that shape would produce a worse one. It stays a recorded observation, and is marked as such
rather than quietly dropped.

### What a read costs, and how much of it is the library rather than the database

`read-shapes` is the profile that asks what each query shape costs against a store holding nothing but
the context under test, on the in-memory backend and PostgreSQL side by side. Two things came out of
it that are worth carrying here.

**Deserialisation is roughly 2µs per event, and on an ordinary page it is most of the wait.**
Subtracting the server's own execution time from the measured operation, on PG18 over the
100.000-event `TAGGED` corpus:

| workload | events returned | server | measured | per event |
|---|---|---|---|---|
| `query-by-entity-hot` | 6,876 | 5.68 ms | 21.32 ms | **2.27 µs** |
| `query-stream-page` | 500 | 0.42 ms | 1.05 ms | **1.25 µs** (lower bound) |

So a 500-event page spends **60–83%** of its time in JDBC and the serde rather than in PostgreSQL —
the range being how much of the server's *reported* time is the `auto_explain` instrumentation that
reported it, which inflates a fast statement and so deflates the remainder. The 6.876-event read is
the trustworthy row, because there the server's own work dwarfs the observer. Two consequences either
way: bounding a read with `EventQuery.limit(n)` is worth more than it looks, because the cost being
bounded is mostly per-event and downstream of the query; and tuning the database is the wrong first
move for a read that returns thousands of events, because the database is not where the time is going.
(Testcontainers on a developer machine — the magnitude, not the third digit.)

**Four read shapes are worth reading the captured plans for.**

- **A wildcard read is an index walk only because of `idx_events_global_order`, and that is what stops
  it scaling with the table.** `EventStreamId.anyContext()` binds no stream column, so
  `ORDER BY event_tx, event_position` has nothing to walk in the stream indexes, which all lead with
  `(stream_context, stream_purpose)`; the B-tree on the global `(event_tx, event_position)` order is
  what supplies the order, entered at the cursor, so a page costs the page. The two 0.12 runs measure
  exactly that, and the 0.11 runs — whose schema predates the index — are the control:

  | `query-wildcard`, `limit(500)` | 0.11 (no order index) | 0.12 |
  |---|---|---|
  | `read-shapes`, 100.000 events | 0.053 ops/ms, parallel seq scan, 4.428 buffers | **1.081 ops/ms**, index scan, **24 buffers** |
  | `crowded-store`, 600.000 events | 0.013 ops/ms, parallel seq scan, 23.731 buffers | **1.246 ops/ms**, index scan, **24 buffers** |

  Without the index a 6× bigger table costs 4× more (19.6 → 76.9 ms/op) and the read is the size of
  the store; with it the two tables measure the same and both pages cost 24 buffers, which is the
  whole claim "a page costs the page" stated as a measurement. Quote the 0.11 rows only as the cost of
  a store whose schema is missing the index — a `VALIDATE` deployment reports one. The paths that
  legitimately use a wildcard stream — the raw import check, an export, a store-wide projection — are
  what the index is for.
- **The order indexes' admission predicates are worth reading the plans for, and nothing else.** Both
  wider order indexes are partial on a tautology only a read of their own scope carries, which is what
  keeps a stream or context read out of them (the postgres module file has the mechanism). Two
  profiles capture what that changes, and in both it is the captured plan that says it — **no measured
  median moves**, because the workloads that were on the wrong plan happened to be the ones where the
  wrong plan was free.
  - **`crowded-store`, `most recent event, backwards limit 1`** — the tag-only backwards read a
    decider takes its boundary with. It walked `idx_events_tx_position` backwards, discarding
    **545.020** rows of five other bounded contexts to find one: **113.059 ms**, 4.921 buffers hit and
    20.264 read. Off `idx_events_stream_position` it is **0.052 ms**, 20 rows discarded, 5 buffers.
    `MULTI_DOMAIN` is why this profile catches it and the single-domain ones do not: neighbours in the
    same table are what puts a stream's newest matching event far back in the global order.
  - **`dcb-boundary-staleness`, the DCB check itself** — `decide-then-append-fresh`, custom plan,
    entered `idx_events_tx_position` on the row comparison **alone**, with both stream columns as a
    `Filter`; the generic plan entered `idx_events_context_tx_position` with `stream_purpose` as a
    `Filter`. Both now enter `idx_events_stream_position` with `stream_context`, `stream_purpose` and
    the row comparison all in the `Index Cond`. **The append rates do not move** (five workloads,
    every one within 3%), because this corpus is one stream per context and a fresh cursor, so
    entering at the context and filtering the purpose is the same walk over the same rows. That is
    the point worth keeping: the bad plan sat in these reports all along, costing nothing because the
    corpus kept the cursor at the end of the log, and it is a stale cursor or a second purpose that
    turns it into the whole table.
  - **The stale-cursor cost is unchanged, and should be.** `append-stale-boundary` still walks its
    **2.750.026** rows at ~500 ms on both plans — that is the documented O(events since the cursor)
    price of a boundary held long, not something an index choice can fix.
  - **Nothing else moved**, and the pair that says so carries its own control. These five profiles
    were also run on the same machine against the previous schema — a scratch run, not published,
    since its only value is the diff — and every delta against it is run-to-run noise. The `inmem`
    target is what turns that from an assertion into a measurement: it cannot be affected by a
    PostgreSQL index at all, and it drifts by the same amounts (median |Δ| 1.1%, max 17.5%, 3 of 48
    over 10%) as `postgres:18` does (1.6%, 19.8%, 3 of 48). The one PostgreSQL move outside that band
    that sits on a read this touches is `read-shapes/query-wildcard`, and its plan is byte-identical
    on both sides — same node, same `cost=0.42..1383.03`, same `Buffers: shared hit=24`, only the
    index name differs. Read a pair like that for its control, never for its absolute deltas. A
    profile whose *throughput* moved would need a corpus none of these have: a stream that is a large
    share of the table, quiet while its neighbours wrote, with those neighbours interleaved in the
    heap. `PostgresOrderIndexAdmissionTest` builds exactly that, which is where the per-version
    evidence lives.
- **An OR-of-facts read does not use the tag index at all.** `query-by-or-groups` (five items, each a
  type set plus a `sku:` tag) plans as an ordered index scan on `idx_events_stream_position` with the
  whole disjunction as a `Filter` — 2.196 rows discarded to return 500. The tag index serves a single
  containment predicate, not a disjunction of them, which is the read-side counterpart of the
  or-groups cliff on the append side.
- **The savepoint probe's two plans are 30× apart, and the server currently picks the right one.**
  `query-last-event` (`.backwards().limit(1)`, type + tag) has a custom plan that is an index scan
  backward over `idx_events_stream_type_position` — 6 buffers, 0.03ms — and a generic plan that is a
  `BitmapAnd` of the tag and stream-type indexes, 231 buffers and 1.0ms. The custom plan's estimate is
  16× cheaper, so PostgreSQL keeps it; the measurement (0.074 ms/op) agrees. Worth knowing that the
  most common read in a DCB application has a 30× worse plan one statistics change away.

**The in-memory backends are an unindexed linear scan, so they are not a "fast store" the database
should beat.** `InMemoryEventStorageImpl` holds a `List` and matches in Java, with `Stream.limit` on
top: its cost is *how far into the log the scan walks*, not how many events come back. At 100.000
events that makes it **24× slower than PostgreSQL on a needle tag query** (0.154 against 3.679 ops/ms)
and **59× slower reading one long-tail entity's history** (0.146 against 8.674), while still being
1.4–45× *faster* on the shapes where a limit fills immediately — `getEventById` (45×), the wildcard
read (20×) and a stream page (3.4×). Figures from the committed 0.12 `read-shapes` run; the wildcard
row was 86× before the order index existed, and PostgreSQL closed most of that gap by answering it
from the index rather than by scanning.
The rule that fits every row is that a limit only helps when the matches are dense enough to fill it
early.

- **What this means in practice**: an application prototyped against the in-memory store learns
  nothing about what its tag queries will cost in production, and learns it backwards. Selective tag
  queries are the case Postgres's GIN index exists for, and the case the in-memory store is worst at.
- It also means the two backends converge on any read returning thousands of events —
  `query-by-entity-hot` is 0.054 against 0.046 — because at that size both are paying the same ~2µs
  per event and the storage difference washes out. That is the same figure arrived at from the other
  side.
- The in-memory backends stay the right thing for tests and for the TCK. They are a correctness
  substitute, never a performance one.

### What five other domains in the same table cost

`crowded-store` is `read-shapes` over a store holding five further bounded contexts at five times
the volume — 100.000 events under test inside a 600.000-event table. **Ten of the twelve read
shapes do not move at all** (0.93–1.18× against the control, inside the run-to-run band). Two
collapse, and the captured plans say why in a way the throughputs alone would not.

**A tag's selectivity is a property of the table, not of your context.** `idx_events_tags` is not
stream-scoped, so a bitmap scan on it returns every context's events carrying that tag and the
stream scoping only prunes afterwards. `sku:SKU-000000` identifies **6.876** events in `inventory`
and **40.227** in the crowded table, because catalog, payments and shipping tag their events with
`sku:` too — realistically, since those events really are about a SKU.

**That flips `query-by-or-groups` from a limit-bounded plan to a full-materialisation one**, which
is the whole 5.4× (0.347 → 0.064 ops/ms):

| | `read-shapes` | `crowded-store` |
|---|---|---|
| plan | ordered index scan on `idx_events_stream_position`, OR as a `Filter` | `BitmapOr` of five `BitmapAnd`s over `idx_events_tags` + `idx_events_stream_type_position` |
| rows touched to return 500 | 2.196 discarded | **11.122 materialised** |
| buffers | 129 | **4.139** |
| server time | 1.7 ms | 15.4 ms |

The first plan walks the stream in order and stops when the limit fills; the second computes the
whole bitmap union and then top-N sorts it. **`EventQuery.limit(n)` only bounds work while the plan
is one the limit can stop early**, and which plan that is depends on what else is in the table.

**The savepoint probe survived, and its bad plan got much worse.** `query-last-event`'s custom plan
is unchanged — index scan backward, 6 buffers, 0.029ms — and the server still keeps it, so the
measurement is unharmed (14.819 against the control's 13.489). But its *generic* plan now pulls
those same 40.227 rows through the bare tag index: 239 buffers and 4.43ms, against 231 buffers and
1.007ms uncrowded. The gap between the plan PostgreSQL picks and the one it might pick widens from
**30× to 153×** — so crowding a table does not slow the most common DCB read down, it enlarges the
blast radius of a statistics change that would.

**The `query-wildcard` row is the one the order index changed, and it no longer scales with the
table.** Measured without `idx_events_global_order` it went 0.051 → 0.013 ops/ms (19.6 → 76.9 ms/op)
for a 6× bigger table — a parallel sequential scan over all 600.000 rows, 23.731 buffers, with JIT
compilation on top, sub-linear only because two parallel workers absorbed some of it. On the current
schema the same read is 1.246 ops/ms off a 24-buffer index walk, against 1.081 on the 6× smaller
`read-shapes` table: the two are the same number, which is what "a page costs the page" means.

**The caveat that keeps this honest: the noise is written as contiguous blocks after the context
under test** (`CorpusGenerator` generates inventory, then sales, then each noise context in turn),
so `inventory`'s heap pages and its range of every stream-scoped index are untouched — the hot
entity reads 1.998 heap blocks in both corpora, identically. A real store accumulating six domains
over time would interleave them, adding heap scatter and index bloat *within* the range this
corpus leaves pristine. So read the ten unchanged workloads as "sharing a table costs nothing that
a stream-scoped index can prune", not as "sharing a table is free".

### What three million-event stores in the same database cost

`crowded-database` is the other half of that pair, and it isolates the mechanism `crowded-store`
cannot: the context under test is the *same* 100.000-event `CLEAN` corpus as `read-shapes`, in its
own tables, with three further stores of 1.000.000 events each under their own prefixes in the same
database. Nothing is shared but the cluster — shared buffers, WAL, autovacuum, the notification
queue, `pg_snapshot_xmin`.

**The answer is nothing measurable.** All twelve read shapes land inside the run-to-run band against
the `read-shapes` control (0.94–1.18×, and the two ends of that are the needle tag query and
`query-by-id`, both of which move that much between two runs of the *same* profile). The wildcard
read — a scan of the store's own table in this 0.11 run, whose schema had no
`idx_events_global_order`; the current schema answers it from that index, and there is no 0.12
`crowded-database` run — is 0.051 against 0.051, which is the row
that says the neighbours really are in different tables: it scans the store under test and never
touches them.

**The captured plans confirm it behaves as the control rather than merely scoring like it.**
`query-by-or-groups` gets the ordered `idx_events_stream_position` scan with the disjunction as a
`Filter`, 2.196 rows discarded and 129 buffers — the `read-shapes` plan, not the `BitmapOr` that
`crowded-store` flips to. `query-last-event`'s *generic* plan pulls 6.876 rows through
`idx_events_tags` (231 buffers), against 40.227 in `crowded-store`. So the or-groups collapse and
the widened savepoint blast radius in the previous section are attributable to **events of other
domains in the same table**, and not to table size, index size, or the presence of other stores.

**The caveat is the important part: the neighbours are idle.** They are written once during
provisioning and never read or written again, so none of the mechanisms this profile names is
actually exercised — nothing of theirs competes for shared buffers, nothing dirties pages, autovacuum
has nothing to do, and no transaction of theirs holds an xid. What is established is that a store
does not pay for *coexisting* with large neighbours. A busy neighbour is a different question, and
the one to keep in mind is the `pg_snapshot_xmin` stall documented in the postgres module's `CLAUDE.md`: a
long-running **writing** transaction in a neighbouring store — or in another database of the same
cluster — freezes what this store can read, and no amount of table separation prevents it.

### Reading and writing at ten million events

`large-tier` is the first profile whose numbers are publishable — an external, deliberately
configured PG18 rather than a container — and it is compared against `read-shapes-ext` on the same
machine and the same server, so the ratio is attributable to volume and nothing else.

**Eight of eleven read shapes do not move at a hundred times the volume**, all at 2–6% relative
error: `query-stream-page` 1.00×, `query-by-id` 0.98×, `query-by-type` 0.98×, `query-by-entity-cold`
0.97×, `query-cursor-walk` 0.97×, `query-last-event` 0.94×, `query-by-tag-needle` **0.88×**,
`query-by-or-groups` 1.08×. The needle query is the one this tier exists to check, and the index
holds.

**The ~2µs per event holds across two orders of magnitude.** `query-by-entity-hot` returns 6.876
events at 100.000 and **455.092** at 10.000.000 — 66× the rows for 79× the time, so **3.07 µs/event
against 3.66 µs/event**. The hot-entity read is linear in rows returned, not in store size, which is
the same conclusion the medium tier reached from the other side and is now measured on real hardware.

The three shapes that do scale each have a cause, and two are in the plans:

- **`query-by-entity-hot` falls off three `work_mem` and `jit` cliffs at once**, not off the index:
  the bitmap goes **lossy** (`exact=19090 lossy=43315`, `Rows Removed by Index Recheck: 1070109`)
  against a 4 MB `work_mem`, the sort spills to disk (`external merge Disk: 38112kB`), and JIT adds
  **205 ms of the 580 ms**. The per-event arithmetic above is what says the index is fine.
- **`query-by-tag-swathe` (0.38×) changed plan, correctly.** At 100.000 the swathe is 1.000 matches
  and PostgreSQL bitmaps all of them off `idx_events_stream_tags` — 1.037 buffers, every one a cache
  **hit**. At 10.000.000 it is 100.000 matches, so the planner walks `idx_events_stream_position` and
  filters instead, discarding 26.973 rows to return 500, with 1.199 of 1.279 buffers **read** rather
  than hit. The right plan on a table far past 160 MB of `shared_buffers`.
- **`query-by-multi-tag` (0.18×) is unexplained**, and no plan in the report covers it.

**External runs capture the server's own plans.** `ServerLog` reads the server's log file through
`pg_read_binary_file`, with `AutoExplain` turning the module on for the run, so the plans
`ReadPlanCapture` and `AppendPlanCapture` attach to an external target's report are the store's own
statements. The alternative — reading a Testcontainers log — is inert on `EXTERNAL`, the only target the
publisher accepts, so every plan in a publishable baseline would be a *reconstruction*. What the server
log costs is a privilege chain on the benchmark host, and `doctor` fetches a plan end to end rather than
checking the links, so a missing piece is named before an hour-long run rather than after one:

```sql
GRANT pg_monitor TO <role>;                                    -- pg_current_logfile()
GRANT EXECUTE ON FUNCTION pg_stat_file(text, boolean) TO <role>;
GRANT EXECUTE ON FUNCTION pg_read_binary_file(text, bigint, bigint, boolean) TO <role>;
GRANT pg_read_server_files TO <role>;                          -- Debian/Ubuntu: log_directory outside PGDATA
GRANT SET ON PARAMETER session_preload_libraries, auto_explain.log_min_duration,
      auto_explain.log_analyze, auto_explain.log_buffers, auto_explain.log_timing,
      auto_explain.log_format, auto_explain.log_nested_statements TO <role>;
```

Two of those are worth remembering because they mislead. `pg_read_server_files` governs *which paths*
may be read, not whether the functions may be called — a role holding it still gets `permission denied
for function pg_read_binary_file` without the `EXECUTE` grants. And `auto_explain.*` are *placeholder*
GUCs until the module loads, so each needs its own `GRANT SET ON PARAMETER`; granting
`session_preload_libraries` alone gets you as far as the next refusal.

**Two properties of the harness that only the writes tier exercises**, because a trial there
completes tens of operations rather than tens of thousands:

- **Publishing refuses a run with a row past the 10% relative error the report calls uncomparable.**
  A slow workload on a skewed corpus produces exactly such rows when its sampling is off
  (`append-type-and-tag` at 121%, `decide-then-append` at 24%), and a published run carrying them
  is not a measurement.
- **The entity walk's counter has the lifetime of the trial** (`ThreadContext`), not of the
  `WorkloadContext` JMH rebuilds per iteration. Restarted per iteration, the walk would re-draw the
  head of a steeply skewed corpus twelve times a trial: a one-thread `decide-then-append` completing
  **39 operations across twelve iterations** draws entities 0, 1 and 2 nearly every time, and entity
  0 holds 455.092 events at ~1.6 s a read, while eight threads on the same budget cover entities 0–7
  and beyond, diluting the hot entity from about a third of operations to about 1/185th. A
  one-thread against eight-thread comparison then measures the entity distribution, not concurrency
  — a spurious 71×, where eight threads cannot make one operation seventy times faster. Carried
  across iterations, a slow workload samples the distribution instead of re-drawing its head.

**Drift is 1.12%**, under even the default 2%, so the 10% cap the profile declares is slack: it is
sized for ~25 ops/ms at eight writers where the measured figure is 4.7.
And `append-none` scales only 3.01 → 4.69 ops/ms from one writer to eight (1.56×) against 11.3 → 33.5
(3×) at 100.000 on a container. An unconditional append takes no advisory lock, so that ceiling is GIN
maintenance and WAL at ten million rows — the most interesting thing in the writes profile, and it
deserves measuring on purpose rather than as a control.

#### The DCB check's shape, and the alternatives this corpus rejected

**The check derives its SQL shape from the criteria per append** — an ordered probe walking
`idx_events_stream_position` forward from the cursor when the criteria carry one, the tag path
planned from its bound values when they do not — and there is no mode to configure. Every part of
that sentence is the measured answer to an alternative that looks equally plausible on paper, and
this corpus is where each was measured. The alternatives and their figures, so none is re-tread:

**Alternative: one uniform `NOT EXISTS` check for every criteria, left to the plan cache.** The
obvious spelling — and measured here, a conditional append carrying one type and one tag costs
66.03 ms/op against 0.328 ms/op unconditional at one writer (~190-220×), with 47–147% relative
error. The captured plans say why it cannot be fixed by planning alone — *both* of its plans are
wrong:

| | custom | generic |
|---|---|---|
| access path | Bitmap Heap Scan via `idx_events_stream_tags` | **Seq Scan** |
| cursor `ROW(event_tx, event_position) >` | in the **Filter** | in the Filter |
| tag | in the Recheck Cond | in the Filter |
| rows discarded | 16.806 | **10.000.008** |
| buffers | 19.965 (`exact=16125` heap blocks) | 433.299 |
| actual time | **44.4 ms** | **1251 ms** |
| planner's estimate | cost **130.35** | cost 250.21 |

- The custom plan is the better of the two and PostgreSQL keeps it, but binding the tag value sends
  the planner to `idx_events_stream_tags` with the cursor demoted from a start condition to a
  filter — so the check exhausts *the entity's whole history* (455.092 events on the head entity)
  instead of the events after the cursor. That materialisation is the ~190×, and the error bars are
  the plan cache and the entity-size ramp on top of it.
- **Forcing the generic plan** is not a way out: measured, **1248.50 ms/op — 20× worse**, matching
  its captured Seq Scan almost exactly. (A capture from another workload — `append-types`, whose
  filter binds no tag — shows an index-scan generic plan and makes this alternative look attractive;
  reading a ratio off two plans is not measuring it.)
- **Forcing the custom plan on every append** changes nothing at this tier — it is the plan already
  in effect — and at the medium tier it buys the or-groups behaviour back at 2.4× on types-only
  filters. Dominated by the probe on every measured row.

**The probe, measured against that alternative: 5.5× better on every cursor-bearing row.**
`(SELECT event_position ... WHERE stream and cursor and filter ORDER BY event_tx, event_position
LIMIT 1) IS NULL` walks the position index *forward from the cursor* and stops at the first match,
so its cost is the events after the cursor (~0.2µs per row walked) rather than the entity's
history: `append-type-and-tag` 11.93 against 66 ms/op, with the 47–147% error bars collapsed to
under 10% — the scatter belongs to the materialising plan, not to the store.

**Why the no-cursor branch is planned per execution rather than cached.** The probe needs a cursor
to start from, so the no-cursor case — the uniqueness pattern, "this basket was never checked out",
criteria with `Optional.empty()` — takes the tag path. Left as a reused prepared statement, that
path's steady state is a **1164 ms/op sequential scan** on stale and empty boundaries while a
0.06 ms custom plan sits unused: `NOT EXISTS` is priced by expected-first-row, DCB expects *no*
row, and from the tenth execution the generic plan wins the estimate and loses the store. Planned
from its bound values every time (`setPrepareThreshold(0)`), the same boundary measures
**2.42 ms/op** — per-execution planning is noise against a 486× plan defect.

**The criteria-shaped check, measured whole on this corpus** (the `dcb-boundary-staleness`
published run, external PG18, one thread, `append-none` at 0.32 ms/op beside it): empty boundary
~2.3 ms/op, **traffic-mix boundaries ~26 ms/op (~83×)**, pinned half-stream-stale boundary
~590 ms/op at **0.7% relative error** — 2.75M rows walked at ~0.215 µs each, linear and utterly
predictable, and reproduced across profiles (`append-type-and-tag` at 26.1 and 26.3 ms/op in the
same day's `large-tier-writes` and staleness runs). The traffic-mix figure is a renewal identity
made visible: under *any* stationary write mix, entities recur at the rate they are written to, so
the mean probe walk is about one event per entity active in the stream — **~0.2 µs × the entity
count, whatever the skew and whatever the volume**. Entity count, not event count, prices the
average check on a `TAGGED` stream. (A rank-ordered walk, whose draws are all head entities with
near-fresh cursors, measures ~37× — a lower bound, not the mix.)

**How a caller avoids the stale walk depends on why the cursor is old.** An entity that has been
moving gets a fresh cursor from re-reading its boundary, which a conflict-retry loop does anyway.
A long-idle entity does not: its last matching event simply *is* old, and re-reading cannot advance
a cursor past events that do not exist — which is why `decide-then-append`, which faithfully
re-reads, still pays the walk on idle entities. What the read does establish is that nothing
matching sits between that old cursor and the head it read at, so a decider may present the *head*
as the expected reference — claiming exactly what was proven — and the probe starts where the
reader stopped. Sound because of the `pg_snapshot_xmin` barrier (nothing a running transaction
later commits can order below a head readable now), with one rule: read the head *before* the
boundary, and bound the boundary read at it, so everything at or below the presented head was
visible to the read that decided. The head is `EventSource.head()` — the reference columns off the
stream position index behind the same barrier, no payload, whatever type sits at the head.
`decide-then-append-fresh` is that pattern as a workload, beside its naive sibling in
`large-tier-writes` and `dcb-boundary-staleness` — and measured, it is the best-behaved write
number at this tier: **~4.0 ms/op at 4–7% relative error, reproduced across both profiles at
0.249/0.250 ops/ms** — a whole correctly-done decision (two bounded reads plus the checked append)
at ~12× a blind insert, **~125× its naive sibling** and ~6.5× under even the average traffic-mix
check, since the presented head leaves the probe nearly nothing to walk. It is also the only
conditional write that scales with writers under `TAGGED` (0.250 → 0.741 ops/ms at eight, 3.0×):
the context's single advisory lock serialises only the append, which the pattern shrinks to a
sliver of the operation while the reads run in parallel. Zero conflicts at eight spread writers,
which is the concurrency-correctness check for presenting the head — other writers' events land
after it but match nothing in the filter, so the probe passes them.

**~83× an unconditional append on this corpus's traffic-weighted boundaries against the uniform
alternative's ~190-220×**, at error bars that describe the store. The or-groups cliff belongs to the rejected
alternative alone (14× at two facts against the probe's 2.62× at ten), which is why no profile
asks the plan-cache question any more: it is closed, the figures in this section are its record,
and the `-not-exists`-suffixed baselines under `results/` are the rejected alternative's committed
measurements — kept under that suffix so publishing the shipped check's runs cannot overwrite the
evidence behind the rejection.

Two findings that are about the workload rather than the check:

- **`decide-then-append` at this tier is dominated by its unbounded decide read**, not its append —
  and under the traffic-weighted walk that is now the whole row: ~500 ms/op at one thread with a
  67% error bar, because 8% of draws land on the hot entity whose 455k-event history reads at
  ~1.6 s (lossy bitmap, an external-merge disk sort, JIT — three cliffs at once), and which
  entities a short window catches is a lottery. That bar is the workload's honest content — the
  cost of skewed traffic through an unbounded read — not harness noise; no check shape helps
  there, bounding the read does, and `decide-then-append-fresh` beside it measures what bounding
  is worth: ~4.0 ms/op against ~500. Its 1-thread-to-8-thread gap is head dilution from the walk's slice snap (the hot
  entity falls from 8.3% of draws to 2.8% of the aggregate), never concurrency.
- **The walk draws entities with the corpus's own Zipf skew** (`WorkloadContext.nextWeightedRank`):
  a stateless draw positioned by the rotation counter, snapped to the thread's own residue class so
  `spread` slices stay disjoint and `one-stream` still draws exactly the boundaries `spread` draws,
  never landing on a reserved companion. The alternatives each measure the wrong thing: a
  rank-ordered walk reads only the head (every draw of a slow trial is a giant entity, which turns a
  1-vs-8-thread comparison into a coverage comparison — the spurious 71× above), and a *uniform*
  draw reads mostly the tail, whose boundaries sit millions of events back, so `append-type-and-tag`
  measures 124 ms/op ("393×") with the probe walking ~500k rows per check: the staleness cost of a
  mix no real traffic produces, dressed up as the check's price. Weighted, the mix is the one that
  wrote the store — and the measured 26 ms/op is the renewal identity above. The deliberately-stale case is
  measured with its cursor age pinned in `dcb-boundary-staleness` instead of being blended into a
  mean. The snap is exact at one thread and dilutes only the very head at T threads (each rank is
  owned by one thread with its T-wide bucket's weight) — the price of never manufacturing
  contention under `spread`.

### Choosing a stream design: one stream per context, or one per entity

The question every application author has to answer first — a stream per bounded context with
entities told apart by tags (`inventory/default`, every event tagged `sku:`), or a stream per entity
with the id as the purpose (`inventory/WIDGET-42`). Both are ordinary uses of `EventStreamId`, and
the answer is measured rather than guessed. `stream-design-tagged` and `stream-design-per-entity` are the
same corpus in every property but that one — 100.000 events, `CLEAN`, `REALISTIC`, 2000 entities,
one seed — so the difference between them is attributable.

**Per-entity wins or ties everything except reading a context in order.** Measured per-entity ÷
tagged, PG18, 0.00% store drift on both sides, with `append-none` as the control that must not move
(1.04× at one thread, 0.98× at eight):

| workload | 1 thread | 8 threads |
|---|---|---|
| `append-type-and-tag` (the canonical DCB check) | 4.2× | **16.8×** |
| `decide-then-append` | 1.4× | 2.3× |
| `query-by-stream-cold` | 2.4× | 2.2× |
| `query-by-tag-needle` | 1.5× | 1.4× |
| `query-by-stream-hot` | 1.2× | 1.2× |
| `query-last-event-by-stream` | 1.1× | 1.2× |
| `query-by-tag-swathe` | 1.1× | 1.0× |
| **`query-stream-page`** (matchAll, 500 events, in order) | **0.074** | **0.066** |

- **The 16.8× on conditional appends is the advisory lock, not the index.** Appends are serialized
  per stream by `pg_advisory_xact_lock` keyed on `(prefix, context, purpose)` — so under `tagged`
  every conditional append in a context takes the *same* lock and eight writers take turns, while
  under `per-entity` writers to different entities take different locks and do not meet. The gap is
  4.2× single-threaded and grows with writers, which is the signature of contention rather than of a
  cheaper plan.
- **The one cost in this run is paging a context in order: 13–15× slower — and the run was measured
  without `idx_events_context_order`, the index that serves exactly that read.** Under
  `per-entity`, reading a whole context *is* a cross-entity read, so `stream_purpose` is unbound, and
  it is the second column of both `idx_events_stream_position` and `idx_events_stream_tags`: on that
  schema an ordered read lost its start condition and the `LIMIT` could not be pushed into the scan.
  `(stream_context, event_tx, event_position)` is the index that gives a context read its start
  condition back — entered at the context, walked from the cursor, so a page costs the page — which
  is what the `query-stream-page` row is expected to show on a re-run of this pair. Anything shaped
  like it — a whole-context replay, a `Projector` over a context, an export — is the shape that index
  is for; only the page is measured: `replay-batches` is not in these two profiles.
- **Read one entity through its own stream, or the design buys you nothing.** This is the trap, and
  it is entirely in the calling code: `EventStreamId.forContext("inventory")` with a wildcard purpose
  addresses a per-entity corpus *the tagged way* and lands in exactly the unbound-column-2 case
  above. Measured on the same per-entity corpus, the savepoint probe (`.backwards().limit(1)`) is
  **0.562 ops/ms addressed by tag against 16.183 addressed by stream** at one thread, and 2.938
  against 67.448 at eight — 23–29×. Read by tag it looks like a 24× regression against `tagged`; read
  by stream it is ahead. Choosing `per-entity` and then querying by tag is the worst of both.
- **The suite guards that distinction rather than trusting it.** Each `query-by-entity-*` /
  `query-by-stream-*` pair is the *same* query asked two ways, so on the `tagged` corpus the two must
  report the same number — a gap there is a harness fault, not a finding. They do agree (0.046/0.047,
  8.062/8.517, 13.915/14.387 at one thread), which is what licenses reading the per-entity gap as the
  cost of addressing.
- **Not measured here, and it is the real bill for `per-entity`:** 2000 distinct purposes are 2000
  distinct streams to an observer, and one turning the purpose into a metrics tag has to bound it (the
  Micrometer binding caps it). Every target here is unobserved, so this comparison says nothing about
  that cost; it is the observer's, measured with the observer.

**Caveats, in the suite's own terms.** These are Testcontainers runs on a developer machine:
direction and rough magnitude, deliberately not published under `results/` — the publisher refuses a
Testcontainers run for exactly this reason. Several per-entity figures carry 29–36% relative error
(`append-type-and-tag` at one thread is 7.069 ± 2.042; `query-by-stream-cold` at eight is 76.944 ±
28.053), so read those as "clearly faster" rather than as ratios to two digits. The `append-*`
workloads grow the store 165–172% within an iteration on **both** sides, which is why the pair is
compared and neither figure is quoted alone. The entity count at which the answer flips is not
established: 2000 is one point on that curve, and the corpus knob to move is `entityCount`.

### What a shared append lock costs, and what a shared boundary costs

The three `write-contention-*` profiles are one corpus (100.000 events, `PER_ENTITY`, 2000
entities) driven three ways, so the difference between them is where the writers meet: `spread`
gives each thread its own entity, hence its own stream and its own advisory lock; `one-stream`
draws the *same* rotation of entities and writes every append into the hot entity's stream, so the
lock is shared and no two appends conflict; `one-boundary` puts every thread on the hot entity, so
they share the lock and the boundary. PG18, unobserved, `append-none` as the control that must not
move (11.3 / 11.6 / 10.9 at one thread; 33.5 / 34.2 / 33.6 at eight — it does not).

`append-type-and-tag`, the canonical DCB check, in ops/ms:

| threads | `spread` | `one-stream` | `one-boundary` | `one-boundary` useful |
|---|---|---|---|---|
| 1 | 5.450 | 1.303 | 8.150 | 8.150 |
| 4 | 16.982 | 1.358 | 6.399 | 6.09 |
| 8 | 24.058 | 1.394 | 4.657 | 4.02 |
| 16 | 23.587 | 1.335 | 1.241 | 0.22 |

- **A shared lock does not slow an append down; it stops throughput scaling at all.** Spread
  writers go 5.45 → 24.06 from one to eight threads (4.4×, saturating at sixteen); writers sharing
  one stream's lock go 1.30 → 1.39 (1.07×) across the same sixteen-fold increase. That flatness is
  the ceiling the advisory-lock note above warns about, and it is the half of that note the suite
  puts a number on. The `~5%` in it is a different quantity — what the lock costs when
  nothing contends for it — and measuring that needs a build with the lock removed, which is why it
  stays a recorded observation.
- **Read the one-thread ordering as the arrangement, not the lock** — with one writer nothing
  contends, so what separates 1.30 from 5.45 from 8.15 ops/ms is *where each profile addresses its
  append*, and the captured plans say so directly rather than by elimination. Each profile explains
  the append it actually issues, and a plan heading names the mode it was captured under — a capture
  that ignored the mode would return three byte-identical plans for throughputs differing fourfold,
  which is what the heading exists to make visible. The plans here show the `NOT EXISTS`
  spelling of the check; the shipped probe reads the same predicate from the same cursor, so the
  arrangement story is identical — what separates the three is where the scan starts relative to
  the cursor, not how the check is spelled:
  - **`spread`** — stream and tag are the same entity, and the cursor is that entity's own last
    event. The `NOT EXISTS` starts at the cursor and stops: no rows removed, 3 buffers, **0.017ms**.
  - **`one-stream`** — the artificial one, and it shows: the append is addressed at the hot entity's
    stream while the tag and the cursor come from the *rotated* entity, so the scan starts at a
    cursor belonging to a different entity and walks the hot stream's rows to reach the tag —
    `Rows Removed by Filter: 13`, 9 buffers, **0.059ms** (70 rows and 24 buffers on
    `decide-then-append`). That is the cost of a boundary check hunting one SKU inside a stream every
    thread is growing, and it is the whole of the one-thread gap. Its *custom* plan even changes
    shape — a bitmap index scan on `idx_events_stream_tags`, cost 52.03 against the generic plan's
    15.57 — so this is the one arrangement where the two plans disagree.
  - **`one-boundary`** — stream, tag and cursor are all the hot entity, and the cursor is the
    boundary the writer itself just wrote, so it sits at the head of the index (`7349218/100008`, not
    the corpus midpoint). Nothing to walk, nothing removed, **0.027ms**. That is why it is *faster*
    than `spread` at one thread despite dumping into one stream.
  - **`decide-then-append` is a read cost, not an append cost.** On `one-boundary` at one thread,
    where nothing conflicts, it measures **22.30 ms/op** against an append statement the server
    executes in **0.223ms** — so ~99% of it is the decide read. That is what "it re-reads the
    boundary every writer is growing" costs when the writer growing it is you.
- **A second run of the trio reproduces it**: `append-type-and-tag` at
  1/4/8/16 threads came back 5.77 / 16.91 / 23.91 / 23.44 (`spread`), 1.36 / 1.37 / 1.42 / 1.34
  (`one-stream`) and 8.85 / 6.30 / 4.76 / 1.23 (`one-boundary`), with the control flat and the
  one-boundary conflict rate again 0% → 5.0% → 13.4% → 82%. The table above is the first run; the
  second agrees within its error bars.
- **At one shared boundary, adding writers makes the system strictly worse.** Not slower per
  operation — worse in work done: useful appends fall 8.15 → 0.22 ops/ms from one writer to
  sixteen, a 37× collapse, while the conflict rate climbs 0% → 4.9% → 13.6% → **82%**. Throughput
  alone hides it (1.241 ops/ms at sixteen threads still looks like work), which is exactly why the
  report carries a useful/s column beside the score. `decide-then-append` is worse still —
  0.042 → 0.222 ops/ms at 93% conflicts, so 0.042 → 0.016 useful — because it re-reads the whole
  boundary each time and that boundary is the thing every writer is growing.
- **What an application does with this**: a coupon redeemed at most N times, a counter, a single
  aggregate everyone touches — a boundary that hot has a one-writer ceiling, and more instances
  behind it buy nothing. Widening the boundary (one per basket rather than one per coupon) is the
  fix; the lock, by contrast, is bought off by the stream layout, which is what `PER_ENTITY` above
  is for.
- **Same caveats as the stream-design pair**: Testcontainers on a developer machine, so direction
  and magnitude rather than publishable figures, and both profiles grow the store 68–69% within an
  iteration. The relative errors here are tighter than in that pair (2–10%), and the comparator
  reports the `spread` → `one-stream` gap as outside both error bars at every thread count.

#### How long the lock is held, and what a network hop adds

**The one-stream ceiling is the time the lock is held, and the network is part of it unless the append
keeps it out.** `write-contention-one-stream` over an external target, with `delay-proxy` adding a hop and
`ServerCpuProfiler` (`-Dbenchmark.server.cpu=<cgroup file>`) adding the server's CPU per operation to the
report, measures it directly: sent as separate calls (lock, INSERT, COMMIT), the hot stream's ceiling fell
from ~0.56 to ~0.23 decisions/ms when ~1.7ms of round trip was added, two round trips inside every hold;
sent as one pipeline it is ~0.78 at the same distance, and the server's CPU per decision fell by a third.
On the reference machine, published as `write-contention-one-stream-ext` and `...-ext-latency`
(`results/0.15.0-SNAPSHOT/`, with the separate-calls runs beside them under `-separate-calls`), the hot
stream goes from 0.23–0.24 to ~1.9–2.0 decisions/ms at 1.86ms of round trip (8×, the control identical),
and near the server ~10% from four writers up (the back-to-back `-rerun` pair; a pair run hours apart
showed a loss its own control's drift explains — run a before/after pair back to back).
Those VM runs, their caveats (a container on a four-core VM, client and server sharing the cores) and the pitfall
that makes a pipeline measure exactly like none (an untyped NULL) are in `docs/design/append-lock-hold.md` at
the repository root. Two things about measuring it that apply to any profile:

- **A server-CPU window must start after the iteration's setup.** JMH calls a profiler's
  `beforeIteration` before `@Setup(Level.Iteration)`, and an append workload's setup restores the corpus,
  which costs the server far more than the iteration's appends — measured, it doubled the CPU per append.
  `CorpusState` marks the window's start after the restore (`ServerCpuProfiler.iterationStarts()`).
- **Probe more executions than the driver's `prepareThreshold`.** pgjdbc sends a statement differently
  once it is server-prepared, so a probe of a statement's first few executions can show a round-trip
  saving that the steady state does not have.

### What keeping personal data detached costs

`shredding-cost` and `shredding-cost-detached` are one corpus spec but for the payload profile
(`SHREDDED` against `SHREDDED_DETACHED`, which writes through a storage set to
`ShreddableValuePlacement.DETACHED`, so the corpus is its own). Testcontainers PG18 and the in-memory
store, one thread, a first run — direction and magnitude, not published:

| workload | inmem | postgres:18 |
|---|---|---|
| `query-crm-shredded` (500 events, two sealed values each) | 0.335 → 0.203 ops/ms | 0.189 → 0.114 ops/ms |
| `query-crm-raw` | 2.752 → 0.463 | 0.381 → 0.177 |
| `append-crm-shredded` | 26.8 → 25.8 (inside the error bars) | 1.22 → 0.97 (16% error on the embedded side) |
| `append-crm-new-subject` | 25.9 → 26.0 | 1.05 → 1.02 |
| `append-none` (control) | 33.8 → 35.5 | 2.14 → 2.41 |

- **The cost is on the read, and it is mostly the payload rewrite.** ≈ 3.5 ms per 500-event page on
  PostgreSQL (≈ 7 µs per event) and ≈ 1.8 ms in memory, where there is no lookup at all: each payload
  holding a reference is parsed and written back to embed the value, and the serde parses it again.
  The raw rows show it plainest, since a raw read does nothing else per event. The PostgreSQL lookup is
  one `ref = ANY(?)` query per page.
- **Writes do not move** beyond their error bars: the values ride in the event's own statement.
- `compare` reports only the four read rows as outside both error bars. The reasoning, and the
  rejected alternative of an SPI carrying parsed payloads, is in `docs/design/shredding.md`.

