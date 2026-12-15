# CLAUDE.md

Guidance for Claude Code (claude.ai/code) when working in **`sliceworkz-eventstore-infra-postgres`**.
These are the deep operational notes for the PostgreSQL backend -- ordering and boundary semantics,
locks, schema and trigger repair, migrations, diagnosis SQL, measured plan behaviour. The root
`CLAUDE.md` carries only a digest of the facts that bind outside this module.

## PostgreSQL Specific Notes

- Table schema can be prefixed (useful for multi-tenancy or isolation)
- Schema handling is the builder's `DatabaseInitMode`: `ENSURE` (the default) creates what is missing, `VALIDATE` only checks, `NONE` trusts the DBA, and `RECREATE` (`.recreateDatabase()`) drops and recreates the tables — the one destructive mode, named for it, for tests and fresh deployments only
- Uses HikariCP for connection pooling
- Separate DataSource for monitoring queries (optional, defaults to main DataSource)
- Tests use Testcontainers for isolated PostgreSQL instances
- Requires the `btree_gin` extension (a standard contrib extension, available on the major managed Postgres offerings). Schema initialization installs it and schema validation requires `idx_events_stream_tags`, a combined stream+tags GIN index that serves DCB reads scoping by stream *and* filtering by tags in one index. The B-tree indexes are retained for ordered stream replay (GIN cannot serve `ORDER BY`)
- **Installing that extension needs `CREATE` on the *database*, which is not `CREATE` on the schema.**
  `btree_gin` is *trusted* (PG13+), so no superuser is involved — but a role granted `CREATE` on its
  schema and nothing on the database, the ordinary locked-down deployment, creates every table, index,
  function and trigger here and then cannot create the extension. Because the schema scripts are one
  transaction, that is not a missing index: the whole schema rolls back and the store does not start.
  See "Database privileges" in the postgres module's README for the table of what each
  `DatabaseInitMode` needs.
  - **The DBA-installs-it-once split is the recommended answer, and it costs the application role
    nothing afterwards.** `ensure-schema.sql` pre-checks `pg_extension` and skips the statement
    entirely when the extension is present, so an unprivileged role starts against it indefinitely —
    not even a `NOTICE`. (A bare `CREATE EXTENSION IF NOT EXISTS` would also work, since
    PostgreSQL's `IF NOT EXISTS` short-circuit precedes its privilege check, but it puts a `NOTICE` in
    every startup log and issues DDL a `VALIDATE`-style deployment has no business issuing.)
  - **The remaining failure names its remedies.** A `RAISE` in the `insufficient_privilege` handler
    reports the extension, the privilege distinction, and both ways out (`CREATE EXTENSION btree_gin`
    once, or `GRANT CREATE ON DATABASE`), instead of a bare `permission denied to create extension`
    wrapped in `Failed to execute database script`.
  - **The schema advisory lock does not cover this statement**, because it is keyed on the table prefix
    while an extension is database-scoped. Two stores with *different* prefixes starting together on a
    database without `btree_gin` therefore race on `pg_extension_name_index` — the same shape of race
    the prefix-keyed lock exists to prevent on the catalogs, with the loser rolling its whole schema
    back. The block
    swallows `duplicate_object` and `unique_violation`: by the time either surfaces the winner has
    committed (a conflicting catalog insert blocks until it does), so the opclasses the index needs are
    visible to the loser's transaction, and it goes on to create its index.
  - **Where the extension lives is not a constraint.** `CREATE EXTENSION btree_gin SCHEMA extensions`,
    the convention on several managed offerings, serves the index with no `search_path` change and no
    `USAGE` grant on that schema — default operator class resolution is not `search_path`-filtered.
  - `PostgresBtreeGinPrivilegeTest` pins all four down per backend (16, 17, 18).
- **Ordering is the `(event_tx, event_position)` tuple everywhere — reads, every bound (the read bound and the item bounds), and the
  optimistic-locking check.** `event_position` is a `bigserial` taken at insert time and `event_tx` is
  `pg_current_xact_id()`, assigned independently, so the two orders genuinely disagree: a transaction can
  carry a lower position and a higher tx than one that committed before it. The read path's
  `pg_snapshot_xmin` barrier makes that ordinary rather than exotic — it withholds an event whose
  transaction is still in flight, so a reader takes a reference and the event surfaces afterwards, sorting
  later on a lower position. Any predicate over the log's order goes through `addCursorBoundary` or
  `addUntilBoundary`; comparing `event_position` alone is a different order and silently drops events.
  Writers that do not hold the append lock (unconditional appends, `importEvents`, raw SQL) are where the
  inversion actually comes from, which is why the advisory lock below does not subsume this
- **That tuple comparison is written as a SQL row constructor — `(event_tx, event_position) > (?, ?)` —
  and the lexicographic expansion it is equivalent to is several times slower.** SQL defines the two as
  the same predicate, so nothing about what a boundary *means* depends on the spelling. What depends on
  it is whether PostgreSQL can use it: a boundary is nearly always conjoined with `stream_context = ?
  AND stream_purpose = ?`, and `idx_events_stream_position` is `(stream_context, stream_purpose,
  event_tx, event_position)`, so with the leading two pinned by equality a row comparison over the
  trailing two becomes an index **start condition** — descend once to the cursor, walk the leaves in
  order — and a page costs what the page returns. A disjunction is not a start condition and lands in a
  `Filter`.
  - **Measured** (PG18, 100.000-event `TAGGED` corpus, cursor at the midpoint, one page of 500). The
    expansion still used the index, but only for the stream columns, and then discarded every event
    before the cursor to reach page one: `Rows Removed by Filter: 27500`, 1295 buffers, 3.344ms. The row
    comparison starts the scan at the cursor: nothing filtered, 27 buffers, 0.165ms. End to end that was
    **2.9× on a five-page cursor walk and 2.0× on a projector run**, with `query-stream-page` and
    `append-none` — the shapes carrying no boundary — unmoved, which is what says the difference is the
    boundary and not the machine.
  - **The cost of the expansion grows with how deep the cursor already sits**, not with the page size.
    That is the wrong shape for the way `Projector` pages, and it grows silently: every result is
    correct, so only a plan shows it.
  - **The DCB check leans on the same property.** The ordered probe carries this boundary as its
    start condition, so its cost being "events after the cursor" rather than "cursor depth" rests
    on the row comparison reaching the `Index Cond` — spelled as the expansion, the same predicate
    lands in a `Filter` and the walk starts at the top of the stream (measured 19.5ms against
    0.23ms for the canonical `type + tag` check at 100k events).
  - **There is no setting for this, deliberately.** The two spellings are semantically identical, so no
    deployment can want the slower one, and a knob whose right value is the same everywhere is an
    unmade decision left in the code. `PostgresCursorBoundaryTest` guards it per backend (16, 17, 18):
    the boundary must reach the `Index Cond`, with no `BitmapOr` and no `Sort` above the scan. That test
    exists because the expansion is what anyone rewriting this would naturally reach for, and nothing
    else would notice.
  - **A related trap in the same statement**: the read path's `ORDER BY event_tx::xid8, event_position`
    looks redundantly cast and is not. The select list projects `event_tx::text`, which PostgreSQL names
    `event_tx`, and SQL resolves a bare name in `ORDER BY` to an **output** column before it looks at the
    table — so `ORDER BY event_tx` sorts by the *text* rendering of a transaction id (`'9'` after `'10'`)
    on an expression no index can supply, putting a `Sort` above every ordered read. Written as an
    expression the name cannot be captured. Do not "simplify" that cast away
- **A long-running *writing* transaction anywhere in the cluster freezes what this store can read.** The
  barrier above is `event_tx < pg_snapshot_xmin(pg_current_snapshot())`, and `pg_snapshot_xmin` is the
  oldest transaction id still running — a property of the whole PostgreSQL cluster, not of this store.
  Every event appended since the oldest open transaction took its id is invisible here until that
  transaction ends. **Nothing fails**: reads just stop advancing, projections go quiet, bookmarks
  stop moving, `SELECT count(*)` in psql shows the events are there, and when the blocker finally
  ends everything appears at once. `PostgresVisibilityStallTest` demonstrates it end to end.
  - **Subscribers are woken when the withheld events surface, not when they were appended.** A
    `NOTIFY` is delivered at the appending transaction's commit, which during a stall is before its
    events are readable. Delivered then, it would wake a subscribed projection that reads nothing —
    and a listener that reads nothing counts as caught up (see `OptimizingAppendListenerDecorator`),
    so nothing would wake it again when the blocker ends: it would sit exactly as many events behind
    as were appended during the stall, until the next append to its stream, which on a quiet stream
    is indefinitely. So the append monitor (`NewEventsAppendedMonitor`) parks a notification whose
    `event_tx` is not yet below `pg_snapshot_xmin`, re-reads the barrier every poll slice while
    anything is parked, and delivers what has become readable — coalesced to the latest reference per
    stream, so a stall on a busy stream holds one entry per stream, not one per append. The cost
    while nothing is parked is nothing; while something is, one `SELECT pg_snapshot_xmin(...)` on
    the monitoring connection per slice. The rejected alternative — a listener reporting how far it
    could read, and the store re-delivering until it reaches the target — loses because a listener
    cannot tell "nothing readable yet" from "nothing matches my query", and re-delivering on either
    is the busy loop the decorator exists to prevent. The bookmark monitor needs none of this: a
    bookmark read is deliberately not behind the barrier.
    `PostgresVisibilityStallTest.testAppendNotificationsAreWithheldUntilTheEventsAreReadable` pins
    the deferral at the SPI, `testASubscribedProjectionCatchesUpWhenTheBlockerEnds` the symptom.
  - **This is also the one place the library logs a stall.** A notification is withheld for the few
    milliseconds an older append is still in flight on every busy store, which is not worth a line;
    one withheld for longer than `WITHHELD_NOTIFICATION_WARN_MILLIS` (10s) is a WARN naming the
    storage, how long, how many streams are affected and the diagnosis query, once per stall, and an
    INFO when it clears. The same two moments are reported to the observer
    (`EventStoreObserver.visibilityStallChanged`, cleared on close too) and judged by `health()`
    (`HEALTH_VISIBILITY`, `DEGRADED` while the oldest withheld notification is past the threshold,
    with `withheldStreams` and `withheldForMillis`). Only a store with an append during the stall sees
    it — a stall on a store nobody is writing to withholds nothing and is still silent — so it
    complements the external monitoring below rather than replacing it. Tests shorten the threshold
    with the package-private `stallThreshold(Duration)`; production keeps the constant.
  - **Only transactions that have *written* count** — this is what makes the hazard narrow rather than
    severe, and it is worth being precise about. PostgreSQL assigns a transaction id lazily, at the
    first write, and only assigned ids enter a snapshot's xmin. A read-only transaction pins nothing,
    however long it runs, at **any** isolation level including SERIALIZABLE, and so does an `idle in
    transaction` connection that only ever read. So `pg_dump`, reporting queries, analytics reads and a
    replica feed are all harmless. What is not harmless: a batch job, an ETL run, a migration, or an
    `idle in transaction` connection that wrote before going idle. `SELECT … FOR UPDATE` and an explicit
    `pg_current_xact_id()` also assign an id without writing a row.
  - **The blocker does not have to touch the events table, or even this database.** Transaction ids are
    cluster-wide, so a writer in a *different database of the same cluster* pins this store's barrier
    just as effectively. Verified on PG17 and PG18. The operational rule is therefore "do not share a
    cluster with long-running write transactions", not "do not share a table".
  - **Read-your-own-writes does not hold** while a blocker is open: a caller can append successfully and
    not read the event back. Under DCB that surfaces as an optimistic-locking conflict a retry loop
    **cannot clear**. The append-side `NOT EXISTS` check deliberately carries no `xmin` filter, so it
    sees committed events the reader cannot; a decider re-reads its boundary, gets the same stale
    reference, appends, and conflicts again — for as long as the stall lasts. Not spurious, exactly:
    there really is a new relevant fact, it is just being withheld from the one party that needs it.
  - **The append advisory lock does not compound this.** A transaction that has only taken
    `pg_advisory_xact_lock` holds no transaction id, so neither the lock holder before its INSERT nor
    any appender blocked behind it pins the barrier. Only the INSERT itself does, for its own duration.
  - **Diagnosing it.** `backend_xid IS NOT NULL` is the whole predicate — filtering on `state <> 'idle'`
    or on `xact_start` age reports harmless read-only sessions as suspects:
    ```sql
    SELECT pg_snapshot_xmin(pg_current_snapshot());          -- the barrier
    SELECT pid, datname, usename, application_name, state,
           now() - xact_start AS held_for, backend_xid, query
    FROM   pg_stat_activity
    WHERE  backend_xid IS NOT NULL                            -- only these can stall the store
    ORDER  BY xact_start;                                     -- the oldest is the culprit
    ```
    Deliberately unfiltered by `datname`: the culprit may be in another database of the cluster. Run it
    as a superuser or as a member of `pg_read_all_stats` — `xact_start`, `query` and `state` come back
    NULL for other roles' sessions otherwise, and you get a row identifying the blocker with no way to
    tell how old it is or what it is doing. (`backend_xid` is readable regardless, so the `WHERE` clause
    still selects the right rows for any role.)
  - **The operation meters do not reveal this** — they count and time the calls the store makes, all
    of which keep succeeding throughout a stall. Beyond the withheld-notification signals above (the
    WARN, the observer callback, the health check), detection is external, on the database, using the
    query above.
    Two notes for whoever wires that up:
    - **Watch `pg_snapshot_xmin` standing still *while* something holds a transaction id**, not either
      alone. xmin also stops moving on a completely idle database, so "xmin has not advanced" on its own
      fires on every quiet store; "a transaction holds an xid" on its own fires on every append in
      flight. It is the combination that means events are being withheld.
    - **`now() - xact_start` reads zero for an ordinary application role.** `pg_stat_activity` blanks
      the columns describing another role's session for anyone who is not a superuser or a member of
      `pg_read_all_stats`, and blanks them to NULL rather than refusing — so the natural "age of the
      oldest blocking transaction" check reports a confident all-clear right through a stall another
      role is causing. `backend_xid` is *not* blanked, so a count of blocking transactions does survive
      on ordinary privileges; the age does not. Either grant `pg_read_all_stats`, or time the staleness
      of `pg_snapshot_xmin` from outside instead of asking the server how old the blocker is.
    - Do **not** measure the effect by counting withheld events: `count(*) … WHERE event_tx >=
      pg_snapshot_xmin(…)` has no index to use (there is none on `event_tx`), so it is a sequential scan
      of the whole events table every time it is sampled.
  - **The store is a mild instance of its own hazard**, which is why this is normal rather than exotic:
    an append in flight holds a transaction id, so a second append that starts later and commits first
    cannot read its own event back until the first one finishes. That window is one INSERT long and
    self-clearing, and `ConcurrentAppendVisibilityTest` is written to tolerate it (it re-polls). The
    same mechanism, with a blocker that lasts minutes instead of milliseconds, is the hazard above.
  - **A consequence for anything that would hold the store's *own* connections in a transaction.**
    Reads run on autocommit, which is what keeps the store out of its own blast radius. Moving
    `query()` to a cursor-based, autocommit-off streaming read would make a long-running read a
    long-running transaction — and while a purely read-only one still assigns no transaction id and so
    still pins nothing, that safety rests entirely on the streaming connection never writing. Any design
    that opens a transaction and reads for minutes needs to hold that property deliberately, or the
    store becomes its own worst blocker.
  - **Do not "fix" this by bounding the barrier** — falling back to reading everything committed once
    xmin has been pinned for a while trades a visible, self-healing stall for silent event loss in
    exactly the scenario the barrier exists to prevent. `ConcurrentAppendVisibilityTest` is what fails
    when you try.
- **A store restored logically into a younger cluster refuses to start.** `pg_dump` copies `event_tx`
  as data, so a `pg_restore` into a fresh cluster keeps the source's transaction ids (billions, since
  `xid8` carries the epoch) while the cluster assigns from a few hundred. Started, that store fails
  silently twice: the restored history sits above the `pg_snapshot_xmin` barrier and every read, `head()`,
  projection and DCB check sees an empty store while `count(*)` shows the rows; and the first append
  gets a low id and sorts *before* all of history — a restored bookmark is then ahead of every new
  event, and a lock check referenced in history sees nothing after it. `start()` therefore runs
  `clusterAheadOfHistorySql` before it starts the monitors and, if the newest stored event in the
  `(event_tx, event_position)` order is at or above `pg_snapshot_xmax(pg_current_snapshot())`, closes
  the storage and throws, naming the ids, how many events and streams are affected
  (`historyAheadOfClusterDetailSql`, run on the failure path only) and the remedies. Details that
  are load-bearing:
  - **One probe, whatever the store holds.** The head of a stream is its newest event in the
    `(event_tx, event_position)` order and every event belongs to one stream, so the highest
    `event_tx` among the stream heads is the highest in the table: the last leaf of
    `idx_events_global_order`, read backwards with `ORDER BY event_tx::xid8 DESC, event_position DESC
    LIMIT 1` — the `::xid8` cast is load-bearing there as on the read path, since the select list
    renders the column as text. The alternative — enumerating the streams with a recursive
    loose-index walk over `idx_events_stream_position` and probing each head — is exact too, but it
    is a probe per stream on every start, and on the per-entity layout the benchmarks recommend
    that is a probe per entity: 200.000 streams measure ~2.6s against ~0.4ms for the single probe.
    Reading the newest row by *position* would be one probe too and is wrong: after the first
    append to the restored store that row is the new, low-tx event, and the history above the
    counter is invisible to it. The cost of leaning on the global order index is that a database
    created before it existed and not migrated (see the README) answers the check with a scan of
    the table under `NONE`; `ENSURE` creates the index first and `VALIDATE` reports it missing.
    `PostgresRestoredIntoYoungerClusterTest` pins the plan shape.
  - **It runs under every `DatabaseInitMode`, `NONE` included** — that is the production mode and the
    one where nothing else touches the database before the monitors. So under `NONE` an unreachable main
    DataSource fails here, within the pool's connection timeout and naming the database, and the
    notification deadline is reached only by the realistic misconfiguration, a reachable main DataSource
    with an unreachable monitoring one (`PostgresNotificationStartupTest` keeps its two parked-caller
    scenarios in that shape for this reason).
  - **Before the monitors, not after.** Its connection is back in the pool before the monitors take
    theirs, and each monitor holds its connection for the life of the storage — so the other order
    deadlocks several stores starting on one DataSource: per-prefix tenants in one process, or the
    concurrent-ENSURE scenario's eight instances on a ten-connection pool, where five sets of monitors
    fill the pool and every check waits on a connection none of them will release. The cost is that
    `close()` cannot release a caller inside the check; the pool's connection timeout bounds it.
  - **`xmax`, not `pg_current_xact_id()`.** The latter assigns a transaction id to the checking
    connection — a startup check must not be the writing transaction the stall notes warn about. A
    stored id at or above the snapshot's xmax is one the cluster has never handed out, so a hit is
    unambiguous.
  - **A recursive loose-index walk, not `DISTINCT ON`.** The heads are enumerated one stream at a time
    off `idx_events_stream_position` (a probe per stream, each `O(log n)`, then one backward probe for
    the head), so the cost is bounded by the number of streams, not events. The natural alternative —
    `DISTINCT ON (stream_context, stream_purpose) … ORDER BY … event_tx DESC` — is exact but a full scan
    of that index on every start before PG18's skip scan, for a once-in-a-deployment mistake. Reading only
    the newest-position row loses: once anything has been appended to the restored store, that row is an
    ordinary low-id event and the history above the counter is invisible to it — exactly the state that
    must keep being reported, since by then the ordering is broken and not only the visibility.
  - **Deliberately not behind the visibility barrier**: the rows it looks for are the ones the barrier
    withholds.
  - The remedies, in the README's "Backup and restore": a physical backup (the counter travels with
    `pg_control`, so nothing here ever fires), `pg_resetwal -e/-x` on the stopped cluster while nothing
    has been appended yet (verified: the check clears and reads return; an event appended *before* the
    reset stays mis-ordered), or `EventStoreImporter` into a fresh store, which reassigns both ordering
    columns. `PostgresRestoredIntoYoungerClusterTest` pins the refusal under `NONE`/`VALIDATE`/`ENSURE`,
    the appended-after case, the closed storage, the untouched ordinary start, and the plan (index-only
    scans, no `Seq Scan`, no `Sort`, backward walk for the head).
- **Conditional appends are serialized per stream by a `pg_advisory_xact_lock`.** The optimistic-locking
  check is an `INSERT … WHERE NOT EXISTS (…)`, and under PostgreSQL's default READ COMMITTED isolation each
  statement fixes its snapshot when it starts, so two concurrent appends at the same consistency boundary
  both find it empty, both insert, and both commit — a silent DCB violation. The conflicting row is a
  *phantom* at the moment of the check, so no row lock can cover it. `append` therefore takes a
  transaction-scoped advisory lock, keyed on a SHA-256 of the table prefix plus `(stream_context,
  stream_purpose)`, before running the INSERT. Consequences worth knowing:
  - **The lock is taken as its own statement, before the INSERT** — this is load-bearing, not stylistic.
    Folded into the INSERT's `WHERE`, the statement would block with its stale snapshot already taken and
    the check would still miss the other appender's row: the same race with a lock in front of it.
  - **The lock is held for the server's work only: lock, INSERT and COMMIT go as one pipeline.**
    `conditionalAppendStatement` sends `[SET LOCAL lock_timeout; ]SELECT pg_advisory_xact_lock(?);
    INSERT …; COMMIT` behind one sync, so no round trip falls inside the hold; sent as separate calls the
    server held the lock across two round trips, which a network hop away is most of a hot stream's
    ceiling (measured 0.24 → 1.98 decisions/ms at +1.86ms RTT on the reference machine, ~10% near the
    server). Two things keep it one round trip and are
    load-bearing: the results are read positionally after the lock's (`insertedRows`), and **every NULL is
    bound typed** (`setNull(i, Types.VARCHAR)`) — pgjdbc, once the statement is server-prepared, describes
    a statement bound with an unknown-typed parameter again on every execution and syncs after each part,
    which silently restores the three round trips. The connection's `commit()`/`rollback()` afterwards
    send nothing. `PostgresAppendLockHoldTest` watches the lock holder through a delaying proxy, past the
    prepare threshold, and fails if it is ever `idle in transaction`. Reasons, measurements and the
    rejected alternatives: `docs/design/append-lock-hold.md`.
  - **Only conditional appends take it.** `AppendCriteria.none()` reads nothing and so cannot observe a
    stale boundary; a conditional append that misses one is still equivalent to the two having run in the
    order conditional-then-unconditional, which is a legitimate history. Bulk ingestion stays fully parallel.
  - **The key is the stream, not the filter.** Hashing the filter would be finer grained and unsound: two
    overlapping-but-unequal filters (tag `A` vs tags `A + B`) hash differently and would not exclude each
    other. An append not confined to one fully specified stream falls back to a storage-wide key.
  - **Cost**: measured at ~5% against 8 concurrent writers spread over 1000 streams. Conditional appends to
    *one* stream serialize for the duration of a single INSERT, so a hot stream (remember a stream is
    usually a bounded context, not one aggregate) is the ceiling to watch. Key collisions only make two
    unrelated streams take turns; they can never let a real conflict through.
  - **Why not `SERIALIZABLE`**: it is correct, but a poor fit. A DCB boundary check is always
    `event_position > <recent reference>`, i.e. a scan of the log's tail, which is exactly where every
    writer writes — so SSI predicate locks collide constantly. Measured on the same workload: 86%
    serialization failures and a third of the throughput, with disjoint boundaries falsely conflicting
    because the planner's choice (seq scan → relation-level `SIRead` lock) decides the granularity.
  - No DDL change, so no migration: the lock is entirely in the write path.
  - **The wait for it is bounded** by the builder's `lockTimeout` (default
    `PostgresEventStorage.Builder.DEFAULT_LOCK_TIMEOUT`, 10s; `Duration.ZERO` waits without bound), sent as
    `SET LOCAL lock_timeout` in the same round trip as the lock statement — pgjdbc pipelines the two
    parts of a `;`-separated statement behind one sync, so a bounded acquisition costs the wire what an
    unbounded one did. `SET LOCAL`, never `SET`: the connection goes back to a pool, and
    `PostgresLockTimeoutTest.theBoundIsScopedToTheAppendsTransactionAndNeverFollowsTheConnection` borrows
    the session an append ran on and checks `SHOW lock_timeout` still reads 0. A wait that outlives it
    fails as `EventStorageException` naming the stream and the bound, nothing written, the cause
    carrying SQLSTATE `55P03` (`lock_not_available` — recognised by state, never by message text). The
    hazard it bounds is not contention — a healthy holder hands the lock on within one INSERT — but a
    holder that has stalled: a paused JVM, a session the server still believes in after its client has
    gone. Without the bound every conditional append to that stream parks behind it inside a
    checked-out pool connection, the pool empties, and from then on *every* operation of the storage,
    on every stream, fails on the pool's connection timeout: one stalled stream takes the store down.
    With it the parked appends fail one at a time and return their connections, the store stays up for
    everything else, and `pg_locks WHERE locktype = 'advisory'` joined to `pg_stat_activity` names the
    holder. The same bound covers the per-lease lock (`requestLease`/`releaseLease`), and, because
    `SET LOCAL` lasts to the end of the transaction, the INSERT behind the append lock — which only
    ever waits on DDL. The schema scripts' own lock is deliberately not under it: a second instance
    waiting for a first one's `CREATE INDEX` on a large table is right to wait. The alternative — a
    session-level `lock_timeout` through the driver's `options` or the pool's `connectionInitSql` — loses
    because it bounds every statement of every caller sharing the pool, and only for pools this library
    builds. `PostgresLockTimeoutTest` pins the bound on appends and leases, its scope, the zero case
    and the default.
- **A read whose filter items carry different bounds is one ordered branch per item, merged in order,
  and planned from its values on every execution** (`perItemSql`, kept off the plan cache through
  `disableServerPreparation`). Items sharing their bounds — every filter without any — keep the single
  statement (`sharedBoundsSql`), with the shared bounds, the cursor and the read bound conjoined at the top
  level as index start conditions, the cursor and an item's `after` written as one comparison (the later)
  and the read bound and an item's `until` as one (the earlier). The rejected alternative — one statement
  with each item's range inside its own OR group — leaves the planner a walk over the widest range with
  every row filtered: measured on a million-event stream, 905.792 rows discarded to return 500 (~0.5 s on
  16, 17 and 18), against 4–5 ms for the branches; a generic plan of the branch statement collects a broad
  branch's every row and sorts them (~100 ms), which is why it is kept off the plan cache. A branch whose
  range is empty is left out, and a read with none left is not issued. In the consistency check the item
  bounds go into their own OR group, where the probe already starts at the expected reference.
  `PostgresItemBoundsPlanTest` pins the shape on 16/17/18; `docs/design/item-bounds.md` holds the
  measurements.
- **The DCB check's SQL shape is derived per append from the criteria — there is no mode, and the
  measurements behind that choice are recorded in the benchmark module's `CLAUDE.md`, with the
  rejected alternative's baselines under its `results/`.** The check asks one question — any event
  matching the boundary's filter after the expected reference? — and PostgreSQL has two
  fundamentally different ways to answer it:
  - **A criteria carrying an expected reference runs as the ordered probe**:
    `WHERE (SELECT event_position … ORDER BY event_tx, event_position LIMIT 1) IS NULL`. The
    `ORDER BY … LIMIT 1` steers the planner to `idx_events_stream_position` entered *at the cursor*,
    walking forward and stopping at the first match — and its *generic* plan is already that walk, so
    the cached plan is stable and good. *Which* position index is not left to the estimate: the check
    is scoped to one stream, so it carries no order-index admission predicate and the two wider order
    indexes are closed to it (see the index notes below). Without that, the cached generic plan walks
    the global order forward from the reference and filters on the stream columns — 56 ms per append
    against 0.02 ms where the checked stream sits 300.000 events behind its neighbours, and the
    boundary pinned at `head()` does not help, because a quiet stream's head is far back in the global
    order too. Cost is O(stream events after the cursor), ~0.2µs each:
    ~12 ms/op on a ten-million-event store's own boundaries, and no or-groups cliff — ten OR-ed
    facts cost 2.6× one, because the disjunction rides along the index walk instead of steering it.
  - **A criteria without a reference — the uniqueness pattern, "I decided on an empty boundary" —
    runs as `NOT EXISTS` with server preparation disabled for that statement**
    (`setPrepareThreshold(0)` through pgjdbc: no round trip, per statement text, cannot leak to the
    probe statement or any other on the connection; best effort against a `DataSource` that will not
    unwrap, which is one WARN rather than a failed append). Planned from its bound values it is a
    tag-index miss, measured 2.42 ms/op at ten million events. Keeping it off the plan cache is
    load-bearing: a `NOT EXISTS` is priced by how soon a row is expected to turn up, and a DCB check
    expects *no rows*, so the estimated-cost comparison that admits generic plans is structurally
    wrong for this shape at every width — cached, the very same statement was measured settling into
    a **1.16 s whole-table sequential scan in steady state** while its 0.06 ms custom plan sat unused.
  - **The probe's one accepted cost is a stale cursor**, linear in the stream events since it: half
    the large-tier stream back measured 605 ms/op, walked at ~0.22 µs/row with error bars under 3% —
    predictable, and bounded by the caller. A decide-then-append cycle whose reference is the
    boundary's own newest event pays it whenever the boundary is quiet in a busy stream — a stream
    per bounded context puts an idle entity's reference millions of rows back. Pinning at
    `EventSource.head()` *before* the read, and bounding the read with it, hands the probe a cursor
    at the stream head whatever the boundary; the head statement (`headSql`) reads the three
    reference columns off `idx_events_stream_position` (off `idx_events_context_order` for a context,
    off `idx_events_global_order` for a wildcard stream — the scope decides, never the estimate: see
    the order indexes' admission predicates below) behind the same `pg_snapshot_xmin` barrier as every
    read, so it can never run ahead of the reads it bounds (`PostgresVisibilityStallTest`,
    `PostgresHeadStatementTest`). Re-reading the boundary before appending — what a conflict retry
    does anyway — remains the fix for a reference held long.
  - **The alternatives, and why each loses — so nobody re-treads them.** One uniform `NOT EXISTS`
    for every criteria, left to the plan cache, binds the tag value and so sends the planner to the
    tag index with the cursor demoted to a filter: the check materialises the entity's whole history
    instead of the events after the cursor (~190× an unconditional append at ten million events,
    with 50–150% error bars from the plan cache flipping, a 14× cliff at two OR-ed facts, and the
    1.16 s steady state above on stale and empty boundaries). Forcing that statement's *custom* plan
    on every append buys back the cliff (9–15× where it bites) at 2.4× on types-only filters, and is
    dominated by the probe on every measured row. Forcing its *generic* plan is the whole-table scan
    itself — measured **20× worse** at the large tier. And what remains of the tag path's cost on a
    hot entity is a stream-layout question, not a planning one.

  `PostgresConditionalAppendCheckTest` pins the mechanism per version — a cursor-bearing criteria
  runs the probe and reaches the plan cache, a cursorless one runs `NOT EXISTS` and stays off it —
  and that neither branch changes what a consistency boundary means; the TCK holds both branches and
  the routing to the boundary contract on every backend.
- **Oldest supported PostgreSQL is 16** (`Builder.OLDEST_SUPPORTED_MAJOR_VERSION`). The schema itself only
  needs 13 — `xid8`, `pg_current_xact_id()` — but 16 is both the oldest version with a support life worth
  committing to (13 went end-of-life in November 2025, 14 follows in November 2026, 15 in November 2027)
  and the oldest the compliance run exercises: `Postgres16Backend` is in the TCK service file, because a
  support claim is worth exactly the versions the TCK runs against, and that is why the floor backend earns
  its CI minute. The conditional append's `SELECT * FROM ( VALUES … ) AS new_events` keeps its alias even
  though 16 does not need one — PostgreSQL only made it optional for FROM-clause subqueries in 16, and
  without it every DCB consistency check fails on 15 and older with `VALUES in FROM must have an alias`.
  An older server is **warned about, not rejected**: a hard failure would turn a library upgrade into an
  outage, and the warning names the version
- **Every index exists for a statement the store issues, and `checkDatabase()` requires exactly those.**
  The stream indexes — `idx_events_stream_position`, `idx_events_stream_type_position`, the two GIN
  indexes — all lead with `(stream_context, stream_purpose)` and serve everything scoped to a stream.
  Two B-trees on the `(event_tx, event_position)` order serve the reads that do not bind both stream
  columns, which the stream indexes offer neither a start condition nor an order, so that without
  them a page is a scan feeding a top-N sort whatever its `LIMIT`:
  - **`idx_events_global_order`**, the global order, for a read that binds no stream column: a
    wildcard stream (`EventStreamId.anyContext()`) paged by a store-wide projection or an export,
    `head()` of the whole store, an unscoped `EventStoreImporter` run. Measured at 300.000 events:
    ~7.500 buffers and 120–220 ms per page without it, ~20 buffers and under 1 ms walking it; the
    store-wide head the same.
  - **`idx_events_context_order`**, the same order within a context, for a read that binds
    the context and leaves the purpose open — a whole-context replay or export over a per-entity
    layout, where every entity is its own purpose.
  - Both are cheap to maintain: their trailing columns only ever grow, so every insert lands on the
    rightmost leaf of its context, or of the table.
  - **Each is partial on an admission predicate, and that is the whole of how a narrower read is kept
    out of a wider order index.** `idx_events_global_order` is `WHERE event_position > 0` and
    `idx_events_context_order` is `WHERE event_tx > '0'::xid8` — tautologies (`event_position` is a
    `bigserial` the store never writes itself, `event_tx` comes from `pg_current_xact_id()`, which
    never returns 0), so each covers every row and is the index it would be without its predicate.
    What the predicate decides is who may *enter* it: PostgreSQL admits a partial index only to a
    statement whose own predicates imply the index's, and a tautology over a column with no `CHECK`
    constraint is one the planner cannot prove for itself. `addStreamScope` spells each one out for
    exactly the scope whose columns that index leads with — the global one for a read that binds no
    stream column, the context one for a read that binds the context and no purpose, neither for a
    read that binds both — so a fully scoped read is admitted to `idx_events_stream_position` and to
    nothing wider.
  - **What that is worth.** A wider order index can serve a narrower read's `ORDER BY`: walk it in
    order and filter on the stream columns it does not lead with. The planner takes that whenever the
    stream is a large share of the table, because the wider index is smaller and it prices the filter
    as though the stream's events were spread evenly through the order. They are not — a stream quiet
    while its neighbours wrote sits behind everything written since, so the walk covers all of it one
    row at a time and grows with everything they write, correct and unlogged. Measured on a
    500.000-event table whose quiet stream sits 300.000 events back: `head()` of that stream 24 ms
    against 0.08 ms, the same for the head of a context; the backwards tag read a decider takes its
    boundary with 113 ms (captured in the `crowded-store` benchmark) against 0.05 ms; and worst, the
    DCB check of a conditional append 56 ms against 0.02 ms, because the probe is server-prepared and
    the cached generic plan *is* that walk — so the first five appends run a custom plan off the tag
    index and every one after them the global walk. Two benchmark profiles capture the plan half of
    that against their own corpora: `crowded-store` has the 113 ms → 0.052 ms backwards tag read, and
    `dcb-boundary-staleness` has the check's own plan moving from the global or context index, with a
    stream column left as a `Filter`, to `idx_events_stream_position` with both in the `Index Cond`.
    Neither moves a measured median, for the reason the benchmark module's file gives: on those
    corpora the wrong plan happened to be free.
  - **The alternative — expression-keyed order indexes — loses, and was measured.** Key each order
    index on its own no-op spelling of the position (`event_position`, `event_position * 1`,
    `event_position + 0`) and have each statement write its `ORDER BY` and its boundaries in the
    spelling of its scope, so that the statement picks the index and the cost estimate cannot. It
    fixes all four reads above and regresses the stream-scoped cursor walk `Projector` pages with: the
    wider index still supplies `event_tx` as a presorted prefix, so the cached generic plan takes it
    with an `Incremental Sort` and demotes the cursor from an index start condition to a `Filter` —
    5.8 ms against 0.15 ms at 500.000 rows, and −18%/−22% on `query-cursor-walk` in the `read-shapes`
    and `crowded-store` profiles. It happens exactly when the table has essentially one distinct
    `stream_purpose`, which is the layout the whole problem is about, and it arrives via the global
    index if only that one is keyed on an expression. An admission predicate removes the index from
    the choice altogether rather than making it look dearer, so a scoped read gets the plan it would
    have had if the wider index did not exist — and because that is a property of the statement text,
    it holds for the cached generic plan as much as for one planned from bound values, which no
    cost-based fix does. Two further dead ends: extended statistics on `(stream_context,
    stream_purpose)` correct the row estimate (35.713 → 59.803 against 60.000 actual) and change no
    plan, since what is misestimated is *where* a stream's events sit in the order, which no statistic
    describes; and adding the stream columns to the `ORDER BY` changes nothing, because PostgreSQL
    drops a sort key the query binds to a constant.
  - `PostgresGlobalOrderIndexTest` pins that the wider reads still reach these indexes (a plain
    `Index Scan`, no `Sort`, the cursor in the `Index Cond`; the heads an `Index Scan Backward`), on a
    corpus where the context under test is a minority of the table so that a scan-and-sort plan would
    be unmistakably worse than the walk, and pins the migration: a database missing a replacement, carrying one without its predicate, or still
    carrying a superseded `idx_events_tx_position` / `idx_events_context_tx_position` is reported by
    `VALIDATE` with the migration in the message and repaired by `ENSURE` — see "Migrating a database
    created before the order indexes carried their admission predicates" in the README.
    `PostgresOrderIndexAdmissionTest` pins the other half on 16, 17 and 18: the head, a cursor page,
    the backwards tag read and the DCB check of one quiet stream, and the head of one quiet context,
    are each served by their own index and never by a wider one, under a custom plan and a forced
    generic one alike. Its corpus is the repro and every part of it is load-bearing — one stream per
    context so the stream is a large share of the table, the stream written first and then quiet, and
    the busy contexts interleaved rather than written one at a time, so `stream_context` does not
    correlate with the heap. Change any of the three and the scenarios pass whether or not the
    mechanism is there.
- **`ENSURE` brings functions and triggers up to date, and drops the two order indexes the admission
  predicates replaced; tables, columns and every other index are only ever created** — which includes
  adding a missing nullable column to an existing table, as it does for the bookmarks' read position —
  with one relaxation: the bookmarks' `event_id` loses its `NOT NULL` and gains
  `ck_bookmarks_handled_or_read_position`, which needs no data change.
  The functions are `CREATE OR REPLACE`d and each trigger is compared against the shape this release wants
  (`tgtype` plus target function, in a `DO $$` block) and recreated only when it differs — so wrong timing,
  wrong orientation or a trigger pointing at the wrong function self-heal, while the ordinary startup, where
  the trigger is already correct, is a catalog read that takes no lock on the events table. `CREATE OR
  REPLACE TRIGGER` would be simpler but is PG14+ *and* rewrites unconditionally, taking `ACCESS EXCLUSIVE`
  on every start of every instance. `drop-schema.sql` drops the two functions as well as the tables, which
  is what makes `RECREATE` mean what it says: the triggers go with the tables via `CASCADE`, the functions
  do not, so dropping the tables alone would leave a stale body to survive the "drop and recreate from
  scratch" mode, with the freshly created trigger wired straight back to it — a store reporting a validated
  schema with its notifications dead
- **Schema scripts run as one transaction under a per-prefix advisory lock** (`executeSqlScripts`, keyed on
  a SHA-256 of the prefix and a scope no stream can produce, sharing `advisoryLockKey` with the append lock).
  `CREATE TABLE / INDEX / EXTENSION IF NOT EXISTS` is not atomic against a concurrent creator, so without
  the lock several instances starting together on a database without the schema race on the system catalogs
  (measured: 64 of 80 fail to start, on PG17 and PG18 alike). One transaction across *all* scripts also
  makes `RECREATE`'s drop-then-ensure indivisible, so a second instance cannot drop what the first has just
  recreated
- **The table prefix is folded to lowercase, and may not start with a digit.** The prefix is an
  *unquoted* identifier everywhere it names an object — the DDL, every statement the store issues,
  the monitors' `LISTEN` — and PostgreSQL folds those to lowercase. It is a *string* everywhere
  else: the `table_name` schema validation binds, the `relname` the trigger-shape guard compares,
  the constraint name a unique violation is matched against, the channel the trigger's
  `pg_notify` literal names, and the advisory-lock key. Left as given, a prefix of `Tenant_`
  creates `tenant_events` and then fails `ENSURE` looking for `Tenant_events`; under `NONE` it
  starts, the monitors listen on `tenant_event_appended`, the trigger notifies
  `Tenant_event_appended`, the channel is reported up and nothing ever arrives — the silent
  failure the fail-fast startup exists to prevent. So `validatePrefix` folds it (`Locale.ROOT`,
  over the ASCII the pattern admits) and the builder passes the folded prefix to the key store as
  well, which makes the prefix the name the catalog holds in every use at once. The alternative —
  rejecting uppercase, as `Tag` rejects what it cannot store — loses because the folded name is
  the one PostgreSQL has already given such a store: its tables exist as `tenant_*` with its
  events in them, and a rejection would refuse to start it on upgrade where folding starts it with
  its notifications working. A leading digit is rejected instead, since `1tenant_events` is not an
  identifier the server parses unquoted at all (every statement fails with "trailing junk after
  numeric literal", naming nothing about the prefix). `PostgresEventStorageImplTest` pins the
  rules; `PostgresPrefixCaseTest` pins per version that a mixed-case prefix validates under
  `ENSURE`, delivers notifications, and is the same store as its lowercase spelling
- **What is still missing: a version marker, and validation of an object's shape.** `checkDatabase()` checks
  that named tables, columns (type + nullability), functions and indexes *exist*, and that each trigger
  exists with the expected `action_orientation`; it does not check
  an index's method, columns or uniqueness, a column default, or a function body. So an index rebuilt as the
  wrong kind, or the idempotency index silently made non-unique, passes validation — and a `VALIDATE`/`NONE`
  deployment, where a DBA applies DDL, never gets the function repair either. A change needing `ALTER TABLE`
  still has to be applied by hand (see the manual migrations below). `PostgresSchemaDriftTest` pins down both
  halves per backend: what `ENSURE` repairs, and what it does not. See
  `sliceworkz-eventstore-infra-postgres/SCHEMA-MIGRATION.md` for the measurements and the recommended
  version-table design
- **Append notifications are emitted once per stream per statement, not once per row.** The trigger on
  `<prefix>events` is `AFTER INSERT ... REFERENCING NEW TABLE AS inserted FOR EACH STATEMENT`, and the
  function emits one `pg_notify` per distinct `(stream_context, stream_purpose)` in the transition table,
  carrying that stream's maximum over the total `(event_tx, event_position)` order. The alternative — a
  `FOR EACH ROW` trigger — queues one notification per row, 1000 for a 1000-event append and 5000 for an
  import chunk, all but one per stream discarded by `OptimizingAppendListenerDecorator` after being built
  as JSON, written to the cluster-wide async queue, sent over the wire, parsed by Jackson and fanned out to
  every listener. Measured against it on the PG16 floor, a 100k-row insert: the notification count falls
  from 100.000 to exactly 1, and trigger time roughly halves — 1230ms to 460ms on one run, 808ms to 369ms
  on another (the absolute numbers move a lot between runs; the ratio is the stable part). The remaining
  cost is the transition table, which is materialised as a tuplestore and then sorted, so this is not free
  — just far cheaper than a plpgsql invocation and a queued notification per row. It also matches the
  in-memory backends, which notify once per stream per append. Things to keep in mind when touching this:
  - **The aggregation is `DISTINCT ON (stream_context, stream_purpose) ... ORDER BY event_tx DESC,
    event_position DESC`, not `max(event_position)`.** The two orders genuinely disagree (see the
    `(tx, position)` note above), and `DISTINCT ON` returns the whole winning row, so `event_id` belongs
    to the reference being reported instead of being aggregated independently of it. A notification naming
    a reference the reader has already passed is dropped by the optimizing decorator, so getting this
    wrong strands subscriptions silently rather than loudly.
  - **One notification per *distinct stream*, never a single collapsed "something happened".**
    `AppendsToEventStoreNotification.isRelevantFor` matches through `EventStreamId.covers`, so the
    notification has to name a concrete stream or no concrete subscriber covers it.
  - `eventTx` is rendered as a JSON *string* by `jsonb_build_object`; the Java side parses it as one.
  - **The trigger's expected `tgtype` is 4** (`INSERT` with the `ROW` bit clear); a row-level trigger's is
    5, so a database still carrying one fails the shape compare and is repaired by `ENSURE`.
    `tgnewtable = 'inserted'` is compared too: the function reads the transition table, so a
    statement-level trigger declared without `REFERENCING` would fail at runtime rather than at startup.
  - The bookmark trigger is deliberately `FOR EACH ROW`: `bookmark()` is a single-row upsert, so per-row
    and per-statement are the same count there.
  - `EventAppendNotificationGranularityTest` in the TCK pins the granularity and the reference down for
    every backend.
- **`checkTrigger` validates `action_orientation`, not just the trigger's name.** A `VALIDATE`/`NONE`
  deployment never gets the `ENSURE` repair, so without this an un-migrated database would start and
  misbehave. The failure it prevents is not loud: a statement-level trigger bound to a stale row-level
  function body does *not* raise in PostgreSQL — `NEW` is unassigned, so it emits a notification with
  every field null, which becomes a wildcard stream with a zero reference that no concrete
  subscriber's id covers. Live updates would stop with nothing thrown and nothing logged.
- **The async notification queue is not a binding constraint, even per row.** Measured on PG16, 100.000
  pending notifications occupy 0.217% of it, so it holds ~46 million and a single transaction would need
  that many events to hit `NOTIFY queue is full` (SQLSTATE 53200) — far past where the in-memory
  `List<EventToImport>` would OOM first. `EventStoreImporter` also commits one transaction per `batchSize`
  (default 1000), so a million-event migration is a thousand commits, not one. The queue is cluster-wide
  and only recycled once every listener has consumed, so a stalled listener does make usage accumulate
  monotonically across transactions — but from a base low enough that per-row notification would be a
  throughput and latency problem, not a correctness-of-operation one.
- **The monitors survive whatever arrives on their channels.** `NewEventsAppendedMonitor` and
  `BookmarkPlacedMonitor` each turn a payload into a notification in a `parse(String)` step that
  catches `RuntimeException` around the parse *and* the conversion — `toNotification()` builds an
  `EventReference`, which throws `IllegalArgumentException` on a null id or a non-positive position, and
  the channel is open to any session in the database and to the trigger of any other release. A bad
  payload is logged at ERROR with the payload (it carries stream, position, tx and id, never event data)
  and dropped. The fan-out to listeners (`notifyEach`) contains `Throwable`, since a test double's
  `AssertionError` or a projection's `StackOverflowError` is not the monitor's to die of. The outer loop
  catches `RuntimeException` alongside `SQLException` and backs off the same way, and the `listening`
  flag is cleared in a `finally`, so the channel cannot stay reported up over a monitor that has
  exited by any path. `PostgresNotificationMonitorTest` drives `parse` and `deliver` directly, without a database;
  `PostgresNotificationStartupTest.testWhatArrivesOnTheChannelCannotKillAMonitor` does it on a live
  store through `pg_notify`.
- **A monitor notices a socket that dies without saying so.** A monitor waits for notifications with
  pgjdbc's timed `getNotifications`, which is a socket read under `SO_TIMEOUT` and nothing else — the
  driver sends no statement while it waits — so on a quiet channel the connection carries no traffic
  at all, and a peer that vanished without a FIN or RST (a NAT or firewall that dropped its state, a
  partition, a crashed host) is indistinguishable from a quiet channel: every poll slice returns
  empty-handed, forever, with the channel reported up over a connection nothing can arrive on.
  Two things close that gap. Every monitoring connection gets a JDBC network timeout of
  `NOTIFICATION_PROBE_TIMEOUT` (5s), so no statement a monitor sends — the `LISTEN`, the barrier read —
  can wait forever on a dead socket (the notification wait is unaffected: the driver puts its own
  slice on the socket for that read and restores this one after). And a monitor whose connection has
  been silent for `notificationProbeInterval` (default `DEFAULT_NOTIFICATION_PROBE_INTERVAL`, 30s)
  sends one round trip — `Connection.isValid`, bounded by the same 5s — and treats no answer as the
  lost connection it is: gauge to 0, WARN, backoff, a fresh connection. Anything the server sends
  resets the interval, so a busy channel is never probed, and a probe never runs while a notification
  is parked (the barrier read is already a round trip per slice). `tcpKeepAlive=true` on the driver
  detects the same condition and is complementary, not an alternative: it fires after the operating
  system's keepalive time, two hours by default on Linux, which pgjdbc offers no way to shorten.
  `PostgresMonitorLivenessTest` black-holes the monitoring connections through a TCP proxy that
  swallows bytes without closing either side — the half-open connection itself, not a stand-in —
  and checks the monitors drop it and announce a later append; and that a live channel probed far
  more often than anyone would configure loses nothing.
- `stream_purpose` defaults to `'default'` in the DDL, matching `EventStreamId.DEFAULT_PURPOSE` — a public
  constant, so an interop layer can bind the same value the library does rather than copy the literal out
  of this file. A database created by an older release may carry `''` as that default; operators doing raw
  SQL inserts against one should run `ALTER TABLE <prefix>events ALTER COLUMN stream_purpose SET DEFAULT
  'default';` — no data migration is needed, since every event written through the library binds the purpose
  explicitly
- **The payload is one `event_data` column.** A database created by an older release also carries a
  nullable `event_erasable_data` column, which nothing reads or writes and `checkDatabase()` does not
  validate; it may stay, or go with `ALTER TABLE <prefix>events DROP COLUMN event_erasable_data;` — no
  data migration is needed, since no release ever wrote to it
- **A bookmark row holds the event id and nothing else about the event.** `<prefix>bookmarks` is
  `(reader, event_id, updated_at, updated_tags)` under `fk_bookmarks_event_id`; `bookmarkSql` joins the
  events row on the unique `event_id` index, so `getBookmark`/`getBookmarks` answer the store's own
  `(event_tx, event_position)` for the event, and `notify_bookmark_placed` looks the same two columns up
  for its payload. One probe per bookmark read, deliberately outside the `pg_snapshot_xmin` barrier — a
  reader is entitled to its own position whatever else is in flight. What it buys: a bookmark cannot
  carry a cursor that disagrees with the event it names (the foreign key checked only the id, so the two
  ordering columns it used to carry were a copy nothing validated), and a bookmarks table copied from
  another store by id — after an import, which preserves ids and reassigns both ordering columns —
  is valid as it stands. A database created while the columns existed carries them `NOT NULL`, which
  nothing binds any more; `ENSURE` never drops a column, so `checkBookmarksTable` reports them under
  `VALIDATE` and `ENSURE` with the migration (`BOOKMARKS_ID_ONLY_MIGRATION`: `ALTER TABLE
  <prefix>bookmarks DROP COLUMN event_position, DROP COLUMN event_tx;`), and under `NONE` the placement
  recognises the not-null violation (SQLSTATE 23502 — the one way this insert can raise it) and names
  the same migration. `PostgresSchemaDriftTest.testUnmigratedBookmarksTableIsReportedWithItsMigration`
  pins all three paths; the TCK's `BookmarksTest` pins the resolution and the notification payload
- **A bookmark row holds a second event id, `read_up_to_event_id`: the read position.** Nullable, under
  its own non-cascading `fk_bookmarks_read_up_to_event_id`, indexed like `event_id`; `bookmarkSql` LEFT
  JOINs the events table a second time for it, and `notify_bookmark_placed` looks it up for the
  `readUpTo*` fields of its payload (null when absent — and absent altogether from an older function's
  payload, which `BookmarkPlacedPostgresNotification` reads as none). It is the one column `ENSURE` adds
  to an existing table (`ALTER TABLE ... ADD COLUMN IF NOT EXISTS`, the foreign key added by name when
  missing), since it is additive and nullable; `checkBookmarksTable` reports it missing under `VALIDATE`
  with `BOOKMARKS_READ_UP_TO_MIGRATION`, and under `NONE` a bookmark read or write recognises SQLSTATE
  42703 and names the same migration. A read-position foreign key violation is told apart from the
  reference's by the constraint name. `PostgresSchemaDriftTest.testBookmarksTableWithoutAReadPositionIsMigrated`
  pins the three modes
- **`event_id` is nullable: a reader that has read without handling anything records its read position
  alone** (`bookmarkReadPosition`). `fk_bookmarks_event_id` stays — MATCH SIMPLE, so a `NULL` is not
  checked — and `ck_bookmarks_handled_or_read_position` (`CHECK (event_id IS NOT NULL OR
  read_up_to_event_id IS NOT NULL)`) refuses a row naming neither; `event_id` is the one handled-event
  column, so "all set or all null" holds by construction. One upsert serves both placements: a
  read-position-only one binds a `NULL` `event_id` and the conflict branch keeps the row's own with
  `COALESCE(EXCLUDED.event_id, b.event_id)`, so it never clears a handled event, even one a concurrent
  placement just wrote; the trigger then notifies with the kept one. `bookmarkSql` LEFT JOINs the handled
  event as well as the read position (an inner join would drop the row and the reader with it), and the
  trigger looks the handled event up only when there is one — its `event*` payload fields are null
  otherwise, and `BookmarkPlacedPostgresNotification` (`eventPosition`/`eventTx` boxed, `eventTx` a JSON
  string parsed unsigned) reads that as an empty `bookmark()`. `ENSURE` relaxes an existing table — `DROP
  NOT NULL` inside a `DO` block guarded on `information_schema.columns.is_nullable`, since `ALTER TABLE`
  takes an ACCESS EXCLUSIVE lock even with nothing to change, and the check added by name when absent;
  `checkBookmarksTable` reports an unrelaxed table under `VALIDATE` with
  `BOOKMARKS_READ_POSITION_ONLY_MIGRATION`, and under `NONE` the placement recognises the not-null
  violation on column `event_id` (the server's structured column field, never the message) and names the
  same migration, while one on the legacy ordering columns still names `BOOKMARKS_ID_ONLY_MIGRATION`.
  `PostgresSchemaDriftTest.testBookmarksTableRequiringAHandledEventIsRelaxed` pins the three modes and the
  constraints straight at the table
- **Idempotency keys are scoped per event stream (context + purpose), not per storage/table.** Uniqueness is enforced by the partial unique index `idx_events_stream_idempotency` on `(stream_context, stream_purpose, idempotency_key) WHERE idempotency_key IS NOT NULL` (schema validation requires it), so the same key used on two unrelated streams does not collide and dedup behaviour does not depend on how storage instances / prefixes are wired at runtime. The `idempotency_key` is persisted and surfaced on `StoredEvent` when reading (it is not exposed on the public `Event` record). A duplicate append is silently ignored (returns an empty result). A database created by an older release may still carry a table-wide `UNIQUE` on `idempotency_key`; migrate it with: `ALTER TABLE <prefix>events DROP CONSTRAINT <prefix>events_idempotency_key_key; CREATE UNIQUE INDEX <prefix>idx_events_stream_idempotency ON <prefix>events (stream_context, stream_purpose, idempotency_key) WHERE idempotency_key IS NOT NULL;` — no data migration is needed
  - **The duplicate is recognised by the index the server names, never by the message text.** Both the
    append and the import path go through `isIdempotencyKeyViolation`, which pairs SQLSTATE 23505 with
    `PSQLException.getServerErrorMessage().getConstraint()` — populated with the *index* name for a bare
    `CREATE UNIQUE INDEX`, and compared case-insensitively against `<prefix>idx_events_stream_idempotency`
    because PostgreSQL folds the unquoted identifier in the DDL. Two things make the message text unusable
    here, and only one of them is obvious. The subtle one is the table prefix: it is caller-supplied and
    validated only as `[a-zA-Z_][a-zA-Z0-9_]*_` (and folded to lowercase), so a prefix containing the word "idempotency" puts that word into
    `<prefix>events_pkey` and `<prefix>events_event_id_key` as well, and a substring match then swallows
    *every* unique violation the table can raise — reporting a successful de-duplication for an append that
    wrote nothing. (The other, message translation under a non-English `lc_messages`, turns out **not** to
    bite: an index name is an identifier, so it appears verbatim in the French and Japanese messages too.
    Verified, not assumed.) `EventStreamIdempotencyTest` builds its store with exactly such a prefix and
    pins a generated `event_id` with a `BEFORE INSERT` trigger, so the misrouting fails the build rather
    than passing silently
  - **A batch is one statement, so a duplicate key in it rejects the whole batch, and the server names
    only the first violating row.** Whether that is a retry (every key of the batch stored, swallowed
    whole) or a conflict (some stored, `IdempotencyKeyConflictException`, nothing stored) is decided
    by `deduplicatedOrConflicting`: one `idempotency_key = ANY(?)` lookup on the stream, on the same
    connection after the rollback, answered from the idempotency index; a batch carrying a single key
    skips it. No key present at all means the writer that held it rolled back, reported as a transient
    `EventStorageException`. What the server cannot tell apart either is a key repeated *within* the
    batch: the second row violates the same index, and `append` would read the first ever attempt at
    that batch as a retry. `rejectRepeatedIdempotencyKeys` refuses such a batch with
    `IllegalArgumentException` before the insert. `AppendIdempotencyTest` pins all three
  - **Identifier length is a coupling to keep in mind.** PostgreSQL truncates identifiers at 63 bytes, which
    would break an exact-name comparison; `MAX_PREFIX_LENGTH` (32) keeps the longest generated index name at
    61 characters, so it cannot happen. Raising that cap needs this comparison revisited — and, more
    urgently, would let two of the schema's index names truncate to the same string, at which point
    `CREATE UNIQUE INDEX IF NOT EXISTS` silently does nothing and idempotency uniqueness stops existing
- **Importing needs no DDL of its own**: `event_id` is a plain `UUID NOT NULL UNIQUE` and `event_timestamp` is nullable with a `CURRENT_TIMESTAMP` default, so both can be supplied explicitly. `importEvents` binds them per row, chunks statements at 5000 rows (8 params/row against the 65535-parameter wire ceiling) inside a single transaction, and matches `RETURNING` rows **by event_id** rather than by row order — with `ON CONFLICT` the returned rows are a subset of the input, so position in the result set means nothing. Conflicts are routed by constraint name from `PSQLException.getServerErrorMessage().getConstraint()`, not by matching message text
- **Imported event ids must be UUIDs** (the `::uuid` cast); `importEvents` validates this up front to give a clear error rather than an opaque cast failure
- **`timestamptz` keeps microseconds and rounds anything finer**, so a nanosecond-precision timestamp (as an in-memory store produces) lands up to half a microsecond away from where it started. This is the only lossy part of an inmem → Postgres → inmem round trip; `EventImportRoundTripTest` pins it down
- **A `db.properties` section is present as soon as one key belongs to it**, a HikariCP property
  (`db.pooled.url`) as much as a driver property (`db.pooled.datasource.sslmode`); a present section
  without a `url` (or `dataSourceClassName`) is an `EventStorageException` naming it. The alternative —
  counting only `datasource.` keys — loses because it reads the ordinary section, `url`/`username`/
  `password`, as absent: `build()` fails for `pooled`, and a `nonpooled` one is dropped without a word,
  putting the monitors on the pooled connections. For the unnamed `db.*` section a key with a further dot belongs to a named section and is
  left alone. `HikariConfigurationUtilTest` and
  `PostgresLifecycleTest.testTheMonitorsRunOnTheNonpooledSectionOfTheFile` pin it; the container's
  `db.properties` holds HikariCP keys only, so every builder test reads such a section
- **A `db.properties` *value* never reaches an error message or a log line — only the key does.** Every
  non-`datasource.` key goes through `HikariConfigurationUtil.setHikariProperty`, and
  `db.<name>.password` is one of them, so a value interpolated into a message is a database password in
  every log, stack trace and error reporter downstream. The failure message names the property and the
  type the setter expected (`Error setting property 'maximumPoolSize' (expected int)`) and stops there;
  the detail is left to the cause, which for the realistic throwers — a numeric property fed a
  non-numeric value, a Hikari setter rejecting one — concerns a property that is never a secret. An
  empty property name (a stray `db.pooled.=x` line) is rejected with that explanation rather than
  reaching `charAt(0)`. `HikariConfigurationUtilTest` asserts the value is absent from the whole
  exception chain, not just its top frame
- **Finding `db.properties`.** Without a `DataSource`, the builder takes `.configuration(Properties | Path)`
  first, and otherwise `DataSourceFactory.loadProperties()` reads the **first** of: the system property
  `eventstore.db.config`, the environment variable `EVENTSTORE_DB_CONFIG`, `./db.properties` in the
  working directory, `db.properties` at the root of the classpath. An explicitly configured path that
  does not exist fails rather than falling through, and when nothing is found `build()` throws
  `EventStorageException` naming every location tried. The order follows the convention frameworks
  have settled on — an external file overrides a packaged one — so a jar can carry a default and a
  deployment can replace it without rebuilding. The alternative — walking up from the working directory
  into parent directories — loses because a library reading credentials from wherever the process was
  started is not something anyone expects: it lets a store pick up another project's file two directories
  up, or `/db.properties` in a container started from `/app`, with only an INFO line to say so. What that
  walk would buy, a repo-root file found from a module directory, is a build concern: point
  `-Deventstore.db.config` at it, or run from the directory that holds it. Several stores in one process
  are configured per builder through `.configuration(...)`; two stores in one database under different
  prefixes share one pool through `.dataSource(...)`. `DataSourceFactoryTest` pins the order, the
  no-fall-through on a configured path, and the failure naming every location
