--
-- Sliceworkz Eventstore - a Java/Postgres DCB Eventstore implementation
-- Copyright © 2025-2026 Sliceworkz / XTi (info@sliceworkz.org)
--
-- This program is free software: you can redistribute it and/or modify
-- it under the terms of the GNU Lesser General Public License as published by
-- the Free Software Foundation, either version 3 of the License, or
-- (at your option) any later version.
--
-- This program is distributed in the hope that it will be useful,
-- but WITHOUT ANY WARRANTY; without even the implied warranty of
-- MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
-- GNU Lesser General Public License for more details.
--
-- You should have received a copy of the GNU Lesser General Public License
-- along with this program.  If not, see <http://www.gnu.org/licenses/>.
--

----
---- __NOTICE__
----
---- Eventstore database schema DDL
----
----
---- "PREFIX" can be removed or replaced to allow multiple eventstores next to each other in one database schema
----



---- EVENTS

CREATE TABLE IF NOT EXISTS PREFIX_events (
      -- Primary key and positioning
      event_position BIGSERIAL PRIMARY KEY,

      -- XID8 transaction id
      event_tx xid8 DEFAULT pg_current_xact_id()::xid8 NOT NULL,

      -- Event identification
      event_id UUID NOT NULL UNIQUE,

      -- Idempotency key (uniqueness is scoped per stream via idx_events_stream_idempotency below,
      -- not globally, so the same key on different streams does not collide)
      idempotency_key TEXT,

      -- Stream identification
      stream_context TEXT NOT NULL,
      stream_purpose TEXT NOT NULL DEFAULT 'default',

      -- Event metadata
      event_type TEXT NOT NULL,

      -- Transaction information
      event_timestamp TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,

      -- Event payload
      event_data JSONB NOT NULL,

      -- Tags as string array
      event_tags TEXT[] DEFAULT '{}'

  ) WITH (FILLFACTOR = 100);


	-- The global read order, for a read that binds no stream column: a wildcard stream
	-- (EventStreamId.anyContext()), the head of the whole store, an unscoped import or export, the
	-- restored-history probe at startup. Every ORDER BY the store issues is (event_tx, event_position),
	-- and the stream indexes below all lead with (stream_context, stream_purpose): unbound, they offer
	-- such a read neither a start condition nor an order, and a page costs a scan of the table plus a
	-- top-N sort, whatever its LIMIT. Walked forward from a cursor for a store-wide projection,
	-- backward for head(). Cheap to maintain: event_tx and event_position only ever grow, so every
	-- insert lands on the rightmost leaf.
	--
	-- WHERE event_position > 0 is a tautology -- event_position is a bigserial and the store never
	-- writes one itself, so the sequence's first value, 1, is the lowest there is -- and it therefore
	-- indexes every row: this is the same index it would be without it. What it changes is who may
	-- *enter* it. PostgreSQL admits a partial index only to a statement whose own predicates imply the
	-- index predicate, and a tautology over a column carrying no CHECK constraint is one the planner
	-- cannot prove for itself, so only a statement that spells the same predicate out is admitted --
	-- which PostgresEventStorageImpl does for exactly the reads whose scope binds no stream column.
	--
	-- Without that, a read of one stream or one context may walk this index and filter on the stream
	-- columns it does not lead with: it is the smaller index and it supplies the same order, and the
	-- planner prices the filter as though the stream's events were spread evenly through the order.
	-- They are not -- a stream that has been quiet while other streams wrote sits behind everything
	-- written since, so the walk covers all of it one row at a time. Measured on a 500.000-event table
	-- whose quiet stream sits 300.000 events back: head() of that stream 24ms against 0.08ms off its
	-- own index, and the DCB check of a conditional append 56ms against 0.02ms -- the check worst of
	-- all, because it is server-prepared and the cached generic plan is that walk. Every answer stays
	-- correct and nothing is logged.
	--
	-- The alternative -- keying each order index on its own no-op expression of the position, so that
	-- the statement picks the index and the cost estimate cannot -- fixes those reads and loses a
	-- stream-scoped cursor walk: the wider index still supplies event_tx as a presorted prefix, so the
	-- cached plan takes it with an Incremental Sort and demotes the cursor from an index start
	-- condition to a filter (5.8ms against 0.15ms at 500.000 rows). An admission predicate removes the
	-- index from the choice altogether rather than making it look dearer, so a scoped read gets the
	-- plan it would have had if this index did not exist.
	CREATE INDEX IF NOT EXISTS PREFIX_idx_events_global_order ON PREFIX_events (
	    event_tx,
	    event_position
	) WHERE event_position > 0;

	-- The same order within one context, for a read that binds the context and leaves the purpose
	-- open -- EventStreamId.forContext("x") over a per-entity layout, where every entity is its own
	-- purpose and reading the context is a cross-entity read. Such a read can enter neither the stream
	-- indexes (purpose is their second column) nor the global index above, which its admission
	-- predicate closes to it -- and which would in any case walk every other context's events only to
	-- filter them out. Entered at the context, walked from the cursor: a whole-context replay, a
	-- Projector over a context, a per-context export.
	--
	-- Its admission predicate is a tautology of its own, on the other order column: event_tx comes
	-- from pg_current_xact_id(), which never returns 0 (InvalidTransactionId), and the store never
	-- writes the column itself. It has to be a *different* tautology from the global index's -- a
	-- context read carrying that one would admit the global index too, and be back where it started.
	-- Neither implies the other, because they are about different columns.
	CREATE INDEX IF NOT EXISTS PREFIX_idx_events_context_order ON PREFIX_events (
	    stream_context,
	    event_tx,
	    event_position
	) WHERE event_tx > '0'::xid8;

	-- The two order indexes as v0.11 created them, indexing every row unconditionally. Left in place
	-- they are exactly what a stream or context read walks instead of its own index -- the thing the
	-- predicates above exist to prevent -- so ENSURE drops them rather than leaving them beside their
	-- replacements. A VALIDATE or NONE deployment drops them by hand; checkDatabase() reports one that
	-- is still there, as it reports a replacement that is missing.
	DROP INDEX IF EXISTS PREFIX_idx_events_tx_position;
	DROP INDEX IF EXISTS PREFIX_idx_events_context_tx_position;

	-- Allows efficient filtering on multiple dimensions
	-- Primary index for your most common query pattern
	-- B-tree handles equality (=) and IN clauses efficiently
	CREATE INDEX IF NOT EXISTS PREFIX_idx_events_stream_type_position ON PREFIX_events (
	    stream_context,
	    stream_purpose,
	    event_type,
	    event_tx,
	    event_position  -- for ordering
	);

	-- Separate GIN index ONLY for tag filtering
	CREATE INDEX IF NOT EXISTS PREFIX_idx_events_tags ON PREFIX_events USING GIN (event_tags);

	-- Combined stream + tags index: serves DCB reads that scope by stream AND filter by
	-- tags in a single index (the B-tree indexes above cannot cover the tag containment,
	-- and the tags-only GIN index above cannot cover the stream scope). Requires the
	-- btree_gin extension to index the scalar stream columns alongside the tag array.
	-- NB: GIN cannot serve ORDER BY event_position, so the B-tree indexes are kept for
	-- ordered stream replay; this index is additive, for stream-scoped tag lookups.
	--
	-- Guarded rather than a bare CREATE EXTENSION IF NOT EXISTS. Both reasons concern only the very
	-- first start against a database that does not have the extension yet -- afterwards this is a
	-- catalog read that issues no DDL at all -- but on that first start the whole script is one
	-- transaction, so a failure here rolls the entire schema back and the store does not come up.
	--
	-- Privileges. btree_gin is trusted (since PostgreSQL 13), so no superuser is needed -- but
	-- installing it requires CREATE on the *database*, which is a different privilege from CREATE on
	-- the schema. The ordinary locked-down setup (GRANT CREATE ON SCHEMA app TO app_role, nothing on
	-- the database) is therefore a role that creates every other object in this script and fails on
	-- this one statement, with a bare "permission denied to create extension" as the only clue. The
	-- pre-check is what makes the DBA-installs-it-once split work: an unprivileged role runs this
	-- script forever after without touching the extension. The handler makes the remaining case name
	-- its two remedies instead of leaving them to be deduced.
	--
	-- Concurrency. An extension is database-scoped, while the schema advisory lock the caller holds is
	-- keyed on the table prefix -- so two stores with *different* prefixes starting together are not
	-- serialized against each other here, and race on pg_extension_name_index exactly as the tables
	-- used to race on pg_type_typname_nsp_index before that lock existed. duplicate_object (the
	-- extension appeared between the check and the CREATE) and unique_violation (the raw catalog
	-- conflict) both mean the same harmless thing: someone else has just installed it. By the time
	-- either surfaces the winner has committed -- a conflicting catalog insert blocks until it does --
	-- so the opclasses the index below needs are visible to this transaction.
	DO $ext$ BEGIN
	  IF NOT EXISTS ( SELECT 1 FROM pg_extension WHERE extname = 'btree_gin' ) THEN
	    BEGIN
	      CREATE EXTENSION btree_gin;
	    EXCEPTION
	      WHEN duplicate_object OR unique_violation THEN
	        NULL;
	      WHEN insufficient_privilege THEN
	        RAISE EXCEPTION 'The eventstore requires the btree_gin extension, and this role may not create it'
	          USING ERRCODE = 'insufficient_privilege',
	                DETAIL  = 'btree_gin is a trusted extension, so no superuser is involved, but creating it '
	                          'requires CREATE on the current database -- a different privilege from CREATE on '
	                          'the schema. That is why this role can create every other object in the event '
	                          'store schema and not this one. It is needed for the combined stream+tags GIN '
	                          'index, which schema validation requires.',
	                HINT    = 'Either have a DBA run "CREATE EXTENSION btree_gin;" in this database once, after '
	                          'which this schema script needs no extra privilege at any later start, or grant '
	                          'the privilege with "GRANT CREATE ON DATABASE <database> TO <role>;".';
	    END;
	  END IF;
	END $ext$;
	CREATE INDEX IF NOT EXISTS PREFIX_idx_events_stream_tags ON PREFIX_events USING GIN (
	    stream_context,
	    stream_purpose,
	    event_tags
	);

	-- Keep stream position index for stream reads
	CREATE INDEX IF NOT EXISTS PREFIX_idx_events_stream_position ON PREFIX_events (
	    stream_context,
	    stream_purpose,
	    event_tx,
	    event_position
	);

	-- Idempotency: uniqueness of the idempotency key is scoped to the logical event stream
	-- (context + purpose), NOT the whole table, so the same key used on two unrelated streams
	-- does not collide and dedup behaviour does not depend on how storage instances / prefixes
	-- are wired at runtime. Partial (keyless events - the majority - are not indexed) and named
	-- so it can be validated and so its name surfaces in the unique-violation error.
	CREATE UNIQUE INDEX IF NOT EXISTS PREFIX_idx_events_stream_idempotency ON PREFIX_events (
	    stream_context,
	    stream_purpose,
	    idempotency_key
	) WHERE idempotency_key IS NOT NULL;


---- EVENT APPEND NOTIFICATIONS

-- One notification per (stream_context, stream_purpose) touched by the statement, NOT one per row.
--
-- A row-level trigger here made every write amplify: a 1000-event append queued 1000 notifications,
-- and an import chunk queued 5000, of which the consumer uses exactly one per stream --
-- OptimizingApendListenerDecorator collapses a burst to the newest reference before the delegate is
-- called, so the rest were built as JSON, written to the cluster-wide async queue, sent over the wire,
-- parsed by Jackson and fanned out to every listener only to lose a comparison. This also aligns the
-- Postgres backend with the in-memory ones, which have always notified once per stream per append.
--
-- The reference carried is the maximum over the total (event_tx, event_position) order -- the order
-- EventReference.happenedAfter defines and reads are sorted by -- and NOT the maximum position. The
-- two genuinely disagree: event_position is a bigserial and event_tx is assigned independently, so a
-- row can hold the highest position while another holds the higher transaction. DISTINCT ON returns
-- the whole winning row, so event_id always belongs to the reference being reported rather than being
-- aggregated separately from it. event_tx is compared as xid8 (numeric, unsigned) and rendered by
-- jsonb_build_object as a JSON string, exactly as the row-level version did, so the payload shape the
-- Java side parses is unchanged.
--
-- CREATE OR REPLACE, not a create-if-absent guard: a function body changed by a later release has
-- to reach databases that already have the old one. A guard that skips an existing function leaves
-- the old body in place forever and reports success -- and because drop-schema.sql only drops the
-- tables, not even RECREATE would replace it.
CREATE OR REPLACE FUNCTION PREFIX_notify_event_appended()
RETURNS trigger AS $fn$
DECLARE
    latest record;
BEGIN
    FOR latest IN
        SELECT DISTINCT ON (stream_context, stream_purpose)
               stream_context, stream_purpose, event_position, event_tx, event_id
        FROM inserted
        ORDER BY stream_context, stream_purpose, event_tx DESC, event_position DESC
    LOOP
        PERFORM pg_notify('PREFIX_event_appended',
            jsonb_build_object(
                'streamContext', latest.stream_context,
                'streamPurpose', latest.stream_purpose,
                'eventPosition', latest.event_position,
                'eventTx',       latest.event_tx,
                'eventId',       latest.event_id
            )::text
        );
    END LOOP;
    RETURN NULL;
END;
$fn$ LANGUAGE plpgsql;

-- Recreate the trigger only when it is absent or does not have the shape this release wants.
-- PostgreSQL 14 added CREATE OR REPLACE TRIGGER, but it rewrites unconditionally and so takes an
-- ACCESS EXCLUSIVE lock on the events table on every single startup of every instance. Comparing
-- first makes the common case -- the trigger is already correct -- a catalog read that locks nothing,
-- and it also repairs a trigger whose timing, orientation or target function has drifted. A database
-- carrying the old row-level trigger is repaired here, which is what migrates it to per-statement
-- notifications with no operator action.
DO $$ BEGIN
  -- tgtype is a bitmask: ROW = 1, BEFORE = 2, INSERT = 4, DELETE = 8, UPDATE = 16, TRUNCATE = 32.
  -- AFTER INSERT ... FOR EACH STATEMENT leaves the ROW bit clear, so it is INSERT alone = 4. (The
  -- row-level version this replaced was ROW | INSERT = 5, so an un-migrated trigger fails the compare
  -- and is recreated.) tgnewtable is checked too: the function reads the "inserted" transition table,
  -- so a statement-level trigger declared without REFERENCING would fail at runtime, not at startup.
  IF NOT EXISTS (
      SELECT 1
      FROM pg_trigger t
      JOIN pg_class c ON t.tgrelid = c.oid
      JOIN pg_namespace n ON c.relnamespace = n.oid
      WHERE n.nspname = current_schema()
        AND c.relname = 'PREFIX_events'
        AND t.tgname = 'table_insert_trigger'
        AND NOT t.tgisinternal
        AND t.tgtype = 4
        AND t.tgnewtable = 'inserted'
        AND t.tgfoid = 'PREFIX_notify_event_appended'::regproc
  ) THEN
    DROP TRIGGER IF EXISTS table_insert_trigger ON PREFIX_events;
    CREATE TRIGGER table_insert_trigger
        AFTER INSERT ON PREFIX_events
        REFERENCING NEW TABLE AS inserted
        FOR EACH STATEMENT
        EXECUTE FUNCTION PREFIX_notify_event_appended();
  END IF;
END $$;



---- BOOKMARKING

-- The foreign key rejects a bookmark naming an event this store never stored -- the realistic
-- mistake being a reference from a different store or prefix -- and the in-memory backend enforces
-- the same rule, so the write-side contract is identical on every backend (BookmarksTest in the TCK
-- pins it).
--
-- Deliberately NO "ON DELETE CASCADE". An absent bookmark means "replay from the beginning", which
-- for a dispatcher is duplicate publishing to an external system -- and an event deletion (retention
-- pruning, surgical removal of a poison event) reaches exactly the bookmarks of readers still
-- pointing into the deleted range: the lagging ones, silently, with no notification (the bookmark
-- trigger fires on INSERT/UPDATE only). So the default NO ACTION is the right policy -- deleting
-- events out from under an outstanding bookmark fails loudly, and whoever prunes decides explicitly
-- what to do with the reader. The constraint is load-bearing for reads as well as writes: a bookmark
-- resolves to its event on every read (below), so an event deleted from under a bookmark would leave
-- that reader with no position at all, which is the same "replay from the beginning".
--
-- A bookmark names a stored event by id and nothing else. The (event_tx, event_position) the cursor
-- comparisons order by are the store's own coordinates for that event, answered by a join on the
-- unique event_id index whenever the bookmark is read -- so a bookmark can never carry coordinates
-- that disagree with the event it names, and a bookmarks table copied between stores (an import,
-- which preserves ids and reassigns both ordering columns) is valid as it stands.
--
-- A bookmark holds a second position, read_up_to_event_id: the event up to which the reader has read
-- the stream, relevant to it or not. event_id is the last event the reader handled and where it resumes;
-- a reader whose query names a few event types never handles the others, so its lag is counted from the
-- read position instead. Nullable -- a bookmark placed without one falls back to event_id -- and held to
-- the same rules as event_id: its own non-cascading foreign key, and resolved to the event's coordinates
-- on every read.
--
-- event_id is nullable too: a reader whose query selects event types that have not occurred yet has read
-- the stream without handling anything, and records its read position alone ("read up to here, handled
-- nothing yet"), so its lag is not the whole stream. It still resumes from the beginning, since the read
-- position is never a resume point. The foreign key stays: it is MATCH SIMPLE (the default), so a NULL
-- event_id is simply not checked, and a present one still has to name a stored event.
-- ck_bookmarks_handled_or_read_position keeps a row from saying nothing: it names the handled event, the
-- read position, or both. (event_id is the one handled-event column -- the position and transaction are
-- the event's, answered by the join below -- so "all handled-event columns set or all null" holds by
-- construction.)
CREATE TABLE IF NOT EXISTS PREFIX_bookmarks (
      reader TEXT PRIMARY KEY,
      event_id UUID,
      updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
      updated_tags TEXT[] DEFAULT '{}',
      read_up_to_event_id UUID,
      CONSTRAINT fk_bookmarks_event_id
          FOREIGN KEY (event_id)
          REFERENCES PREFIX_events(event_id),
      CONSTRAINT fk_bookmarks_read_up_to_event_id
          FOREIGN KEY (read_up_to_event_id)
          REFERENCES PREFIX_events(event_id),
      CONSTRAINT ck_bookmarks_handled_or_read_position
          CHECK (event_id IS NOT NULL OR read_up_to_event_id IS NOT NULL)
  );

  CREATE INDEX IF NOT EXISTS PREFIX_idx_bookmarks_event_id ON PREFIX_bookmarks(event_id);

-- The one column ENSURE adds to an existing table. It is additive and nullable, so a table created
-- before it existed takes it with no data change, and every bookmark it already holds reads as "no read
-- position" until its reader next places one. The foreign key is added by name when it is missing,
-- exactly as in the CREATE TABLE above.
ALTER TABLE PREFIX_bookmarks ADD COLUMN IF NOT EXISTS read_up_to_event_id UUID;

DO $$ BEGIN
  IF NOT EXISTS (
      SELECT 1
      FROM information_schema.table_constraints
      WHERE table_schema = current_schema()
        AND table_name = 'PREFIX_bookmarks'
        AND constraint_name = 'fk_bookmarks_read_up_to_event_id'
        AND constraint_type = 'FOREIGN KEY'
  ) THEN
    ALTER TABLE PREFIX_bookmarks
        ADD CONSTRAINT fk_bookmarks_read_up_to_event_id
            FOREIGN KEY (read_up_to_event_id)
            REFERENCES PREFIX_events(event_id);
  END IF;
END $$;

  CREATE INDEX IF NOT EXISTS PREFIX_idx_bookmarks_read_up_to_event_id ON PREFIX_bookmarks(read_up_to_event_id);

-- A table created while every bookmark had to name a handled event carries event_id NOT NULL. Relaxing it
-- needs no data change: every row it holds names one, and so satisfies the check below. Guarded on the
-- column's nullability rather than issued on every start, since ALTER TABLE takes an ACCESS EXCLUSIVE lock
-- even when there is nothing to change. The foreign key is left as it is: MATCH SIMPLE does not check a
-- NULL event_id, and a present one is checked exactly as before.
DO $$ BEGIN
  IF EXISTS (
      SELECT 1
      FROM information_schema.columns
      WHERE table_schema = current_schema()
        AND table_name = 'PREFIX_bookmarks'
        AND column_name = 'event_id'
        AND is_nullable = 'NO'
  ) THEN
    ALTER TABLE PREFIX_bookmarks ALTER COLUMN event_id DROP NOT NULL;
  END IF;
END $$;

DO $$ BEGIN
  IF NOT EXISTS (
      SELECT 1
      FROM information_schema.table_constraints
      WHERE table_schema = current_schema()
        AND table_name = 'PREFIX_bookmarks'
        AND constraint_name = 'ck_bookmarks_handled_or_read_position'
        AND constraint_type = 'CHECK'
  ) THEN
    ALTER TABLE PREFIX_bookmarks
        ADD CONSTRAINT ck_bookmarks_handled_or_read_position
            CHECK (event_id IS NOT NULL OR read_up_to_event_id IS NOT NULL);
  END IF;
END $$;


-- Deliberately still FOR EACH ROW, unlike the events trigger above. bookmark() is a single-row
-- upsert keyed on the reader, so one row per statement is all there ever is: per-row and
-- per-statement are the same count here, and a transition table would only add a tuplestore for one
-- row. The append amplification does not exist on this table.
--
-- CREATE OR REPLACE for the same reason as PREFIX_notify_event_appended above.
-- The notification carries the store's coordinates of the bookmarked event, looked up by id: one
-- probe on the unique event_id index per placement -- and a second for the read position, when the
-- bookmark carries one (the readUpTo* fields are null otherwise). The event* fields are null for the
-- bookmark of a reader that has recorded a read position without handling anything yet.
CREATE OR REPLACE FUNCTION PREFIX_notify_bookmark_placed()
RETURNS trigger AS $fn$
DECLARE
    handled_tx xid8;
    handled_position BIGINT;
    read_up_to_tx xid8;
    read_up_to_position BIGINT;
BEGIN
    IF NEW.event_id IS NOT NULL THEN
        SELECT event_tx, event_position INTO handled_tx, handled_position
        FROM PREFIX_events WHERE event_id = NEW.event_id;
    END IF;
    IF NEW.read_up_to_event_id IS NOT NULL THEN
        SELECT event_tx, event_position INTO read_up_to_tx, read_up_to_position
        FROM PREFIX_events WHERE event_id = NEW.read_up_to_event_id;
    END IF;
    PERFORM pg_notify('PREFIX_bookmark_placed',
        jsonb_build_object(
            'reader', NEW.reader,
            'eventTx', handled_tx,
            'eventPosition', handled_position,
            'eventId', NEW.event_id,
            'readUpToEventTx', read_up_to_tx,
            'readUpToEventPosition', read_up_to_position,
            'readUpToEventId', NEW.read_up_to_event_id
        )::text
    );
    RETURN NEW;
END;
$fn$ LANGUAGE plpgsql;

DO $$ BEGIN
  -- tgtype bitmask as above: AFTER INSERT OR UPDATE ... FOR EACH ROW is ROW | INSERT | UPDATE = 21.
  IF NOT EXISTS (
      SELECT 1
      FROM pg_trigger t
      JOIN pg_class c ON t.tgrelid = c.oid
      JOIN pg_namespace n ON c.relnamespace = n.oid
      WHERE n.nspname = current_schema()
        AND c.relname = 'PREFIX_bookmarks'
        AND t.tgname = 'table_insert_or_update_trigger'
        AND NOT t.tgisinternal
        AND t.tgtype = 21
        AND t.tgfoid = 'PREFIX_notify_bookmark_placed'::regproc
  ) THEN
    DROP TRIGGER IF EXISTS table_insert_or_update_trigger ON PREFIX_bookmarks;
    CREATE TRIGGER table_insert_or_update_trigger
        AFTER INSERT OR UPDATE ON PREFIX_bookmarks
        FOR EACH ROW
        EXECUTE FUNCTION PREFIX_notify_bookmark_placed();
  END IF;
END $$;



---- LEASES (leader election)

-- Coordination state, deliberately outside the event log: lease reads and writes never touch the
-- events table, take no lock any event query or append takes, and are not subject to the
-- pg_snapshot_xmin visibility barrier — a stalled event reader must not look like an expired lease,
-- and lease traffic must never delay an event read. Every timestamp in these tables is written and
-- compared with the database server's clock only; no contender's clock ever enters a comparison.
--
-- An expired or released lease keeps its row (release just backdates heartbeat_at), because the
-- fencing token must survive: it increments on every change of ownership and may never be handed
-- out twice.

CREATE TABLE IF NOT EXISTS PREFIX_leases (
      lease_name TEXT PRIMARY KEY,
      lease_owner TEXT NOT NULL,
      priority BIGINT NOT NULL,
      fencing_token BIGINT NOT NULL,
      ttl_millis BIGINT NOT NULL,
      acquired_at TIMESTAMP WITH TIME ZONE NOT NULL,
      heartbeat_at TIMESTAMP WITH TIME ZONE NOT NULL
  );

-- One row per (lease, contender), refreshed on every requestLease call. A contender is live while
-- its heartbeat is younger than its own ttl; a live contender with a strictly higher priority than
-- the current owner turns the owner's renewals into step-down requests. Rows long dead are pruned
-- opportunistically during requests.
CREATE TABLE IF NOT EXISTS PREFIX_lease_contenders (
      lease_name TEXT NOT NULL,
      contender TEXT NOT NULL,
      priority BIGINT NOT NULL,
      ttl_millis BIGINT NOT NULL,
      heartbeat_at TIMESTAMP WITH TIME ZONE NOT NULL,
      PRIMARY KEY (lease_name, contender)
  );


---- SHREDDING KEYS

-- One row per data encryption key. A key protects every Shreddable value appended for one
-- (subject_type, subject_id, category), and destroying it is what erasure means: the events are never
-- touched, so the ciphertext stays byte-identical in the table, in WAL, on replicas and in every
-- backup, and becomes unreadable everywhere at the same instant.
--
-- The row deliberately survives the erasure. key_material is set to NULL and shredded_at / shredded_reason
-- are stamped, which is the only audit trail an erasure leaves anywhere -- and it keeps the key id
-- resolving to "erased" rather than to "unknown", so a reader can tell a destroyed key from a key
-- belonging to some other store.
--
-- No foreign key to PREFIX_events, in either direction. Events name their keys through ordinary
-- dek: tags, and a constraint would either block pruning events or cascade keys away with them.

CREATE TABLE IF NOT EXISTS PREFIX_shredding_keys (
      key_id TEXT PRIMARY KEY,
      subject_type TEXT NOT NULL,
      subject_id TEXT NOT NULL,
      subject_category TEXT NOT NULL,
      key_material BYTEA,
      created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
      shredded_at TIMESTAMP WITH TIME ZONE,
      shredded_reason TEXT
  );

-- Serves both hot paths: resolving the active key for a subject on append, and finding every key a
-- subject holds when erasing. Partial on the un-shredded rows, because that is what both look for and
-- because the shredded rows accumulate for good.
CREATE UNIQUE INDEX IF NOT EXISTS PREFIX_idx_shredding_keys_active
    ON PREFIX_shredding_keys (subject_type, subject_id, subject_category)
    WHERE key_material IS NOT NULL;

-- Erasure looks up every key ever minted for a subject, shredded ones included: a subject appended for
-- after an earlier erasure holds a second key, and missing it would leave that data readable.
CREATE INDEX IF NOT EXISTS PREFIX_idx_shredding_keys_subject
    ON PREFIX_shredding_keys (subject_type, subject_id, subject_category);


---- DETACHED VALUES

-- The ciphertext of a Shreddable value held beside its event rather than in it, written by a storage
-- set to ShreddableValuePlacement.DETACHED, the default. The event's payload keeps the envelope's label (alg, dek, sub)
-- and a ref naming the row here; the row is inserted by the statement that inserts the event, so the
-- two commit or roll back together, and a reader puts the ciphertext back in the envelope before
-- anything above the storage sees the event.
--
-- Erasure destroys the subject's keys first, then deletes its rows here, found by subject rather than by
-- key, so an erasure that stopped between the two is finished by the next one. The events table is never
-- touched. A missing row is judged by its key: erased when the key is gone, an error when it is not.
--
-- Created whatever the placement, so a storage can be switched between the two with nothing to migrate,
-- and so an erasure on a storage that once detached finds what it holds. No foreign key to
-- PREFIX_events: the row is keyed by the reference in the payload, which needs none, and a constraint
-- would make the event's own insert depend on its order within the statement.
CREATE TABLE IF NOT EXISTS PREFIX_detached_values (
      ref TEXT PRIMARY KEY,
      key_id TEXT NOT NULL,
      subject_type TEXT NOT NULL,
      subject_id TEXT NOT NULL,
      subject_category TEXT NOT NULL,
      iv TEXT NOT NULL,
      ciphertext TEXT NOT NULL,
      stored_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
  );

-- Serves the second step of an erasure: every row of a subject, in one category or in all of them.
CREATE INDEX IF NOT EXISTS PREFIX_idx_detached_values_subject
    ON PREFIX_detached_values (subject_type, subject_id, subject_category);
