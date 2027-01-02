/*
 * Sliceworkz Eventstore - a Java/Postgres DCB Eventstore implementation
 * Copyright © 2025-2026 Sliceworkz / XTi (info@sliceworkz.org)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.sliceworkz.eventstore.infra.postgres;

import org.sliceworkz.eventstore.shredding.DetachedValueAudit;
import java.util.Collection;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;


import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sliceworkz.eventstore.events.Bookmark;
import org.sliceworkz.eventstore.observability.EventStoreObserver;
import org.sliceworkz.eventstore.observability.HealthCheck;
import org.sliceworkz.eventstore.observability.HealthStatus;
import org.sliceworkz.eventstore.observability.NotificationChannel;
import org.sliceworkz.eventstore.observability.StorageHealth;
import org.sliceworkz.eventstore.events.EventId;
import org.sliceworkz.eventstore.events.EventReference;
import org.sliceworkz.eventstore.events.EventType;
import org.sliceworkz.eventstore.events.Lease;
import org.sliceworkz.eventstore.events.Tag;
import org.sliceworkz.eventstore.events.Tags;
import org.sliceworkz.eventstore.query.EventFilter;
import org.sliceworkz.eventstore.query.EventQuery.Direction;
import org.sliceworkz.eventstore.query.EventFilterItem;
import org.sliceworkz.eventstore.query.Limit;
import org.sliceworkz.eventstore.shredding.ShreddingCodec;
import org.sliceworkz.eventstore.spi.EventImportConflictException;
import org.sliceworkz.eventstore.spi.EventStorage;
import org.sliceworkz.eventstore.serialization.json.DetachedPayloads;
import org.sliceworkz.eventstore.serialization.json.DetachedPayloads.DetachedEvent;
import org.sliceworkz.eventstore.serialization.json.DetachedPayloads.DetachedImport;
import org.sliceworkz.eventstore.serialization.json.DetachedValue;
import org.sliceworkz.eventstore.shredding.DataSubject;
import org.sliceworkz.eventstore.shredding.KeyId;
import org.sliceworkz.eventstore.spi.EventStorageClosedException;
import org.sliceworkz.eventstore.spi.EventStorageException;
import org.sliceworkz.eventstore.spi.EventToImport;
import org.sliceworkz.eventstore.stream.AppendCriteria;
import org.sliceworkz.eventstore.stream.EventStreamId;
import org.sliceworkz.eventstore.stream.IdempotencyKeyConflictException;
import org.sliceworkz.eventstore.stream.OptimisticLockingException;

import tools.jackson.databind.json.JsonMapper;

/**
 * PostgreSQL-backed implementation of the {@link EventStorage} interface.
 * <p>
 * This is the internal implementation class used by {@link PostgresEventStorage}. It provides
 * a production-ready event storage backend with the following characteristics:
 * <ul>
 *   <li><strong>JDBC-based persistence</strong>: Events are stored in PostgreSQL tables with optimized indexing</li>
 *   <li><strong>Optimistic locking</strong>: DCB-compliant concurrency control via conditional inserts</li>
 *   <li><strong>Real-time notifications</strong>: PostgreSQL LISTEN/NOTIFY for event-driven architectures</li>
 *   <li><strong>Virtual thread support</strong>: Uses Java 21+ virtual threads for efficient monitoring</li>
 *   <li><strong>Connection pooling</strong>: Leverages HikariCP for high-performance connection management</li>
 *   <li><strong>Table prefixing</strong>: Supports multi-tenancy via configurable table name prefixes</li>
 * </ul>
 * <p>
 * This implementation is thread-safe and designed for high-concurrency environments. Multiple
 * event streams can be accessed concurrently without coordination.
 * <p>
 * <strong>Internal Architecture:</strong><br>
 * The implementation uses two background virtual threads for monitoring PostgreSQL notifications:
 * <ul>
 *   <li>{@code NewEventsAppendedMonitor}: Listens for event append notifications on the
 *       {@code PREFIX_event_appended} channel</li>
 *   <li>{@code BookmarkPlacedMonitor}: Listens for bookmark update notifications on the
 *       {@code PREFIX_bookmark_placed} channel</li>
 * </ul>
 * These monitors enable eventually-consistent event processing without polling.
 * <p>
 * <strong>Database Schema:</strong><br>
 * The implementation expects the following tables (where PREFIX_ is the configured prefix):
 * <ul>
 *   <li>{@code PREFIX_events}: Main event storage with columns for stream context, purpose, type,
 *       timestamp, data, and tags</li>
 *   <li>{@code PREFIX_bookmarks}: Consumer position tracking with reader name and event reference</li>
 * </ul>
 * <p>
 * <strong>Performance Characteristics:</strong>
 * <ul>
 *   <li>Event appends: O(1) with optimistic locking check, single roundtrip</li>
 *   <li>Event queries: O(log n) for indexed columns (position, stream, type), O(n) for tag filters</li>
 *   <li>Bookmark operations: O(1) upsert with unique constraint</li>
 * </ul>
 * <p>
 * Package-private: {@link PostgresEventStorage.Builder} is the only way to obtain one, and
 * {@link PostgresEventStorage} is the type it is handed out as. Nothing on this class beyond that
 * interface is reachable from another package, which is what keeps {@link #start(Duration)}, the
 * schema methods and the timeout setters the builder's to call, in the builder's order.
 *
 * @see PostgresEventStorage
 * @see EventStorage
 * @see org.sliceworkz.eventstore.EventStore
 */
class PostgresEventStorageImpl implements PostgresEventStorage {

	private static final Logger LOGGER = LoggerFactory.getLogger(PostgresEventStorageImpl.class);

	private final String name;
	private final String prefix;
	private final DataSource dataSource;
	private final DataSource monitoringDataSource;
	private final Limit absoluteLimit;

	/**
	 * Whether the DataSources were created by {@link PostgresEventStorage.Builder} rather than supplied
	 * by the caller, and must therefore be closed by {@link #close()}. A caller-supplied pool is never
	 * touched — closing someone else's pool is worse than leaking our own.
	 */
	private final boolean ownsDataSources;

	// Strong references, released only by unsubscribe(). Held weakly, a listener whose registrant stopped
	// referencing it would vanish at the next GC and take its notifications with it, silently -- see
	// EventStorage.subscribe(). CopyOnWriteArrayList because the monitor threads walk this on every
	// notification and must never block on a subscription.
	private final CopyOnWriteArrayList<EventStoreListener> listeners = new CopyOnWriteArrayList<>();
	private final ExecutorService executorService;
	private final AtomicBoolean stopped = new AtomicBoolean();

	/**
	 * Whether each monitor currently holds a live {@code LISTEN}. Flipped on by the monitor once the
	 * statement has succeeded and off again the moment its connection fails, so it tracks the state of
	 * notification delivery over the whole life of the storage and not just at startup — a database that
	 * goes away an hour after boot leaves exactly the same silence as one that was never there.
	 */
	private final ChannelState eventMonitorListening = new ChannelState(NotificationChannel.EVENT_APPENDED);
	private final ChannelState bookmarkMonitorListening = new ChannelState(NotificationChannel.BOOKMARK_PLACED);

	/**
	 * Whether one monitor holds a live {@code LISTEN}, reporting every change of that to the observer.
	 * <p>
	 * The monitors flip it with the same calls an {@link AtomicBoolean} takes, and every call that changes
	 * the value reports the new one, so the observer hears each transition exactly once whichever path —
	 * a registration, a lost connection, a stop, a {@code finally} — made it. A call that leaves the value
	 * as it was reports nothing.
	 */
	private final class ChannelState {

		private final NotificationChannel channel;
		private final AtomicBoolean up = new AtomicBoolean();

		private ChannelState ( NotificationChannel channel ) {
			this.channel = channel;
		}

		boolean get ( ) {
			return up.get();
		}

		boolean compareAndSet ( boolean expected, boolean value ) {
			boolean changed = up.compareAndSet(expected, value);
			if ( changed && expected != value ) {
				observer.notificationChannelChanged(name, channel, value);
			}
			return changed;
		}

		boolean getAndSet ( boolean value ) {
			boolean previous = up.getAndSet(value);
			if ( previous != value ) {
				observer.notificationChannelChanged(name, channel, value);
			}
			return previous;
		}

		void set ( boolean value ) {
			getAndSet(value);
		}

	}

	/**
	 * Whether this storage's reads are held behind the visibility barrier: set by the append monitor once
	 * a notification has been withheld for {@link #stallThresholdMillis}, cleared once it is delivered and
	 * when the storage closes, reporting every change to the observer exactly once
	 * ({@link EventStoreObserver#visibilityStallChanged}).
	 */
	private final AtomicBoolean visibilityStalled = new AtomicBoolean();

	/**
	 * What the append monitor is withholding right now, published for {@link #health(Duration)}: the
	 * monitor's own map is touched by the monitor thread only. {@code null} while nothing is withheld.
	 */
	private volatile Withheld withheldNotifications;

	/** when the notification withheld longest was parked, and on how many streams something is withheld */
	private record Withheld ( long sinceNanos, int streams ) { }

	/**
	 * How long a notification is withheld before the stall is logged, reported and judged
	 * {@link HealthStatus#DEGRADED}: {@link #WITHHELD_NOTIFICATION_WARN_MILLIS}, shortened by tests only
	 * ({@link #stallThreshold(Duration)}).
	 */
	private volatile long stallThresholdMillis = WITHHELD_NOTIFICATION_WARN_MILLIS;

	/**
	 * The database round trip {@link #health(Duration)} is waiting on, or the last one it waited on. A
	 * health call finding one still in flight waits on that one rather than starting another, so a
	 * database that has stopped answering costs one outstanding probe, not one per health call.
	 */
	private final AtomicReference<DatabaseProbe> databaseProbe = new AtomicReference<>();

	/** a round trip to the database, started at {@code startedNanos}, answering how long it took in nanoseconds */
	private record DatabaseProbe ( long startedNanos, CompletableFuture<Long> roundTrip ) { }

	/**
	 * The latches {@link #start()} is waiting on, so that {@link #close()} can release a caller blocked in
	 * there. Without this a {@code start()} that timed out generously — or one racing a close — would stay
	 * parked after the monitors it is waiting for have already been told to stop and will never count
	 * anything down.
	 */
	private volatile CountDownLatch eventMonitorReady;
	private volatile CountDownLatch bookmarkMonitorReady;

	/**
	 * What this storage reports its lifecycle and its channels' health to, and what a store built on it
	 * reports its operations to ({@link #observer()}).
	 */
	private final EventStoreObserver observer;
	// Never used here: the storage stores sealed envelopes as opaque JSON. Held so that a store built on
	// this storage through the factory finds the codec the builder was given (EventStorage.shreddingCodec()).
	private final ShreddingCodec shreddingCodec;

	/**
	 * Whether the warning about being unable to keep a no-cursor check off the plan cache (see
	 * {@link #disableServerPreparation}) has been logged. Once, not per append: it is a property of
	 * the driver under this storage, so it cannot start working, and a per-append WARN on the write
	 * path would be its own outage.
	 */
	private final AtomicBoolean preparationWarningLogged = new AtomicBoolean();

	private static final JsonMapper JSONMAPPER = JsonMapper.builder().build();

	/**
	 * How long a single {@code getNotifications} call blocks before returning empty-handed.
	 * <p>
	 * This is a polling slice, not a deadline: the monitors loop on it, so it costs one parked socket
	 * read per interval and nothing else, and notification delivery is unaffected — a notification
	 * returns the call immediately. It is short because it doubles as how quickly a monitor notices it
	 * has been stopped: the monitor then finishes on its own, UNLISTENs, and hands its connection back
	 * to the pool intact. Interrupting it instead would be faster, but it closes the socket underneath
	 * the driver, so the pool discards the connection and logs a stack trace about it on every shutdown.
	 */
	static final int WAIT_FOR_NOTIFICATIONS_TIMEOUT = 100;

	/**
	 * How long {@link #close()} waits for the monitors to finish by themselves before resorting to
	 * interrupting them. Comfortably more than {@link #WAIT_FOR_NOTIFICATIONS_TIMEOUT} plus an UNLISTEN
	 * round trip, so the tidy path is the one that normally happens.
	 */
	private static final long GRACEFUL_SHUTDOWN_TIMEOUT_MILLIS = 2_000;

	/**
	 * How long {@link #close()} waits for the monitor threads to finish after interrupting them, before
	 * giving up and logging. Only reached when a monitor is wedged somewhere it did not notice being
	 * stopped — inside a listener callback that ignores interruption, for instance.
	 */
	private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

	private static final long INITIAL_RETRY_DELAY_MS = 1_000;
	private static final long MAX_RETRY_DELAY_MS = 30_000;

	/**
	 * How long the append monitor holds a notification behind the read barrier before saying so.
	 * <p>
	 * A notification is withheld for the few milliseconds an older append is still in flight on every
	 * busy store, which is not worth a log line. One withheld for this long is being held by a
	 * long-running writing transaction somewhere in the cluster — the visibility stall the read barrier
	 * implies — and that stall is otherwise invisible from inside the process: nothing fails, every
	 * call keeps succeeding, and reads simply stop advancing. The WARN is the one signal the library
	 * itself gives; the diagnosis query lives in the module documentation.
	 */
	static final long WITHHELD_NOTIFICATION_WARN_MILLIS = 10_000;

	/**
	 * How long a monitor waits for the server to answer — a liveness probe, the {@code LISTEN}, the
	 * barrier read — before it presumes its connection dead and drops it for a new one.
	 * <p>
	 * Applied as the JDBC network timeout of every monitoring connection. Nothing a monitor asks the
	 * server takes more than milliseconds, so the bound can be tight without ever being hit by a live
	 * connection; it exists because a socket whose peer has vanished without a FIN or RST — a NAT or
	 * firewall that dropped its state, a partitioned network, a crashed host — answers nothing, and a
	 * read on it with no deadline waits forever.
	 */
	static final Duration NOTIFICATION_PROBE_TIMEOUT = Duration.ofSeconds(5);

	/**
	 * The slice {@link #start()} waits in, so that it notices a concurrent {@link #close()} promptly even
	 * when the configured timeout is long. The latches are also counted down by {@code close()}; this is
	 * the belt to that pair of braces.
	 */
	private static final long START_POLL_SLICE_MILLIS = 100;

	private static final int MAX_PREFIX_LENGTH = 32;

	/**
	 * Constructs a new PostgreSQL-backed event storage instance without shredding, stating who owns the
	 * DataSources, observed by nothing.
	 * <p>
	 * The storage is not started: {@link PostgresEventStorage.Builder#build()} runs the schema mode and
	 * then {@link #start(Duration)}, and a test constructing one directly does the same. The owner flag
	 * exists so that {@link #close()} can close a pool the builder created without ever closing one the
	 * caller supplied.
	 *
	 * @param name the logical name for this storage instance (used in logging and monitoring)
	 * @param dataSource the main JDBC DataSource for event operations
	 * @param monitoringDataSource the JDBC DataSource for LISTEN/NOTIFY operations
	 * @param absoluteLimit the absolute limit on query results, or {@link Limit#none()} for no limit
	 * @param prefix the table name prefix (validated, or empty string for no prefix)
	 * @param ownsDataSources {@code true} if the DataSources were created for this storage and should
	 *                        be closed by {@link #close()}; {@code false} if they belong to the caller
	 * @see PostgresEventStorage.Builder#build()
	 */
	PostgresEventStorageImpl ( String name, DataSource dataSource, DataSource monitoringDataSource, Limit absoluteLimit, String prefix, boolean ownsDataSources ) {
		this(name, dataSource, monitoringDataSource, absoluteLimit, prefix, ownsDataSources, EventStoreObserver.NOOP, null);
	}

	/**
	 * Constructs a new PostgreSQL-backed event storage instance that also carries the codec protecting
	 * its events' {@link org.sliceworkz.eventstore.shredding.Shreddable} values.
	 * <p>
	 * The storage never seals or unseals anything itself; the codec is answered from
	 * {@link #shreddingCodec()} so that a store built on this storage — through
	 * {@link org.sliceworkz.eventstore.EventStoreFactory#eventStore(EventStorage)} as much as through
	 * {@link PostgresEventStorage.Builder#buildStore()} — protects and erases personal data. A key
	 * store the codec holds on this storage's own {@code DataSource} is not closed by {@link #close()}:
	 * it holds no connection of its own, only a cache.
	 *
	 * @param name the logical name for this storage instance (used in logging and monitoring)
	 * @param dataSource the main JDBC DataSource for event operations
	 * @param monitoringDataSource the JDBC DataSource for LISTEN/NOTIFY operations
	 * @param absoluteLimit the absolute limit on query results, or {@link Limit#none()} for no limit
	 * @param prefix the table name prefix (validated, or empty string for no prefix)
	 * @param ownsDataSources {@code true} if the DataSources were created for this storage and should
	 *                        be closed by {@link #close()}; {@code false} if they belong to the caller
	 * @param observer what this storage reports its lifecycle and channels to, and a store built on it its operations
	 * @param shreddingCodec seals and unseals protected values, or null for a storage without shredding
	 * @see PostgresEventStorage.Builder#build()
	 */
	PostgresEventStorageImpl ( String name, DataSource dataSource, DataSource monitoringDataSource, Limit absoluteLimit, String prefix, boolean ownsDataSources, EventStoreObserver observer, ShreddingCodec shreddingCodec ) {
		this.prefix = validatePrefix(prefix);
		this.name = name;
		this.dataSource = dataSource;
		this.monitoringDataSource = monitoringDataSource;
		this.absoluteLimit = absoluteLimit;
		this.ownsDataSources = ownsDataSources;
		this.observer = EventStoreObserver.contained(observer == null ? EventStoreObserver.NOOP : observer);
		this.shreddingCodec = shreddingCodec;

		this.executorService = Executors.newVirtualThreadPerTaskExecutor();

		reportChannelsDown();
	}

	/**
	 * Reports both notification channels down, from the constructor rather than from {@link #start()}, so
	 * that an observer knows of the channels from the moment the storage exists. A health signal that only
	 * appears once notifications work is no use for alerting on notifications not working.
	 */
	private void reportChannelsDown ( ) {
		observer.notificationChannelChanged(name, NotificationChannel.EVENT_APPENDED, false);
		observer.notificationChannelChanged(name, NotificationChannel.BOOKMARK_PLACED, false);
	}

	@Override
	public EventStoreObserver observer ( ) {
		return observer;
	}

	@Override
	public boolean isNotificationsAvailable ( ) {
		return eventMonitorListening.get() && bookmarkMonitorListening.get();
	}

	/**
	 * Open or closed, and while open: the database round trip, both notification channels, the visibility
	 * barrier and the connection pools — see {@link PostgresEventStorage} for what each reports. The only
	 * check that leaves the process is the round trip, so it is the only one the timeout bounds.
	 */
	@Override
	public StorageHealth health ( Duration timeout ) {
		Objects.requireNonNull(timeout, "timeout must not be null");
		if ( timeout.isNegative() || timeout.isZero() ) {
			throw new IllegalArgumentException("health timeout must be positive, but was " + timeout);
		}
		if ( stopped.get() ) {
			// nothing else is worth asking: the pools may be closed, and every operation throws anyway
			return new StorageHealth(name, List.of(HealthCheck.open(false)));
		}
		List<HealthCheck> checks = new ArrayList<>();
		checks.add(HealthCheck.open(true));
		checks.add(databaseCheck(timeout));
		checks.add(channelCheck(HEALTH_EVENT_APPENDED_NOTIFICATIONS, eventMonitorListening,
			"appends succeed, but no subscriber is woken, so subscribed projections only advance when run explicitly"));
		checks.add(channelCheck(HEALTH_BOOKMARK_PLACED_NOTIFICATIONS, bookmarkMonitorListening,
			"bookmarks are placed, but no placement is announced, so whatever waits on another reader's progress waits for its own poll"));
		checks.add(visibilityCheck());
		poolCheck(HEALTH_CONNECTION_POOL, dataSource).ifPresent(checks::add);
		if ( monitoringDataSource != dataSource ) {
			poolCheck(HEALTH_MONITORING_CONNECTION_POOL, monitoringDataSource).ifPresent(checks::add);
		}
		return new StorageHealth(name, checks);
	}

	/**
	 * One round trip on the main {@code DataSource} — a connection from the pool and {@code SELECT 1} —
	 * waited on for at most the timeout, on a thread of its own so that a pool that does not hand out a
	 * connection, or a socket that does not answer, cannot hold the caller. A round trip that outlives
	 * the timeout stays in flight and the next call waits on it, rather than queueing another behind it.
	 */
	private HealthCheck databaseCheck ( Duration timeout ) {
		DatabaseProbe probe = currentDatabaseProbe(timeout);
		try {
			long nanos = probe.roundTrip().get(timeout.toNanos(), TimeUnit.NANOSECONDS);
			return HealthCheck.up(HEALTH_DATABASE, Map.of("roundTripMicros", TimeUnit.NANOSECONDS.toMicros(nanos)));
		} catch ( TimeoutException e ) {
			long inFlightMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - probe.startedNanos());
			return HealthCheck.of(HEALTH_DATABASE, HealthStatus.DOWN,
				"the database has not answered a round trip in %dms".formatted(inFlightMillis),
				Map.of("timeoutMillis", timeout.toMillis(), "inFlightMillis", inFlightMillis));
		} catch ( ExecutionException e ) {
			Throwable cause = e.getCause() != null ? e.getCause() : e;
			Map<String, Object> details = new LinkedHashMap<>();
			details.put("error", cause.getClass().getName());
			if ( cause instanceof SQLException sql && sql.getSQLState() != null ) {
				details.put("sqlState", sql.getSQLState());
			}
			return HealthCheck.of(HEALTH_DATABASE, HealthStatus.DOWN,
				"the database round trip failed: " + Objects.toString(cause.getMessage(), cause.getClass().getSimpleName()), details);
		} catch ( InterruptedException e ) {
			Thread.currentThread().interrupt();
			return HealthCheck.of(HEALTH_DATABASE, HealthStatus.UNKNOWN, "interrupted while waiting for the database round trip", Map.of());
		}
	}

	/** the round trip still in flight, or a new one when there is none */
	private DatabaseProbe currentDatabaseProbe ( Duration timeout ) {
		while ( true ) {
			DatabaseProbe current = databaseProbe.get();
			if ( current != null && !current.roundTrip().isDone() ) {
				return current;
			}
			DatabaseProbe fresh = new DatabaseProbe(System.nanoTime(), new CompletableFuture<>());
			if ( databaseProbe.compareAndSet(current, fresh) ) {
				Thread.ofVirtual().name("eventstore-health-" + name).start(() -> probeDatabase(fresh, timeout));
				return fresh;
			}
		}
	}

	private void probeDatabase ( DatabaseProbe probe, Duration timeout ) {
		try ( Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement() ) {
			// the server is asked to give up too, so a round trip nobody waits on any more does not hold a backend
			statement.setQueryTimeout((int) Math.max(1, Math.ceilDiv(timeout.toMillis(), 1000)));
			statement.execute("SELECT 1");
			probe.roundTrip().complete(System.nanoTime() - probe.startedNanos());
		} catch ( Throwable t ) {
			// completed whatever was thrown: a probe left incomplete would be waited on by every later call
			probe.roundTrip().completeExceptionally(t);
			if ( t instanceof Error error ) {
				throw error;
			}
		}
	}

	private static HealthCheck channelCheck ( String check, ChannelState channel, String cost ) {
		return channel.get()
			? HealthCheck.up(check, Map.of())
			: HealthCheck.of(check, HealthStatus.DEGRADED,
				"not listening: " + cost + "; the monitor reconnects with backoff", Map.of());
	}

	/**
	 * Judged on the notification withheld longest, as the stall log line is: {@link HealthStatus#DEGRADED}
	 * once it has been withheld for the stall threshold. Something withheld for less is an append still in
	 * flight, which a busy store has nearly always.
	 */
	private HealthCheck visibilityCheck ( ) {
		Withheld withheld = withheldNotifications;
		if ( withheld == null ) {
			return HealthCheck.up(HEALTH_VISIBILITY, Map.of("withheldStreams", 0));
		}
		long withheldForMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - withheld.sinceNanos());
		Map<String, Object> details = Map.of("withheldStreams", withheld.streams(), "withheldForMillis", withheldForMillis);
		if ( withheldForMillis < stallThresholdMillis ) {
			return HealthCheck.up(HEALTH_VISIBILITY, details);
		}
		return HealthCheck.of(HEALTH_VISIBILITY, HealthStatus.DEGRADED,
			("appended events have been committed but unreadable for %ds: a writing transaction older than them is still open "
			+ "somewhere in the cluster, holding pg_snapshot_xmin down. Reads do not advance until it ends. To find it: "
			+ "SELECT pid, datname, now() - xact_start, query FROM pg_stat_activity WHERE backend_xid IS NOT NULL ORDER BY xact_start")
				.formatted(withheldForMillis / 1000), details);
	}

	/** a pool's counts, for a HikariCP pool that has started; nothing for any other {@code DataSource} */
	private static Optional<HealthCheck> poolCheck ( String check, DataSource pool ) {
		if ( pool instanceof HikariDataSource hikari && !hikari.isClosed() && hikari.getHikariPoolMXBean() != null ) {
			return Optional.of(poolCheck(check, hikari.getHikariPoolMXBean(), hikari.getMaximumPoolSize()));
		}
		return Optional.empty();
	}

	/**
	 * {@link HealthStatus#DEGRADED} while anyone is waiting for a connection: every connection is in use,
	 * so every operation of the store waits its turn, up to the pool's connection timeout.
	 */
	static HealthCheck poolCheck ( String check, HikariPoolMXBean pool, int maximumPoolSize ) {
		int waiting = pool.getThreadsAwaitingConnection();
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("active", pool.getActiveConnections());
		details.put("idle", pool.getIdleConnections());
		details.put("total", pool.getTotalConnections());
		details.put("max", maximumPoolSize);
		details.put("waiting", waiting);
		return waiting == 0
			? HealthCheck.up(check, details)
			: HealthCheck.of(check, HealthStatus.DEGRADED,
				"%d caller(s) waiting for a connection: all %d are in use".formatted(waiting, pool.getActiveConnections()), details);
	}

	/** sets the stall flag, reporting a change of it to the observer, and only a change */
	private void reportVisibilityStall ( boolean stalled ) {
		if ( visibilityStalled.compareAndSet(!stalled, stalled) ) {
			observer.visibilityStallChanged(name, stalled);
		}
	}

	/**
	 * Shortens how long a notification is withheld before the stall is reported. For tests only, so that
	 * a stall need not last ten seconds to be seen; production keeps {@link #WITHHELD_NOTIFICATION_WARN_MILLIS}.
	 */
	PostgresEventStorageImpl stallThreshold ( Duration threshold ) {
		this.stallThresholdMillis = threshold.toMillis();
		return this;
	}

	/** see {@link #lockTimeout(Duration)} */
	private volatile Duration lockTimeout = PostgresEventStorage.Builder.DEFAULT_LOCK_TIMEOUT;

	/** see {@link #shreddableValuePlacement(ShreddableValuePlacement)} */
	private volatile ShreddableValuePlacement shreddableValuePlacement = ShreddableValuePlacement.DETACHED;

	/**
	 * Where the ciphertext of a protected value appended or imported is written: in the payload, or in
	 * {@code <prefix>detached_values}, by the statement that writes the event. Reads handle both forms
	 * whatever this is. Set by {@link PostgresEventStorage.Builder#shreddableValuePlacement}, which is the
	 * public spelling, before {@link #start(Duration)}.
	 *
	 * @param placement where new values are written; {@code null} restores {@link ShreddableValuePlacement#DETACHED}
	 * @return this instance for method chaining
	 */
	PostgresEventStorageImpl shreddableValuePlacement ( ShreddableValuePlacement placement ) {
		this.shreddableValuePlacement = placement == null ? ShreddableValuePlacement.DETACHED : placement;
		return this;
	}

	@Override
	public ShreddableValuePlacement shreddableValuePlacement ( ) {
		return shreddableValuePlacement;
	}

	/** see {@link #notificationProbeInterval(Duration)} */
	private volatile Duration notificationProbeInterval = PostgresEventStorage.Builder.DEFAULT_NOTIFICATION_PROBE_INTERVAL;

	/**
	 * Bounds how long an operation waits for one of this storage's advisory locks: the per-stream lock
	 * a conditional append takes (see {@link #appendLockKey}) and the per-lease lock a lease request
	 * takes (see {@link #leaseLockKey}). Waiting longer fails the operation with
	 * {@link EventStorageException}, nothing written, the cause carrying SQLSTATE {@code 55P03}.
	 * <p>
	 * <b>Why a deadline.</b> The lock is transaction-scoped and its holder is another instance of this
	 * library in the middle of one INSERT, so a healthy holder releases it in milliseconds. A holder
	 * that has stalled — a paused JVM, a session the server still believes in after its client has
	 * gone, a transaction left open by a debugger — releases it never, and every conditional append to
	 * that stream then parks behind it inside a checked-out pool connection. The pool empties, and
	 * from there every operation of the storage fails on the pool's own connection timeout, reads and
	 * unconditional appends included, on every stream: one stalled stream takes the store down. With
	 * the deadline the parked appends fail one by one, each naming the stream and the lock, each
	 * returning its connection, and the store stays up for everything else while the operator finds
	 * the holder ({@code pg_locks} joined to {@code pg_stat_activity} on {@code locktype = 'advisory'}).
	 * <p>
	 * <b>What it is not.</b> It is not a contention control and does not need tuning for load: a queue
	 * of writers at one hot boundary hands the lock along in milliseconds each, and a wait anywhere near
	 * the default means a holder that is stuck, not busy. The one legitimate reason to raise it is a
	 * conditional append whose own check is slow — the stale-cursor walk described on
	 * {@link org.sliceworkz.eventstore.stream.EventSource#head()} — where the right fix is the cursor
	 * rather than the deadline. It is set with {@code SET LOCAL}, so it is scoped to the transaction it
	 * is set in and never reaches another statement on the same pooled connection; and it covers the
	 * INSERT behind the lock as well, which only ever waits on DDL. The schema scripts' own lock (see
	 * {@link #executeSqlScripts}) is deliberately not under it: a second instance waiting for a first
	 * one to finish a {@code CREATE INDEX} on a large table is right to wait.
	 * <p>
	 * {@link Duration#ZERO} removes the bound, which restores waiting indefinitely — PostgreSQL's own
	 * meaning of a zero {@code lock_timeout}.
	 *
	 * Set by {@link PostgresEventStorage.Builder#lockTimeout(Duration)}, which is the public spelling.
	 *
	 * @param timeout the bound; {@code null} restores {@link PostgresEventStorage.Builder#DEFAULT_LOCK_TIMEOUT}, zero waits forever
	 * @return this instance for method chaining
	 * @throws IllegalArgumentException for a negative timeout, or one PostgreSQL cannot represent
	 */
	PostgresEventStorageImpl lockTimeout ( Duration timeout ) {
		this.lockTimeout = validateLockTimeout(timeout);
		return this;
	}

	/** @return the bound on waiting for an advisory lock; zero means no bound */
	Duration lockTimeout ( ) {
		return lockTimeout;
	}

	/**
	 * How long a monitoring connection may stay silent before its monitor asks the server whether it is
	 * still there.
	 * <p>
	 * A monitor waits for notifications by reading its socket, and nothing else: the driver sends no
	 * statement while it waits, so on a channel nobody appends to, the connection carries no traffic at
	 * all. That is exactly what a socket whose peer has vanished without closing looks like — a NAT or
	 * firewall that dropped its state, a network partition, a server host that crashed — and the two are
	 * indistinguishable from the reading side: every poll slice returns empty-handed, forever, with the
	 * {@code notifications.up} gauge reading 1 over a connection nothing can arrive on. So a monitor
	 * whose connection has been silent for this long sends the server one round trip
	 * ({@link Connection#isValid}, bounded by {@link #NOTIFICATION_PROBE_TIMEOUT}), and a connection that
	 * does not answer is dropped and replaced through the same retry the monitor uses for any other
	 * failure. Traffic on the connection — a notification, a barrier read — is proof enough and resets
	 * the interval, so a busy channel is never probed.
	 * <p>
	 * The default, {@link PostgresEventStorage.Builder#DEFAULT_NOTIFICATION_PROBE_INTERVAL}, notices a
	 * dead connection within about half a minute at the cost of two round trips a minute on an idle
	 * channel. TCP keepalive on the driver ({@code tcpKeepAlive=true}) is complementary rather than an
	 * alternative: it detects the same condition, but only after the operating system's keepalive time,
	 * which defaults to two hours on Linux and cannot be set through the driver.
	 * <p>
	 * Set by {@link PostgresEventStorage.Builder#notificationProbeInterval(Duration)}, which is the
	 * public spelling.
	 *
	 * @param interval the interval; {@code null} restores {@link PostgresEventStorage.Builder#DEFAULT_NOTIFICATION_PROBE_INTERVAL}
	 * @return this instance for method chaining
	 * @throws IllegalArgumentException for a zero or negative interval
	 */
	PostgresEventStorageImpl notificationProbeInterval ( Duration interval ) {
		this.notificationProbeInterval = validateNotificationProbeInterval(interval);
		return this;
	}

	/** @return how long a monitoring connection may stay silent before it is probed */
	Duration notificationProbeInterval ( ) {
		return notificationProbeInterval;
	}

	static Duration validateLockTimeout ( Duration timeout ) {
		if ( timeout == null ) {
			return PostgresEventStorage.Builder.DEFAULT_LOCK_TIMEOUT;
		}
		if ( timeout.isNegative() ) {
			throw new IllegalArgumentException("lock timeout must not be negative: " + timeout);
		}
		if ( timeout.toMillis() > Integer.MAX_VALUE ) {
			throw new IllegalArgumentException("lock timeout exceeds what PostgreSQL's lock_timeout can hold: " + timeout);
		}
		return timeout;
	}

	static Duration validateNotificationProbeInterval ( Duration interval ) {
		if ( interval == null ) {
			return PostgresEventStorage.Builder.DEFAULT_NOTIFICATION_PROBE_INTERVAL;
		}
		if ( interval.isZero() || interval.isNegative() ) {
			throw new IllegalArgumentException("notification probe interval must be positive: " + interval);
		}
		return interval;
	}

	/**
	 * Validates a table prefix and folds it to the name PostgreSQL gives the objects it prefixes.
	 * <p>
	 * The prefix is used as an <em>unquoted</em> identifier everywhere it names a database object —
	 * every table, index, function and channel in the schema scripts, every statement this class
	 * issues, the {@code LISTEN} of the monitors — and PostgreSQL folds an unquoted identifier to
	 * lowercase. It is also used as a <em>string</em>, where nothing folds it: the {@code table_name}
	 * bound by schema validation, the {@code relname} the trigger-shape guard compares, the constraint
	 * name a unique violation is matched against, the channel name the trigger's {@code pg_notify}
	 * literal carries, and the advisory-lock key. Left unfolded, a prefix with an uppercase letter
	 * would name two different things depending on where it is used: under {@code ENSURE} the store
	 * would create {@code tenant_events} and then fail validation looking for {@code Tenant_events},
	 * and under {@code NONE} it would start, the monitors listening on {@code tenant_event_appended}
	 * while the trigger notifies {@code Tenant_event_appended}, with the gauge reading 1 and no
	 * notification ever arriving. Folding here — {@code Locale.ROOT}, over the ASCII the pattern
	 * admits — makes the prefix the name the catalog holds, in every use at once.
	 * <p>
	 * The alternative — rejecting an uppercase letter, as {@code Tag} rejects the shapes it cannot
	 * store — loses because the folded name is not a different name: it is the one PostgreSQL has
	 * already given a store configured with {@code Tenant_}, whose tables exist as {@code tenant_*}
	 * and whose events are in them. A rejection would refuse to start that store on upgrade, where
	 * folding starts it on its own tables with its notifications working. A leading digit is
	 * rejected, since {@code 1tenant_events} is not an identifier PostgreSQL parses unquoted at all:
	 * every statement fails with "trailing junk after numeric literal", which says nothing about the
	 * prefix. Quoting the prefix instead, so that any string would do, is not on offer: the names are
	 * shared with the SQL scripts, with the migrations the documentation hands an operator, and with
	 * every {@code psql} session that ever looks at the tables.
	 *
	 * @param prefix the configured prefix; empty for none
	 * @return the prefix in lowercase, as the database names the objects
	 * @throws IllegalArgumentException for a null prefix, or one that is not an identifier of ASCII
	 *         letters, digits and underscores that starts with a letter or an underscore, ends with an
	 *         underscore, and is at most {@code MAX_PREFIX_LENGTH} (32) characters long
	 */
	static String validatePrefix(String prefix) {
		if (prefix == null) {
			throw new IllegalArgumentException("Prefix cannot be null");
		}
		
		// Empty is OK, otherwise more complex rules apply to keep SQL sane and to avoid SQL injection
		if ( ! prefix.isEmpty() ) {
			
			if (!prefix.matches("^[a-zA-Z_][a-zA-Z0-9_]*_$")) {
				throw new IllegalArgumentException("Invalid prefix: '" + prefix + "'. "
						+ "Prefix must contain only alphanumeric characters and underscores, "
						+ "must not start with a digit, "
						+ "and must end with an underscore (e.g., 'tenant1_')");
			}
	
			if (prefix.length() > MAX_PREFIX_LENGTH) {
				throw new IllegalArgumentException("Prefix too long (max {} characters): {}".formatted(MAX_PREFIX_LENGTH, prefix));
			}
			
		}
		
		// the name PostgreSQL gives every object the prefix is used on, unquoted; see the javadoc
		return prefix.toLowerCase(Locale.ROOT);
	}
	
	/**
	 * Validates that all required database objects exist and are correctly defined.
	 * <p>
	 * This is equivalent to using {@link DatabaseInitMode#VALIDATE}. No objects are created
	 * or modified. Throws {@link EventStorageException} if any required object is missing
	 * or malformed.
	 *
	 * @return this instance for method chaining
	 * @throws EventStorageException if the schema is invalid
	 */
	PostgresEventStorageImpl validateDatabase ( ) {
		checkDatabase();
		return this;
	}

	/**
	 * Creates missing database objects if they do not exist, leaving existing objects untouched,
	 * then validates the schema.
	 * <p>
	 * This is equivalent to using {@link DatabaseInitMode#ENSURE}. It is safe to run repeatedly.
	 * If an existing object has an incompatible definition, the subsequent validation will
	 * detect and report it.
	 *
	 * @return this instance for method chaining
	 * @throws EventStorageException if schema creation or validation fails
	 */
	PostgresEventStorageImpl ensureDatabase ( ) {
		LOGGER.info("Ensuring database schema for prefix '{}'", prefix);
		executeSqlScripts("ensure-schema.sql");
		checkDatabase();
		return this;
	}

	/**
	 * Drops all event store objects and recreates them from scratch, then validates the schema.
	 * <p>
	 * This is equivalent to using {@link DatabaseInitMode#RECREATE}.
	 * <p>
	 * <strong>Warning:</strong> This is destructive — all existing event data will be lost.
	 *
	 * @return this instance for method chaining
	 * @throws EventStorageException if dropping, recreating or validating the schema fails
	 */
	PostgresEventStorageImpl recreateDatabase ( ) {
		LOGGER.info("Dropping and recreating database schema for prefix '{}'", prefix);
		executeSqlScripts("drop-schema.sql", "ensure-schema.sql");
		checkDatabase();
		return this;
	}

	/**
	 * Runs the given schema scripts as one transaction, holding {@link #schemaLockKey the schema
	 * advisory lock} for its duration.
	 * <p>
	 * <b>Why the lock.</b> {@code CREATE TABLE / INDEX / EXTENSION IF NOT EXISTS} is not atomic against a
	 * concurrent creator: the existence check and the catalog insert are separate steps, so several
	 * instances starting together on a database that does not have the schema yet all find an object
	 * absent and all try to create it. The losers fail on a system catalog's unique index
	 * ({@code pg_type_typname_nsp_index}, {@code pg_class_relname_nsp_index}) and, since the script is
	 * one transaction, roll back entirely and fail to start. Measured before this lock existed: 64 of 80
	 * instances failed, on PostgreSQL 17 and 18 alike. {@code CREATE OR REPLACE FUNCTION} racing itself
	 * has the same problem, reported as {@code tuple concurrently updated}.
	 * <p>
	 * <b>Why all scripts in one transaction.</b> {@code RECREATE} runs drop-then-ensure. Split across
	 * two transactions it releases the lock in between, so a second instance can drop the schema the
	 * first has just recreated, and the first's {@link #checkDatabase()} then fails against a database
	 * that is momentarily empty. One transaction makes the whole drop-and-recreate indivisible.
	 *
	 * @param scriptNames classpath resources to run, in order
	 */
	private void executeSqlScripts ( String... scriptNames ) {
		String running = scriptNames.length == 0 ? "" : scriptNames[0];
		try ( Connection writeConnection = dataSource.getConnection() ) {
			writeConnection.setAutoCommit(false);
			try {
				try ( PreparedStatement lock = writeConnection.prepareStatement(ACQUIRE_SCHEMA_LOCK) ) {
					lock.setLong(1, schemaLockKey());
					lock.execute();
				}
				for ( String scriptName : scriptNames ) {
					running = scriptName;
					try ( Statement statement = writeConnection.createStatement() ) {
						statement.execute(readSqlScript(scriptName));
					}
				}
				writeConnection.commit();
			} catch (IOException | SQLException e) {
				try {
					writeConnection.rollback();
				} catch (SQLException rollbackEx) {
					e.addSuppressed(rollbackEx);
				}
				throw e;
			}
		} catch (IOException | SQLException e) {
			throw new EventStorageException("Failed to execute database script: %s".formatted(running), e);
		}
	}

	/** Reads a schema script from the classpath and applies the table prefix to it. */
	private String readSqlScript ( String scriptName ) throws IOException {
		try (InputStream inputStream = getClass().getClassLoader().getResourceAsStream(scriptName)) {
			if (inputStream == null) {
				throw new EventStorageException("Could not find %s in classpath".formatted(scriptName));
			}
			return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8).replaceAll("PREFIX_", prefix);
		}
	}

	PostgresEventStorageImpl checkDatabase ( ) {
		LOGGER.info("Starting database schema validation for prefix '{}'", prefix);

		try ( Connection readConnection = dataSource.getConnection() ) {
			// Check events table
			checkEventsTable(readConnection);

			// Check bookmarks table
			checkBookmarksTable(readConnection);

			// Check lease tables (leader election)
			checkLeasesTable(readConnection);
			checkLeaseContendersTable(readConnection);

			// Check the shredding key table (GDPR erasure by key destruction)
			checkShreddingKeysTable(readConnection);

			// The table holding ciphertext beside the events, required only where values are written to
			// it: a deployment that embeds and never ran ENSURE since the table existed keeps validating
			if ( shreddableValuePlacement == ShreddableValuePlacement.DETACHED ) {
				checkDetachedValuesTable(readConnection);
				checkIndex(readConnection, prefix + "idx_detached_values_subject");
			}

			// Check functions
			checkFunction(readConnection, prefix + "notify_event_appended");
			checkFunction(readConnection, prefix + "notify_bookmark_placed");

			// Check triggers
			// STATEMENT for events: one notification per stream per statement, not one per row.
			// ROW for bookmarks: a bookmark upsert is always a single row, so the two are the same there.
			checkTrigger(readConnection, prefix + "events", "table_insert_trigger", "STATEMENT");
			checkTrigger(readConnection, prefix + "bookmarks", "table_insert_or_update_trigger", "ROW");

			// Check indexes. Only the ones a statement the store issues can walk: the two order indexes
			// below, and the stream indexes that serve everything scoped to a stream.
			checkOrderIndexes(readConnection);
			checkIndex(readConnection, prefix + "idx_events_stream_type_position");
			checkIndex(readConnection, prefix + "idx_events_tags");
			checkIndex(readConnection, prefix + "idx_events_stream_tags");
			checkIndex(readConnection, prefix + "idx_events_stream_position");
			checkIndex(readConnection, idempotencyIndexName());
			checkIndex(readConnection, prefix + "idx_bookmarks_event_id");
			checkIndex(readConnection, prefix + "idx_bookmarks_read_up_to_event_id");

			LOGGER.info("Database schema validation completed successfully for prefix '{}'", prefix);

		} catch (SQLException e) {
			throw new EventStorageException("Failed to validate database schema", e);
		}
		return this;
	}

	private void checkEventsTable(Connection connection) throws SQLException {
		String tableName = prefix + "events";
		LOGGER.debug("Checking table: {}", tableName);

		if (!tableExists(connection, tableName)) {
			throw new EventStorageException("Required table '%s' does not exist".formatted(tableName));
		}

		// Check required columns with their types
		checkColumn(connection, tableName, "event_position", "bigserial", false);
		checkColumn(connection, tableName, "event_tx", "xid8", false);
		checkColumn(connection, tableName, "event_id", "uuid", false);
		checkColumn(connection, tableName, "idempotency_key", "text", true);
		checkColumn(connection, tableName, "stream_context", "text", false);
		checkColumn(connection, tableName, "stream_purpose", "text", false);
		checkColumn(connection, tableName, "event_type", "text", false);
		checkColumn(connection, tableName, "event_timestamp", "timestamp with time zone", true);
		checkColumn(connection, tableName, "event_data", "jsonb", false);
		checkColumn(connection, tableName, "event_tags", "ARRAY", true);

		LOGGER.debug("Table {} validated successfully", tableName);
	}

	private void checkBookmarksTable(Connection connection) throws SQLException {
		String tableName = prefix + "bookmarks";
		LOGGER.debug("Checking table: {}", tableName);

		if (!tableExists(connection, tableName)) {
			throw new EventStorageException("Required table '%s' does not exist".formatted(tableName));
		}

		// Check required columns with their types
		checkColumn(connection, tableName, "reader", "text", false);
		checkColumn(connection, tableName, "updated_at", "timestamp with time zone", true);
		checkColumn(connection, tableName, "updated_tags", "ARRAY", true);
		// A bookmark stores the event id only; a table from before that still carries the two ordering
		// columns NOT NULL, so the first placeBookmark would fail on them. ENSURE never drops a column,
		// so this is reported under every mode that validates, with the migration to run by hand
		for ( String legacyColumn : List.of("event_position", "event_tx") ) {
			if ( columnExists(connection, tableName, legacyColumn) ) {
				throw new EventStorageException(
					("Table '%s' still carries column '%s': bookmarks store the event id only, and answer the "
					+ "position and transaction from the event. Migrate the table with: " + BOOKMARKS_ID_ONLY_MIGRATION)
						.formatted(tableName, legacyColumn, prefix));
			}
		}

		// The read position: nullable, and the one column ENSURE adds to an existing table. VALIDATE never
		// adds it, so name the migration rather than the bare column
		if ( !columnExists(connection, tableName, "read_up_to_event_id") ) {
			throw new EventStorageException(missingReadUpToMessage());
		}
		checkColumn(connection, tableName, "read_up_to_event_id", "uuid", true);

		// The handled event: nullable, so a reader that has read without handling anything records its read
		// position alone, with a check that a row names one of the two. ENSURE relaxes a table created while
		// it was NOT NULL; VALIDATE never does, so name the migration rather than the bare nullability
		checkColumn(connection, tableName, "event_id", "uuid", columnIsNullable(connection, tableName, "event_id"));
		if ( !columnIsNullable(connection, tableName, "event_id")
				|| !constraintExists(connection, tableName, BOOKMARKS_HANDLED_OR_READ_POSITION_CHECK, "CHECK") ) {
			throw new EventStorageException(readPositionOnlyMigrationMessage());
		}

		// Check foreign key constraints
		checkForeignKey(connection, tableName, "fk_bookmarks_event_id");
		checkForeignKey(connection, tableName, BOOKMARKS_READ_UP_TO_FK);

		LOGGER.debug("Table {} validated successfully", tableName);
	}

	/**
	 * Validates the table holding data encryption keys.
	 * <p>
	 * Worth validating even on a deployment that never runs {@code ENSURE}: without this table an append
	 * carrying personal data fails at the first {@code Shreddable}, and — worse — an erasure request has
	 * nowhere to destroy anything, which is a compliance failure rather than an outage.
	 */
	private void checkShreddingKeysTable(Connection connection) throws SQLException {
		String tableName = prefix + "shredding_keys";
		LOGGER.debug("Checking table: {}", tableName);

		if (!tableExists(connection, tableName)) {
			throw new EventStorageException("Required table '%s' does not exist".formatted(tableName));
		}

		checkColumn(connection, tableName, "key_id", "text", false);
		checkColumn(connection, tableName, "subject_type", "text", false);
		checkColumn(connection, tableName, "subject_id", "text", false);
		checkColumn(connection, tableName, "subject_category", "text", false);
		// nullable: a shredded key keeps its row with the material gone, which is the audit trail
		checkColumn(connection, tableName, "key_material", "bytea", true);
		// NOT NULL with a default, unlike events.event_timestamp: a key with no creation time cannot be
		// audited, and nothing writes this column explicitly, so the default always supplies it
		checkColumn(connection, tableName, "created_at", "timestamp with time zone", false);
		checkColumn(connection, tableName, "shredded_at", "timestamp with time zone", true);
		checkColumn(connection, tableName, "shredded_reason", "text", true);

		LOGGER.debug("Table {} validated successfully", tableName);
	}

	/**
	 * Validates the table holding the ciphertext of values stored beside their events.
	 */
	private void checkDetachedValuesTable ( Connection connection ) throws SQLException {
		String tableName = prefix + "detached_values";
		LOGGER.debug("Checking table: {}", tableName);

		if ( !tableExists(connection, tableName) ) {
			throw new EventStorageException(missingDetachedValuesTableMessage());
		}
		checkColumn(connection, tableName, "ref", "text", false);
		checkColumn(connection, tableName, "key_id", "text", false);
		checkColumn(connection, tableName, "subject_type", "text", false);
		checkColumn(connection, tableName, "subject_id", "text", false);
		checkColumn(connection, tableName, "subject_category", "text", false);
		checkColumn(connection, tableName, "iv", "text", false);
		checkColumn(connection, tableName, "ciphertext", "text", false);
		checkColumn(connection, tableName, "stored_at", "timestamp with time zone", false);

		LOGGER.debug("Table {} validated successfully", tableName);
	}

	/**
	 * Refuses to start a storage set to detach on a database without the table its values go to, under
	 * every mode: under {@code NONE} nothing else would notice until the first append holding personal
	 * data failed. One catalog lookup, before the monitors, like the history check.
	 */
	private void requireDetachedValuesTable ( ) {
		try ( Connection connection = dataSource.getConnection() ) {
			connection.setAutoCommit(true);
			if ( !tableExists(connection, prefix + "detached_values") ) {
				throw new EventStorageException(missingDetachedValuesTableMessage());
			}
		} catch ( SQLException e ) {
			throw new EventStorageException("failed to check for table '%sdetached_values'".formatted(prefix), e);
		}
	}

	/**
	 * Says what to do about it, whoever chose the placement: detaching is the default, so the reader may
	 * never have set it. The table is looked up in {@code information_schema}, which hides a table the role
	 * holds no privilege on, so "missing" and "not granted" are told together.
	 */
	private String missingDetachedValuesTableMessage ( ) {
		return ("event storage '%s' keeps the ciphertext of Shreddable values beside its events (ShreddableValuePlacement.DETACHED, the default), "
				+ "and table '%sdetached_values' does not exist or this role holds no privilege on it. Start it once with "
				+ "DatabaseInitMode.ENSURE, or create the table and its index as ensure-schema.sql does (the quickstart DDL holds "
				+ "them under 'DETACHED VALUES'); grant the role SELECT, INSERT and DELETE on it, or SELECT alone if it only reads. "
				+ "To keep the ciphertext in the events instead, build the storage with .shreddableValuePlacement(ShreddableValuePlacement.EMBEDDED).").formatted(name, prefix);
	}

	private void checkLeasesTable(Connection connection) throws SQLException {
		String tableName = prefix + "leases";
		LOGGER.debug("Checking table: {}", tableName);

		if (!tableExists(connection, tableName)) {
			throw new EventStorageException("Required table '%s' does not exist".formatted(tableName));
		}

		checkColumn(connection, tableName, "lease_name", "text", false);
		checkColumn(connection, tableName, "lease_owner", "text", false);
		checkColumn(connection, tableName, "priority", "bigint", false);
		checkColumn(connection, tableName, "fencing_token", "bigint", false);
		checkColumn(connection, tableName, "ttl_millis", "bigint", false);
		checkColumn(connection, tableName, "acquired_at", "timestamp with time zone", false);
		checkColumn(connection, tableName, "heartbeat_at", "timestamp with time zone", false);

		LOGGER.debug("Table {} validated successfully", tableName);
	}

	private void checkLeaseContendersTable(Connection connection) throws SQLException {
		String tableName = prefix + "lease_contenders";
		LOGGER.debug("Checking table: {}", tableName);

		if (!tableExists(connection, tableName)) {
			throw new EventStorageException("Required table '%s' does not exist".formatted(tableName));
		}

		checkColumn(connection, tableName, "lease_name", "text", false);
		checkColumn(connection, tableName, "contender", "text", false);
		checkColumn(connection, tableName, "priority", "bigint", false);
		checkColumn(connection, tableName, "ttl_millis", "bigint", false);
		checkColumn(connection, tableName, "heartbeat_at", "timestamp with time zone", false);

		LOGGER.debug("Table {} validated successfully", tableName);
	}

	private boolean tableExists(Connection connection, String tableName) throws SQLException {
		String sql = """
			SELECT EXISTS (
				SELECT FROM information_schema.tables
				WHERE table_schema = current_schema()
				AND table_name = ?
			)
		""";

		try (PreparedStatement stmt = connection.prepareStatement(sql)) {
			stmt.setString(1, tableName);
			try (ResultSet rs = stmt.executeQuery()) {
				return rs.next() && rs.getBoolean(1);
			}
		}
	}

	private boolean columnExists ( Connection connection, String tableName, String columnName ) throws SQLException {
		String sql = """
			SELECT 1
			FROM information_schema.columns
			WHERE table_schema = current_schema()
			AND table_name = ?
			AND column_name = ?
		""";
		try ( PreparedStatement stmt = connection.prepareStatement(sql) ) {
			stmt.setString(1, tableName);
			stmt.setString(2, columnName);
			try ( ResultSet rs = stmt.executeQuery() ) {
				return rs.next();
			}
		}
	}

	private void checkColumn(Connection connection, String tableName, String columnName, String expectedType, boolean nullable) throws SQLException {
		LOGGER.debug("Checking column: {}.{} (expected type: {}, nullable: {})", tableName, columnName, expectedType, nullable);

		String sql = """
			SELECT data_type, is_nullable, udt_name
			FROM information_schema.columns
			WHERE table_schema = current_schema()
			AND table_name = ?
			AND column_name = ?
		""";

		try (PreparedStatement stmt = connection.prepareStatement(sql)) {
			stmt.setString(1, tableName);
			stmt.setString(2, columnName);
			try (ResultSet rs = stmt.executeQuery()) {
				if (!rs.next()) {
					throw new EventStorageException(
						"Required column '%s.%s' does not exist".formatted(tableName, columnName)
					);
				}

				String dataType = rs.getString("data_type");
				String udtName = rs.getString("udt_name");
				String isNullable = rs.getString("is_nullable");

				// Handle special cases for type checking
				boolean typeMatches = false;
				if (expectedType.equalsIgnoreCase("bigserial")) {
					// bigserial is stored as bigint in information_schema
					typeMatches = dataType.equalsIgnoreCase("bigint");
				} else if (expectedType.equalsIgnoreCase("ARRAY")) {
					typeMatches = dataType.equalsIgnoreCase("ARRAY");
				} else {
					typeMatches = dataType.equalsIgnoreCase(expectedType) ||
								 udtName.equalsIgnoreCase(expectedType.replace(" ", ""));
				}

				if (!typeMatches) {
					throw new EventStorageException(
						"Column '%s.%s' has incorrect type: expected '%s', found '%s' (udt: '%s')"
							.formatted(tableName, columnName, expectedType, dataType, udtName)
					);
				}

				boolean actuallyNullable = "YES".equalsIgnoreCase(isNullable);
				if (nullable != actuallyNullable) {
					throw new EventStorageException(
						"Column '%s.%s' has incorrect nullability: expected %s, found %s"
							.formatted(tableName, columnName,
								nullable ? "nullable" : "not null",
								actuallyNullable ? "nullable" : "not null")
					);
				}
			}
		}
	}

	private static boolean columnIsNullable(Connection connection, String tableName, String columnName) throws SQLException {
		String sql = """
			SELECT is_nullable
			FROM information_schema.columns
			WHERE table_schema = current_schema()
			AND table_name = ?
			AND column_name = ?
		""";
		try (PreparedStatement stmt = connection.prepareStatement(sql)) {
			stmt.setString(1, tableName);
			stmt.setString(2, columnName);
			try (ResultSet rs = stmt.executeQuery()) {
				return rs.next() && "YES".equalsIgnoreCase(rs.getString(1));
			}
		}
	}

	private static boolean constraintExists(Connection connection, String tableName, String constraintName, String constraintType) throws SQLException {
		String sql = """
			SELECT EXISTS (
				SELECT FROM information_schema.table_constraints
				WHERE table_schema = current_schema()
				AND table_name = ?
				AND constraint_name = ?
				AND constraint_type = ?
			)
		""";
		try (PreparedStatement stmt = connection.prepareStatement(sql)) {
			stmt.setString(1, tableName);
			stmt.setString(2, constraintName);
			stmt.setString(3, constraintType);
			try (ResultSet rs = stmt.executeQuery()) {
				return rs.next() && rs.getBoolean(1);
			}
		}
	}

	private void checkForeignKey(Connection connection, String tableName, String constraintName) throws SQLException {
		LOGGER.debug("Checking foreign key constraint: {} on table {}", constraintName, tableName);

		String sql = """
			SELECT EXISTS (
				SELECT FROM information_schema.table_constraints
				WHERE table_schema = current_schema()
				AND table_name = ?
				AND constraint_name = ?
				AND constraint_type = 'FOREIGN KEY'
			)
		""";

		try (PreparedStatement stmt = connection.prepareStatement(sql)) {
			stmt.setString(1, tableName);
			stmt.setString(2, constraintName);
			try (ResultSet rs = stmt.executeQuery()) {
				if (!rs.next() || !rs.getBoolean(1)) {
					throw new EventStorageException(
						"Required foreign key constraint '%s' does not exist on table '%s'"
							.formatted(constraintName, tableName)
					);
				}
			}
		}
	}

	private void checkFunction(Connection connection, String functionName) throws SQLException {
		LOGGER.debug("Checking function: {}", functionName);

		String sql = """
			SELECT EXISTS (
				SELECT FROM pg_proc p
				JOIN pg_namespace n ON p.pronamespace = n.oid
				WHERE n.nspname = current_schema()
				AND p.proname = ?
			)
		""";

		try (PreparedStatement stmt = connection.prepareStatement(sql)) {
			stmt.setString(1, functionName);
			try (ResultSet rs = stmt.executeQuery()) {
				if (!rs.next() || !rs.getBoolean(1)) {
					throw new EventStorageException(
						"Required function '%s' does not exist".formatted(functionName)
					);
				}
			}
		}
	}

	/**
	 * Validates that a trigger exists <em>and</em> fires at the expected granularity.
	 * <p>
	 * Checking the name alone is not enough. The append notification trigger changed from
	 * {@code FOR EACH ROW} to {@code FOR EACH STATEMENT} without changing its name, and a database
	 * carrying the old row-level trigger is not merely slower — paired with a refreshed function body
	 * it is silently broken, and paired with a stale one it re-amplifies every write. Neither shows up
	 * in a name check, so the orientation is validated explicitly and an un-migrated database fails
	 * here, loudly, instead of at runtime with notifications that no subscriber matches.
	 *
	 * @param expectedOrientation {@code STATEMENT} or {@code ROW}, as reported by
	 *        {@code information_schema.triggers.action_orientation}
	 */
	private void checkTrigger(Connection connection, String tableName, String triggerName, String expectedOrientation) throws SQLException {
		LOGGER.debug("Checking trigger: {} on table {} (expecting {} level)", triggerName, tableName, expectedOrientation);

		String sql = """
			SELECT action_orientation
			FROM information_schema.triggers
			WHERE trigger_schema = current_schema()
			AND event_object_table = ?
			AND trigger_name = ?
			LIMIT 1
		""";

		try (PreparedStatement stmt = connection.prepareStatement(sql)) {
			stmt.setString(1, tableName);
			stmt.setString(2, triggerName);
			try (ResultSet rs = stmt.executeQuery()) {
				if (!rs.next()) {
					throw new EventStorageException(
						"Required trigger '%s' does not exist on table '%s'"
							.formatted(triggerName, tableName)
					);
				}
				String actualOrientation = rs.getString(1);
				if (!expectedOrientation.equalsIgnoreCase(actualOrientation)) {
					throw new EventStorageException(
						("Trigger '%s' on table '%s' fires FOR EACH %s, but this version requires FOR EACH %s. "
						+ "The database predates the statement-level notification trigger; re-run schema creation "
						+ "(the ensure-schema script is idempotent and migrates it in place) so notifications are "
						+ "emitted once per stream per statement.")
							.formatted(triggerName, tableName, actualOrientation, expectedOrientation)
					);
				}
			}
		}
	}

	private void checkIndex(Connection connection, String indexName) throws SQLException {
		LOGGER.debug("Checking index: {}", indexName);

		String sql = """
			SELECT EXISTS (
				SELECT FROM pg_indexes
				WHERE schemaname = current_schema()
				AND indexname = ?
			)
		""";

		try (PreparedStatement stmt = connection.prepareStatement(sql)) {
			stmt.setString(1, indexName);
			try (ResultSet rs = stmt.executeQuery()) {
				if (!rs.next() || !rs.getBoolean(1)) {
					throw new EventStorageException(
						"Required index '%s' does not exist".formatted(indexName)
					);
				}
			}
		}
	}

	/**
	 * Validates the two order indexes, which take four checks rather than two.
	 * <p>
	 * Each has to exist <em>and</em> carry its admission predicate: an index created by hand without one
	 * is an index no statement the store issues is ever admitted to, so it costs its maintenance and
	 * serves nothing, and a name-only check would pass it. And the index it replaced has to be
	 * <em>gone</em>: indexing every row unconditionally, it is what a stream or context read walks
	 * instead of its own index, which is what the predicates exist to prevent — so a database carrying
	 * both is reported rather than accepted as a superset. {@code ENSURE} performs all four (the create
	 * and the drop are in {@code ensure-schema.sql}); {@code VALIDATE} and {@code NONE} name
	 * {@link #ORDER_INDEX_MIGRATION} for the DBA.
	 */
	private void checkOrderIndexes ( Connection connection ) throws SQLException {
		checkPartialIndex(connection, prefix + "idx_events_global_order", GLOBAL_ORDER_ADMISSION);
		checkPartialIndex(connection, prefix + "idx_events_context_order", CONTEXT_ORDER_ADMISSION);
		for ( String superseded : List.of("idx_events_tx_position", "idx_events_context_tx_position") ) {
			checkIndexAbsent(connection, prefix + superseded);
		}
	}

	/**
	 * Checks that an index exists and is partial on exactly the given predicate.
	 * <p>
	 * PostgreSQL renders a stored index predicate through {@code pg_get_expr}, which normalises it to
	 * the parenthesised form of the expression it parsed — {@code (event_position > 0)} for
	 * {@code WHERE event_position > 0}, identically on 16, 17 and 18. Comparing against that is what
	 * keeps the predicate in the DDL and the predicate in the statements (see
	 * {@link #GLOBAL_ORDER_ADMISSION}) from drifting apart: they only admit each other while they are
	 * the same expression.
	 */
	private void checkPartialIndex ( Connection connection, String indexName, String predicate ) throws SQLException {
		LOGGER.debug("Checking partial index: {}", indexName);

		String sql = """
			SELECT pg_get_expr(i.indpred, i.indrelid)
			FROM pg_index i
			JOIN pg_class c ON c.oid = i.indexrelid
			JOIN pg_namespace n ON n.oid = c.relnamespace
			WHERE n.nspname = current_schema() AND c.relname = ?
		""";

		try ( PreparedStatement stmt = connection.prepareStatement(sql) ) {
			stmt.setString(1, indexName);
			try ( ResultSet rs = stmt.executeQuery() ) {
				if ( !rs.next() ) {
					throw new EventStorageException(
						("Required index '%s' does not exist. Migrate the database with: " + ORDER_INDEX_MIGRATION)
							.formatted(indexName, prefix));
				}
				String found = rs.getString(1);
				String expected = "(%s)".formatted(predicate);
				if ( !expected.equals(found) ) {
					throw new EventStorageException(
						("Index '%s' must be partial on '%s', and is %s. Without that predicate no statement the "
						+ "store issues is admitted to it, so it is maintained and never used. Migrate the database "
						+ "with: " + ORDER_INDEX_MIGRATION)
							.formatted(indexName, expected, found == null ? "on every row" : "on '" + found + "'", prefix));
				}
			}
		}
	}

	/**
	 * Checks that an index a later release replaced is gone; see {@link #checkOrderIndexes}.
	 */
	private void checkIndexAbsent ( Connection connection, String indexName ) throws SQLException {
		LOGGER.debug("Checking that superseded index is absent: {}", indexName);

		String sql = """
			SELECT EXISTS (
				SELECT FROM pg_indexes
				WHERE schemaname = current_schema()
				AND indexname = ?
			)
		""";

		try ( PreparedStatement stmt = connection.prepareStatement(sql) ) {
			stmt.setString(1, indexName);
			try ( ResultSet rs = stmt.executeQuery() ) {
				if ( rs.next() && rs.getBoolean(1) ) {
					throw new EventStorageException(
						("Index '%s' indexes the (event_tx, event_position) order on every row, and a read scoped to "
						+ "one stream or one context walks it and filters instead of entering its own index -- "
						+ "unboundedly, as the streams around it grow. It has been replaced; drop it. Migrate the "
						+ "database with: " + ORDER_INDEX_MIGRATION)
							.formatted(indexName, prefix));
				}
			}
		}
	}
	
	/**
	 * Starts the LISTEN/NOTIFY monitor threads, waiting up to
	 * {@link PostgresEventStorage.Builder#DEFAULT_NOTIFICATION_STARTUP_TIMEOUT} for both to register
	 * their listener.
	 *
	 * @throws IllegalStateException if this storage has been stopped
	 * @throws EventStorageException if LISTEN/NOTIFY is not established in time
	 * @see #start(Duration)
	 */
	void start ( ) {
		start(PostgresEventStorage.Builder.DEFAULT_NOTIFICATION_STARTUP_TIMEOUT);
	}

	/**
	 * Starts the LISTEN/NOTIFY monitor threads and waits, <em>for a bounded time</em>, until both have
	 * registered their listener — failing if they do not.
	 * <p>
	 * Called by {@link PostgresEventStorage.Builder#build()}; a storage handed to application code is
	 * always already started, with its notifications working. A stopped storage is terminal and cannot be
	 * started again.
	 * <p>
	 * The wait is bounded because a monitor that cannot reach the database does not fail — it retries with
	 * backoff, forever, by design. Waiting on it without a deadline made an unreachable database hang
	 * application startup with no exception, no timeout and nothing logged above DEBUG. The deadline covers
	 * both monitors together, not each in turn.
	 * <p>
	 * On expiry this storage is closed and an {@link EventStorageException} is thrown. Starting anyway
	 * would be starting an event-sourced application that is not told when events are appended: its
	 * subscribers are never woken and its read models advance only when something happens to run a
	 * projection, so it serves stale data with nothing in its own logs to say so. That is worse than not
	 * starting, and it is not a state to be silently in — which is why there is no mode for it. Closing
	 * rather than merely throwing matters too: the two monitor threads started here would otherwise go on
	 * retrying behind a storage the caller never received.
	 *
	 * @param timeout how long to wait in total; {@code null} means {@link PostgresEventStorage.Builder#DEFAULT_NOTIFICATION_STARTUP_TIMEOUT}
	 * @throws IllegalStateException if this storage has been stopped
	 * @throws EventStorageException if the wait expires, or if the calling thread is interrupted while
	 *                               waiting; in both cases this storage has been closed
	 */
	void start ( Duration timeout ) {
		if ( stopped.get() ) {
			throw new IllegalStateException("event storage '%s' has been stopped and cannot be started again".formatted(name));
		}
		Duration effectiveTimeout = timeout == null ? PostgresEventStorage.Builder.DEFAULT_NOTIFICATION_STARTUP_TIMEOUT : timeout;

		// before the monitors, on a connection that is returned before they take theirs. The other order
		// -- monitors first, then this check -- deadlocks on a shared pool: each monitor holds its
		// connection for the life of the storage, so several stores starting on one DataSource (per-prefix
		// tenants; the concurrent-ENSURE test's eight instances on a ten-connection pool) can fill the pool
		// with monitors and leave every check waiting for a connection none of them will release
		try {
			verifyClusterIsAheadOfHistory();
			if ( shreddableValuePlacement == ShreddableValuePlacement.DETACHED ) {
				requireDetachedValuesTable();
			}
		} catch ( RuntimeException e ) {
			close();
			throw e;
		}

		this.eventMonitorReady = new CountDownLatch(1);
		this.bookmarkMonitorReady = new CountDownLatch(1);
		this.executorService.execute(new NewEventsAppendedMonitor("event-append-listener/" + name, listeners, monitoringDataSource, eventMonitorReady));
		this.executorService.execute(new BookmarkPlacedMonitor("bookmark-listener/" + name, listeners, monitoringDataSource, bookmarkMonitorReady));

		boolean ready;
		try {
			ready = awaitMonitorsReady(effectiveTimeout);
		} catch (InterruptedException e) {
			// an interrupt here means the application is going away mid-startup. Returning normally would
			// hand back a storage nobody can tell is unstarted, with two monitor threads still retrying
			// behind it, so wind them up and say what happened
			Thread.currentThread().interrupt();
			close();
			throw new EventStorageException("interrupted while starting event storage '%s'".formatted(name), e);
		}

		if ( ready ) {
			observer.storageStarted(name);
			return;
		}

		close();
		throw new EventStorageException(
			("event storage '%s' could not establish LISTEN/NOTIFY within %dms. Without it nothing wakes a "
			+ "subscriber: appends and bookmark placements would not reach projections, which would then "
			+ "advance only when explicitly run. Check the monitoring DataSource — it may be configured "
			+ "separately from the main one, since LISTEN/NOTIFY does not survive a transaction pooler, so a "
			+ "deployment can have a working pooled connection and an unreachable direct one.")
				.formatted(name, effectiveTimeout.toMillis()));
	}

	/**
	 * The statement behind {@link #verifyClusterIsAheadOfHistory()}: the newest stored event in the
	 * {@code (event_tx, event_position)} order — the one every read orders by — with its transaction id
	 * beside the next one this cluster will assign.
	 * <p>
	 * A stored transaction id at or above {@code pg_snapshot_xmax(pg_current_snapshot())} is one this
	 * cluster has never handed out, which no append can produce: it is the signature of events restored
	 * <em>logically</em> — {@code pg_dump}/{@code pg_restore}, a copied table — into a cluster whose
	 * counter is younger than the data. {@code xmax} rather than {@code pg_current_xact_id()} because the
	 * latter assigns an id to the checking connection, and a startup check must not be the writing
	 * transaction the visibility notes warn about.
	 * <p>
	 * One row answers the question for the whole store. The head of a stream is its newest event in the
	 * {@code (event_tx, event_position)} order and every event belongs to one stream, so the highest
	 * {@code event_tx} among the stream heads is the highest {@code event_tx} in the table, and that is
	 * the row {@code idx_events_global_order} — the global order — hands over from its last leaf: one
	 * probe, whatever the store holds and however its streams are laid out. The
	 * {@code event_tx::xid8} in the ORDER BY is load-bearing: the select list renders the column as
	 * text, and a bare {@code event_tx} there would resolve to that output column and sort the text —
	 * a scan with a top-N sort in place of the index walk. The natural alternative — enumerating the
	 * streams with a recursive loose-index walk over {@code idx_events_stream_position} and probing
	 * each head — is exact too, but it is a probe per stream, and on the per-entity layout the
	 * benchmarks recommend that is one probe per entity on every start: 200.000 streams measure
	 * ~2.6s against ~0.4ms for this statement, and a store with millions of entities would spend
	 * tens of seconds of every boot on a once-in-a-deployment mistake. Reading the newest row by
	 * <em>position</em> instead would be a probe too and is wrong: the moment something is appended to
	 * the restored store, that row is the new, low-tx event, and the restored history above the
	 * counter is invisible to it — which is precisely the state to keep reporting. The one cost of
	 * the global order is that a database not yet carrying {@code idx_events_global_order} answers this
	 * with a scan of the table; {@code ENSURE} creates the index on the next start and {@code VALIDATE}
	 * reports it missing, so only a {@code NONE} deployment that has skipped the migration pays that, on
	 * a database where every wildcard read already does. This statement carries
	 * {@link #GLOBAL_ORDER_ADMISSION} for the same reason every other read that binds no stream column
	 * does: without it the index is closed to the statement.
	 * <p>
	 * Deliberately <em>not</em> behind the {@code pg_snapshot_xmin} barrier: the row it looks for is
	 * exactly the one that barrier withholds. Package-private so the module's tests can pin its shape.
	 */
	static String clusterAheadOfHistorySql ( String prefix ) {
		return """
			SELECT event_tx::text AS highest_tx,
			       pg_snapshot_xmax(pg_current_snapshot())::text AS next_tx,
			       event_tx >= pg_snapshot_xmax(pg_current_snapshot()) AS ahead
			FROM %sevents
			WHERE %s
			ORDER BY event_tx::xid8 DESC, event_position DESC
			LIMIT 1
			""".formatted(prefix, GLOBAL_ORDER_ADMISSION);
	}

	/**
	 * The statement behind the error {@link #verifyClusterIsAheadOfHistory()} throws: how much of the
	 * store sits at or above the transaction id it is given — the cluster's next id, as the probe
	 * observed it, so that the two statements agree on the boundary. A range walk over
	 * {@code idx_events_global_order} from that id to the end, so it costs what the restored history
	 * costs, and it runs only on the failure path: a boot that is going to be refused can afford to
	 * say how many events and streams are affected, and every ordinary boot pays nothing for it.
	 * Package-private so the module's tests can pin its shape.
	 */
	static String historyAheadOfClusterDetailSql ( String prefix ) {
		return """
			SELECT count(*) AS events_ahead,
			       count(DISTINCT (stream_context, stream_purpose)) AS streams_ahead
			FROM %sevents
			WHERE event_tx >= ?::xid8 AND %s
			""".formatted(prefix, GLOBAL_ORDER_ADMISSION);
	}

	/**
	 * Refuses to start on a store whose events carry transaction ids this cluster has not assigned yet.
	 * <p>
	 * Ordering here is the {@code (event_tx, event_position)} tuple and every read sits behind
	 * {@code event_tx < pg_snapshot_xmin(...)}, so a history restored logically into a younger cluster
	 * fails in two silent ways at once: the restored events sit above the barrier and every query,
	 * {@link #head}, every projection and every DCB check reads an empty store while {@code SELECT
	 * count(*)} shows the rows; and the first append lands with a transaction id below all of history,
	 * ordered before it for every reader — a bookmark at the old head is then ahead of everything new, and
	 * a lock check whose reference is in history sees nothing after it. Nothing fails, nothing is logged,
	 * and the counter catching up with the data is years away. That is worse than not starting, and it is
	 * cheapest to catch on the first start after the restore, before anything has been appended below the
	 * history — so this runs whatever the {@link DatabaseInitMode}, {@code NONE} included, since that is
	 * the production mode and the one that touches nothing else first. The remedies are named in the
	 * error: a physical backup, {@code pg_resetwal} on the stopped cluster, or an import into a fresh
	 * store; the module README's "Backup and restore" carries the reasoning.
	 * <p>
	 * One index probe on every start ({@link #clusterAheadOfHistorySql}); the count of affected events
	 * and streams the error carries is a second statement, run only once the probe has found the store
	 * ahead of the cluster ({@link #historyAheadOfClusterDetailSql}).
	 * <p>
	 * Runs before the monitors are started, so its connection is back in the pool before they take
	 * theirs — see {@link #start(Duration)} for why the other order deadlocks on a shared pool. One
	 * consequence: under {@code NONE} this is the first thing {@code start()} asks the database, so an
	 * unreachable main DataSource fails here, within the pool's connection timeout and naming the
	 * database, rather than on the notification deadline.
	 *
	 * @throws EventStorageException if the newest stored event is at or above the cluster's next
	 *                               transaction id, or if the check cannot be run — a database that
	 *                               cannot be reached included
	 */
	private void verifyClusterIsAheadOfHistory ( ) {
		try ( Connection readConnection = dataSource.getConnection() ) {
			readConnection.setAutoCommit(true);
			String highestTx;
			String nextTx;
			try ( PreparedStatement stmt = readConnection.prepareStatement(clusterAheadOfHistorySql(prefix));
			      ResultSet rs = stmt.executeQuery() ) {
				if ( !rs.next() ) {
					return; // an empty store
				}
				if ( !rs.getBoolean("ahead") ) {
					return;
				}
				highestTx = rs.getString("highest_tx");
				nextTx = rs.getString("next_tx");
			}
			long eventsAhead = 1;
			long streamsAhead = 1;
			try ( PreparedStatement stmt = readConnection.prepareStatement(historyAheadOfClusterDetailSql(prefix)) ) {
				stmt.setString(1, nextTx);
				try ( ResultSet rs = stmt.executeQuery() ) {
					if ( rs.next() ) {
						eventsAhead = Math.max(1, rs.getLong("events_ahead"));
						streamsAhead = Math.max(1, rs.getLong("streams_ahead"));
					}
				}
			}
			throw new EventStorageException(
				("event storage '%s' holds events whose transaction id (up to %s, on %d event(s) across %d stream(s)) "
				+ "is at or above the next id this PostgreSQL cluster will assign (%s). No append can produce that: it "
				+ "is the signature of events restored logically (pg_dump/pg_restore, a copied table) into a "
				+ "cluster whose transaction counter is younger than the data. Started anyway, those events "
				+ "would sit above the visibility barrier and read as absent, and anything appended would be "
				+ "ordered before all of them. Either restore from a physical backup (pg_basebackup, WAL "
				+ "archive, a snapshot), which keeps the counter; or, if nothing has been appended yet, stop "
				+ "this cluster and move its counter past %s with pg_resetwal -x/-e; or copy the events into "
				+ "a fresh store with EventStoreImporter, which reassigns the ordering. See 'Backup and "
				+ "restore' in the postgres module README.")
					.formatted(name, highestTx, eventsAhead, streamsAhead, nextTx, highestTx));
		} catch ( SQLException e ) {
			throw new EventStorageException(
				("event storage '%s' could not read its newest event to verify that the cluster's transaction "
				+ "counter is ahead of its history: %s").formatted(name, e.getMessage()), e);
		}
	}

	/**
	 * Waits for both monitors to register their listener, in slices so that a concurrent {@link #close()}
	 * is noticed even under a generous timeout.
	 *
	 * @return {@code true} if both are listening, {@code false} if the deadline passed or the storage was
	 *         closed while waiting
	 */
	private boolean awaitMonitorsReady ( Duration timeout ) throws InterruptedException {
		long remainingMillis = Math.max(0, timeout.toMillis());
		for ( CountDownLatch latch : List.of(eventMonitorReady, bookmarkMonitorReady) ) {
			while ( latch.getCount() > 0 ) {
				if ( stopped.get() ) {
					return false;
				}
				if ( remainingMillis <= 0 ) {
					return false;
				}
				long slice = Math.min(START_POLL_SLICE_MILLIS, remainingMillis);
				if ( latch.await(slice, TimeUnit.MILLISECONDS) ) {
					break;
				}
				remainingMillis -= slice;
			}
		}
		// the latches are only the wake-up mechanism -- close() counts them down too, to release a caller
		// parked here -- so the verdict comes from the state the monitors actually publish
		return isNotificationsAvailable();
	}

	/**
	 * Closes this storage: stops the LISTEN/NOTIFY monitor threads, then closes the DataSources if —
	 * and only if — they were created by the builder rather than supplied by the caller.
	 * <p>
	 * Implements the contract on {@link EventStorage#close()}: idempotent, blocking until the monitor
	 * threads have actually finished and released their connections (typically within
	 * {@value #WAIT_FOR_NOTIFICATIONS_TIMEOUT}ms, bounded), terminal, and after it every operation on
	 * this storage throws {@link EventStorageClosedException}.
	 * <p>
	 * A caller who supplied the DataSource must close this storage <em>before</em> closing that pool.
	 * The other order leaves the monitors alive against a dead pool, where they cannot tell a closed
	 * pool from a database outage and will retry with backoff, logging as they go.
	 * <p>
	 * The listeners are dropped once the monitors have stopped — after, so that nothing is walking the
	 * list while it is emptied, and at all because they are held strongly: a closed storage that kept
	 * them would pin every stream ever subscribed to it, and every event store behind those streams.
	 */
	@Override
	public void close ( ) {
		boolean wasRunning = stopMonitors();
		listeners.clear();
		if ( wasRunning && ownsDataSources ) {
			closeDataSource(dataSource);
			if ( monitoringDataSource != dataSource ) {
				closeDataSource(monitoringDataSource);
			}
		}
		if ( wasRunning ) {
			// a stall ends with the storage, as its channels go down with it: a gauge must not keep
			// reporting one for a storage that is gone
			withheldNotifications = null;
			reportVisibilityStall(false);
			// after the monitors have stopped, so both channels have been reported down before this
			observer.storageClosed(name);
		}
	}

	private void closeDataSource ( DataSource dataSourceToClose ) {
		if ( dataSourceToClose instanceof AutoCloseable closeable ) {
			try {
				closeable.close();
			} catch (Exception e) {
				LOGGER.warn("failed to close the DataSource created for event storage '{}': {}", name, e.getMessage(), e);
			}
		}
	}

	/**
	 * Interrupts the monitor threads and waits for them to finish.
	 *
	 * @return {@code true} if this call was the one that stopped them, {@code false} if they were
	 *         already stopped
	 */
	private boolean stopMonitors ( ) {
		if ( !stopped.compareAndSet(false, true) ) {
			return false;
		}
		// release anyone still inside start(): the monitors they are waiting on have just been told to
		// stop and will never count these down themselves
		releaseStartLatches();
		eventMonitorListening.set(false);
		bookmarkMonitorListening.set(false);
		executorService.shutdown();
		try {
			// the monitors check the flag every WAIT_FOR_NOTIFICATIONS_TIMEOUT and wind themselves up
			// cleanly: UNLISTEN, then the connection goes back to the pool healthy
			if ( !executorService.awaitTermination(GRACEFUL_SHUTDOWN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) ) {
				// a monitor is stuck somewhere it cannot see the flag; interrupt it, accepting that this
				// breaks its connection under the driver and that the pool will say so
				LOGGER.debug("monitor threads of event storage '{}' did not stop on their own, interrupting them", name);
				executorService.shutdownNow();
				if ( !executorService.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS) ) {
					LOGGER.warn("monitor threads of event storage '{}' did not terminate within {}s", name, SHUTDOWN_TIMEOUT_SECONDS);
				}
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return true;
	}

	private void releaseStartLatches ( ) {
		CountDownLatch eventLatch = this.eventMonitorReady;
		if ( eventLatch != null ) {
			eventLatch.countDown();
		}
		CountDownLatch bookmarkLatch = this.bookmarkMonitorReady;
		if ( bookmarkLatch != null ) {
			bookmarkLatch.countDown();
		}
	}

	/**
	 * Throws if this storage has been closed. Called at the top of every operation, so that a closed
	 * storage fails immediately and locatably instead of half-working with dead notifications.
	 */
	private void checkNotClosed ( ) {
		if ( stopped.get() ) {
			throw new EventStorageClosedException("event storage '%s' is closed".formatted(name));
		}
	}

	@Override
	public List<StoredEvent> query(EventFilter filter, EventStreamId stream, EventReference after, EventReference notAfter, Limit limit, Direction direction ) {
		checkNotClosed();
		requireStream(stream);
		// Handle the case where the filter matches none - return empty stream
		if (filter.isMatchNone()) {
			return List.of();
		}

		List<Object> parameters = new ArrayList<>();
		String sql = querySql(filter, stream, after, notAfter, limit, direction, parameters);
		if ( sql == null ) {
			return List.of(); // every item's range is empty: nothing can match, so nothing is asked
		}

		try ( Connection readConnection = dataSource.getConnection() ) {
			readConnection.setAutoCommit(true);
			try (PreparedStatement stmt = readConnection.prepareStatement(sql)) {
				if ( !sharesItemBounds(filter) ) {
					// one branch per item: planned from its bound values on every execution, see perItemSql
					disableServerPreparation(stmt);
				}
				// Set parameters
				for (int i = 0; i < parameters.size(); i++) {
					stmt.setObject(i + 1, parameters.get(i));
				}
				
				List<StoredEvent> events = new ArrayList<>();
				try (ResultSet rs = stmt.executeQuery()) {
					while (rs.next()) {
						events.add(mapResultSetToEvent(rs));
					}
					if ( absoluteLimit != null && absoluteLimit.isSet() && events.size() > absoluteLimit.value() ) {
						throw new EventStorageException("query returned more results than the configured absolute limit of %d".formatted(absoluteLimit.value()));
					}
				}
				// handed up embedded, whichever form they are stored in: one lookup for the page, and none
				// for a page holding no detached value
				return Collections.unmodifiableList(withDetachedValuesEmbedded(readConnection, events));
			}
		} catch (SQLException e) {
			throw new EventStorageException("Failed to query events", e);
		}
	}

	/**
	 * The statement behind {@link #query}, with the values it binds collected into {@code parameters} in
	 * the order the placeholders take them, or {@code null} when the bounds leave nothing to read.
	 * <p>
	 * Two shapes, chosen by the filter:
	 * <ul>
	 *   <li><b>Every item has the same bounds</b> — which is every filter without item bounds — and the
	 *       statement is the one statement it has always been ({@link #sharedBoundsSql}): the bounds are
	 *       conjoined at the top level, where they are index start conditions.</li>
	 *   <li><b>The items' bounds differ</b>, and every item gets an ordered branch of its own
	 *       ({@link #perItemSql}).</li>
	 * </ul>
	 * <p>
	 * Package-private, not private: {@code PostgresGlobalOrderIndexTest},
	 * {@code PostgresOrderIndexAdmissionTest} and {@code PostgresItemBoundsPlanTest} build an
	 * {@code EXPLAIN} around what this produces, so that the plans they pin are the store's own read
	 * statement rather than a copy of it kept in step by hand. The scope this is given decides which
	 * order index the statement is admitted to; see {@link #addStreamScope} and
	 * {@link #GLOBAL_ORDER_ADMISSION}.
	 */
	String querySql ( EventFilter filter, EventStreamId stream, EventReference after, EventReference notAfter,
			Limit limit, Direction direction, List<Object> parameters ) {
		return sharesItemBounds(filter)
				? sharedBoundsSql(filter, stream, after, notAfter, limit, direction, parameters)
				: perItemSql(filter, stream, after, notAfter, limit, direction, parameters);
	}

	/**
	 * Whether every item of the filter carries the same bounds, so they can be applied once, to the
	 * whole statement. A match-all filter has no items, and so no bounds.
	 */
	static boolean sharesItemBounds ( EventFilter filter ) {
		if ( filter.isMatchAll() || filter.items().size() < 2 ) {
			return true;
		}
		EventFilterItem first = filter.items().getFirst();
		return filter.items().stream().allMatch(item -> Objects.equals(item.after(), first.after()) && Objects.equals(item.until(), first.until()));
	}

	/**
	 * One statement, every bound conjoined at the top level: the read bound, the cursor and the bounds
	 * the items share. Each lands where {@link #appendTupleBoundary} explains it has to be, as an index
	 * start condition, and the items' types and tags form one disjunction beside them.
	 */
	private String sharedBoundsSql ( EventFilter filter, EventStreamId stream, EventReference after, EventReference notAfter,
			Limit limit, Direction direction, List<Object> parameters ) {

		EventFilterItem shared = filter.isMatchAll() || filter.items().isEmpty() ? null : filter.items().getFirst();
		Range range = Range.of(shared, after, notAfter, direction);
		if ( range.isEmpty() ) {
			return null;
		}

		StringBuilder sqlBuilder = new StringBuilder();
		sqlBuilder.append(
			"""
				SELECT event_position, event_tx::text, event_id, stream_context, stream_purpose, event_type, event_timestamp, event_data, event_tags, idempotency_key
				FROM %sevents
				WHERE event_tx < pg_snapshot_xmin(pg_current_snapshot())
			""".formatted(prefix)
			);
		// pg_snapshot_xmin(pg_current_snapshot()) makes sure we don't read data committed by transaction that were started
		// after ones that are still running (race condition which would drop some events otherwise)
		// great insight found in the blogpost by Oskar Dudycz (https://event-driven.io/en/ordering_in_postgres_outbox/)

		// the cursor (exclusive), the read bound and the shared item bounds
		range.appendTo(this, sqlBuilder, parameters);

		// Add stream filtering: a wildcard component binds nothing, so the wildcard stream reads the whole table
		addStreamScope(sqlBuilder, parameters, stream);

		// Add EventFilter filtering (event types and tags; the bounds are above)
		if (!filter.isMatchAll()) {
			addEventFilterFiltering(sqlBuilder, parameters, filter, false);
		}

		// Order by position
		if ( direction == Direction.BACKWARD ) {
			sqlBuilder.append(" ORDER BY event_tx::xid8 DESC, event_position DESC");
		} else {
			sqlBuilder.append(" ORDER BY event_tx::xid8, event_position ");

		}

		Limit effectiveLimit = effectiveLimit(limit);

		// Add limit if specified
		if (effectiveLimit != null && effectiveLimit.isSet()) {
			sqlBuilder.append(" LIMIT ? OFFSET 0");
			parameters.add(effectiveLimit.value());
		}

		return sqlBuilder.toString();
	}

	/**
	 * One ordered branch per item, merged in order: the shape for a filter whose items carry different
	 * bounds.
	 * <pre>
	 * SELECT e.… FROM (
	 *     SELECT DISTINCT event_tx, event_position FROM (
	 *         (SELECT event_tx, event_position FROM events WHERE &lt;item 1's range&gt; AND &lt;item 1&gt; ORDER BY … LIMIT n)
	 *         UNION ALL
	 *         (SELECT event_tx, event_position FROM events WHERE &lt;item 2's range&gt; AND &lt;item 2&gt; ORDER BY … LIMIT n)
	 *     ) u ORDER BY … LIMIT n
	 * ) p JOIN events e ON e.event_position = p.event_position ORDER BY …
	 * </pre>
	 * <p>
	 * <b>Why a branch per item.</b> A range inside a disjunction is no index start condition, so the
	 * single-statement form — every item's range inside its own OR group — leaves PostgreSQL the choice
	 * between walking the stream from the widest of the ranges and filtering every row, and collecting
	 * every row of every item and sorting them. Measured on a million-event stream, an item bounded to
	 * the first 5% beside a broad item bounded to the last 10%: the walk discarded 905.792 rows to return
	 * 500, about half a second, on 16, 17 and 18 alike. Each branch here is an ordered read of its own
	 * range, which PostgreSQL starts at the range's lower bound and stops at its limit — 4 to 5 ms on
	 * the same corpus. An event matching two items comes out of two branches, and {@code DISTINCT}
	 * keeps it once; the payloads are fetched afterwards, by position, for the page alone. A branch
	 * whose range is empty is left out, and a statement left with none is not issued ({@code null}).
	 * <p>
	 * <b>Planned on every execution.</b> The caller keeps the statement off the plan cache
	 * ({@link #disableServerPreparation}): a generic plan cannot know how narrow each branch's range is,
	 * and for a branch over a broad tag it collects every row carrying the tag and sorts them — about
	 * 100 ms on that corpus, against 5 planned from the values. Planning costs about half a millisecond,
	 * paid only by a filter whose items differ in their bounds.
	 */
	private String perItemSql ( EventFilter filter, EventStreamId stream, EventReference after, EventReference notAfter,
			Limit limit, Direction direction, List<Object> parameters ) {

		String order = direction == Direction.BACKWARD ? " DESC" : "";
		Limit effectiveLimit = effectiveLimit(limit);
		boolean limited = effectiveLimit != null && effectiveLimit.isSet();

		List<String> branches = new ArrayList<>();
		for ( EventFilterItem item : filter.items() ) {
			Range range = Range.of(item, after, notAfter, direction);
			if ( range.isEmpty() ) {
				continue;
			}
			StringBuilder branch = new StringBuilder();
			branch.append("(SELECT event_tx, event_position FROM %sevents WHERE event_tx < pg_snapshot_xmin(pg_current_snapshot())".formatted(prefix));
			range.appendTo(this, branch, parameters);
			addStreamScope(branch, parameters, stream);
			branch.append(" AND ").append(itemCondition(item, parameters, false));
			branch.append(" ORDER BY event_tx").append(order).append(", event_position").append(order);
			if ( limited ) {
				branch.append(" LIMIT ?");
				parameters.add(effectiveLimit.value());
			}
			branch.append(")");
			branches.add(branch.toString());
		}
		if ( branches.isEmpty() ) {
			return null;
		}

		StringBuilder sqlBuilder = new StringBuilder();
		sqlBuilder.append("SELECT e.event_position, e.event_tx::text, e.event_id, e.stream_context, e.stream_purpose, e.event_type,"
				+ " e.event_timestamp, e.event_data, e.event_tags, e.idempotency_key FROM (SELECT DISTINCT event_tx, event_position FROM (");
		sqlBuilder.append(String.join(" UNION ALL ", branches));
		sqlBuilder.append(") u ORDER BY event_tx").append(order).append(", event_position").append(order);
		if ( limited ) {
			sqlBuilder.append(" LIMIT ?");
			parameters.add(effectiveLimit.value());
		}
		sqlBuilder.append(") p JOIN %sevents e ON e.event_position = p.event_position".formatted(prefix));
		sqlBuilder.append(" ORDER BY e.event_tx").append(order).append(", e.event_position").append(order);
		return sqlBuilder.toString();
	}

	/**
	 * The part of the log one read covers, as the bounds a statement conjoins: an exclusive lower
	 * bound, an exclusive upper bound (a backward cursor) and an inclusive upper bound.
	 * <p>
	 * A forward cursor and an item's {@code after} are both exclusive lower bounds, so only the later
	 * of the two is written — one row comparison, which is what the index can start at. The read bound
	 * and an item's {@code until} are both inclusive upper bounds, and the earlier is written. A
	 * backward cursor stays as it is: it is an upper bound of a different kind.
	 */
	private record Range ( EventReference lower, EventReference before, EventReference upper ) {

		static Range of ( EventFilterItem item, EventReference cursor, EventReference notAfter, Direction direction ) {
			EventReference lower = item == null ? null : item.after();
			EventReference upper = earlier(notAfter, item == null ? null : item.until());
			EventReference before = null;
			if ( direction == Direction.FORWARD ) {
				lower = later(lower, cursor);
			} else {
				before = cursor;
			}
			return new Range(lower, before, upper);
		}

		/**
		 * Whether nothing can lie in this range: an upper bound at or before the lower one.
		 */
		boolean isEmpty ( ) {
			if ( lower == null ) {
				return false;
			}
			return ( upper != null && !upper.storedEventHappenedAfter(lower) )
					|| ( before != null && !before.storedEventHappenedAfter(lower) );
		}

		void appendTo ( PostgresEventStorageImpl storage, StringBuilder sqlBuilder, List<Object> parameters ) {
			if ( lower != null ) {
				storage.addCursorBoundary(sqlBuilder, parameters, lower, Direction.FORWARD);
			}
			if ( before != null ) {
				storage.addCursorBoundary(sqlBuilder, parameters, before, Direction.BACKWARD);
			}
			storage.addUntilBoundary(sqlBuilder, parameters, upper);
		}

		private static EventReference later ( EventReference a, EventReference b ) {
			if ( a == null ) return b;
			if ( b == null ) return a;
			return b.storedEventHappenedAfter(a) ? b : a;
		}

		private static EventReference earlier ( EventReference a, EventReference b ) {
			if ( a == null ) return b;
			if ( b == null ) return a;
			return a.storedEventHappenedAfter(b) ? b : a;
		}
	}

	/**
	 * Appends the exclusive cursor of a statement being built: "strictly after the given reference"
	 * going forward, "strictly before it" going backward.
	 * <p>
	 * The comparison is over the {@code (tx, position)} tuple, because that is the order events are
	 * read in — {@code ORDER BY event_tx, event_position}, matching
	 * {@link EventReference#happenedAfter(EventReference)}. Comparing on {@code event_position} alone
	 * would be a different order, and the two genuinely disagree: {@code event_position} comes from a
	 * sequence at insert time while {@code event_tx} defaults to {@code pg_current_xact_id()}, and the
	 * two are assigned independently, so a transaction can carry a lower position and a higher tx than
	 * one that committed before it.
	 * <p>
	 * That matters most for the optimistic-locking check, where the cursor is the caller's expected
	 * last event and anything after it that matches the filter is a new relevant fact. On a
	 * position-only comparison such an event is invisible to the check while every reader sorts it
	 * after the reference, so the append succeeds against a history the store does not agree with —
	 * silently, which is the worst way for a consistency boundary to fail. The read path's
	 * {@code pg_snapshot_xmin} barrier makes that reachable rather than theoretical: it deliberately
	 * withholds an event whose transaction is still in flight, so a reader legitimately takes a
	 * reference with a higher position than an event that becomes visible, and sorts later, moments
	 * afterwards.
	 * <p>
	 * <em>How</em> that tuple comparison is spelled is a separate question from what it means, and the
	 * planner cares about it a great deal: see {@link #appendTupleBoundary}.
	 * <p>
	 * The {@code index} part of an {@link EventReference} has no column, exactly as in
	 * {@link #addUntilBoundary}: it distinguishes sub-events an upcaster produced from one stored
	 * event. Two sub-events of the <em>same</em> stored event are therefore indistinguishable here —
	 * narrow, since they come from one atomic append, and on the read path {@code EventStoreImpl}
	 * re-applies the exact filter after upcasting.
	 *
	 * @param sqlBuilder the statement being built
	 * @param parameters the parameter list being built alongside it
	 * @param after the reference to seek past, or null for no cursor (in which case nothing is appended)
	 * @param direction which side of the reference to keep
	 */
	// package-private, not private: PostgresCursorBoundaryTest builds an EXPLAIN around the predicate
	// this produces, so that the plan it asserts on is the store's own SQL and not a copy.
	void addCursorBoundary(StringBuilder sqlBuilder, List<Object> parameters, EventReference after, Direction direction) {
		if ( after == null ) {
			return;
		}
		appendTupleBoundary(sqlBuilder, parameters, after,
				direction == Direction.FORWARD ? ">" : "<");
	}

	/**
	 * Appends one {@code (event_tx, event_position)} comparison, as a SQL <em>row constructor
	 * comparison</em> rather than as the lexicographic expansion it is equivalent to.
	 *
	 * <p><b>The two are the same predicate and not the same plan.</b> SQL defines
	 * {@code (a, b) > (x, y)} as exactly {@code a > x OR (a = x AND b > y)}, so nothing about what a
	 * boundary <em>means</em> depends on which is written. What does depend on it is whether PostgreSQL
	 * can use it: a boundary is nearly always conjoined with {@code stream_context = ? AND
	 * stream_purpose = ?}, and {@code idx_events_stream_position} is {@code (stream_context,
	 * stream_purpose, event_tx, event_position)}. With the leading two columns pinned by equality, a row
	 * comparison over the trailing two becomes an index <em>start condition</em> — descend once to the
	 * cursor and walk the leaves in order — so a page costs what the page returns. A disjunction is not
	 * a start condition, and lands in a {@code Filter} instead.
	 *
	 * <p><b>Measured, on a 100.000-event corpus with the cursor at the midpoint</b> (PG18, one page of
	 * 500). The expansion still used the index, but only for the stream columns, and then discarded
	 * every event before the cursor to reach page one:
	 * <pre>
	 * expansion:      Filter: ((event_tx &gt; …) OR (event_tx = … AND event_position &gt; …))
	 *                 Rows Removed by Filter: 27500   Buffers: 1295   Execution Time: 3.344 ms
	 * row comparison: Index Cond: (… AND (ROW(event_tx, event_position) &gt; ROW(…)))
	 *                 Rows Removed by Filter: none    Buffers:   27   Execution Time: 0.165 ms
	 * </pre>
	 * The cost of the expansion is proportional to how deep the cursor already sits rather than to the
	 * page size, which is the wrong shape for the way {@code Projector} pages — so the gap widens with
	 * every page of a replay. End to end that was 2.9x on a five-page cursor walk and 2.0x on a
	 * projector run, with the shapes that carry no boundary unmoved.
	 *
	 * <p><b>The DCB check depends on the same property</b>, which is a separate question from the read
	 * path and was not what this was for: a cursor-bearing check carries this boundary as the start
	 * condition of its ordered probe (see {@code append}), so the probe's cost being "events after the
	 * cursor" rather than "cursor depth" rests on the row comparison being an index start condition
	 * exactly as it does here.
	 *
	 * @param sqlBuilder the statement being built
	 * @param parameters the parameter list being built alongside it
	 * @param boundary the reference the tuple is compared against
	 * @param comparison the SQL operator, one of {@code >}, {@code <} or {@code <=}
	 */
	private void appendTupleBoundary(StringBuilder sqlBuilder, List<Object> parameters,
			EventReference boundary, String comparison) {
		sqlBuilder.append(" AND (event_tx, event_position) ").append(comparison).append(" (?::xid8, ?)");
		parameters.add(Long.toUnsignedString(boundary.tx()));
		parameters.add(boundary.position());
	}

	/**
	 * Appends an inclusive upper bound to a statement being built: the read bound of a query, an item's
	 * {@code until}, or the earlier of the two.
	 * <p>
	 * The bound is a matching criterion, not a traversal one: it is the inclusive upper bound over
	 * the same {@code (tx, position)} order the cursor uses, and it means the same thing whether the
	 * query runs forward or backward. Reading it as "traverse until you reach it" -- a lower bound when
	 * going backward -- returns the events on the wrong side of the boundary.
	 * <p>
	 * Comparing on {@code event_position} alone is not enough either. {@code event_tx} defaults to
	 * {@code pg_current_xact_id()}, assigned at a transaction's first write, while {@code event_position}
	 * comes from a sequence at insert time, so a transaction that wrote elsewhere first can carry a lower
	 * tx and a higher position. Ordering is by the tuple, so the boundary has to be too, or an event
	 * before the boundary is silently never fetched.
	 * <p>
	 * The {@code index} part of an {@link EventReference} has no column: it distinguishes sub-events an
	 * upcaster produced from one stored event. This predicate therefore stays a deliberate superset, and
	 * {@code EventStoreImpl} re-applies the exact filter after upcasting.
	 *
	 * @param sqlBuilder the statement being built
	 * @param parameters the parameter list being built alongside it
	 * @param until the boundary, or null for no boundary (in which case nothing is appended)
	 */
	// package-private for the same reason as addCursorBoundary.
	void addUntilBoundary(StringBuilder sqlBuilder, List<Object> parameters, EventReference until) {
		if ( until == null ) {
			return;
		}
		appendTupleBoundary(sqlBuilder, parameters, until, "<=");
	}

	/**
	 * Appends the disjunction of a filter's items: {@code AND (item OR item …)}, each item its types and
	 * its tags and, with {@code withItemBounds}, its own bounds.
	 * <p>
	 * A read leaves the bounds out, having applied them where they can be index start conditions — once
	 * for the statement when the items share them, once per branch when they do not. The consistency
	 * check keeps them in: its probe starts at the expected reference, and an item's bounds only narrow
	 * which rows after it count.
	 */
	private void addEventFilterFiltering(StringBuilder sqlBuilder, List<Object> parameters, EventFilter filter, boolean withItemBounds) {
		if (filter.items() == null || filter.items().isEmpty()) {
			return; // matchAll case is already handled
		}

		sqlBuilder.append(" AND (");
		boolean first = true;
		for (EventFilterItem item : filter.items()) {
			if (!first) {
				sqlBuilder.append(" OR ");
			}
			sqlBuilder.append(itemCondition(item, parameters, withItemBounds));
			first = false;
		}
		sqlBuilder.append(")");
	}

	/**
	 * One item as a parenthesised condition: {@code event_type IN (…)}, {@code event_tags @> ARRAY[…]}
	 * and, with {@code withBounds}, its own {@code after} and {@code until} as row comparisons.
	 */
	private String itemCondition ( EventFilterItem item, List<Object> parameters, boolean withBounds ) {
		List<String> conditions = new ArrayList<>(4);

		// Add event type filtering
		if (item.eventTypes() != null && !item.eventTypes().eventTypes().isEmpty()) {
			StringBuilder types = new StringBuilder("event_type IN (");
			Iterator<EventType> itTypes = item.eventTypes().eventTypes().iterator();
			for (int i = 0; i < item.eventTypes().eventTypes().size(); i++) {
				if (i > 0) types.append(", ");
				types.append("?");
				parameters.add(itTypes.next().name());
			}
			types.append(")");
			conditions.add(types.toString());
		}

		// Add tag filtering: all required tags must be present in the event's tags array
		if (item.tags() != null && !item.tags().tags().isEmpty()) {
			StringBuilder tags = new StringBuilder("event_tags @> ARRAY[");
			boolean firstTag = true;
			for (Tag tag : item.tags().tags()) {
				if (!firstTag) tags.append(", ");
				tags.append("?");
				parameters.add(tag.toString());
				firstTag = false;
			}
			tags.append("]::text[]");
			conditions.add(tags.toString());
		}

		if ( withBounds && item.after() != null ) {
			conditions.add("(event_tx, event_position) > (?::xid8, ?)");
			parameters.add(Long.toUnsignedString(item.after().tx()));
			parameters.add(item.after().position());
		}
		if ( withBounds && item.until() != null ) {
			conditions.add("(event_tx, event_position) <= (?::xid8, ?)");
			parameters.add(Long.toUnsignedString(item.until().tx()));
			parameters.add(item.until().position());
		}

		// An item without types, tags or bounds matches everything
		return conditions.isEmpty() ? "(1=1)" : "(" + String.join(" AND ", conditions) + ")";
	}
	
	/**
	 * Returns the per-row VALUES fragment used in the INSERT statement of {@link #append}.
	 * <p>
	 * Default (PG18+) emits {@code uuidv7()} server-side so no event_id parameter is bound.
	 * The legacy subclass overrides this together with {@link #bindEventIdParameter} to bind
	 * a Java-generated UUIDv7 via a {@code ?::uuid} placeholder.
	 * <p>
	 * Internal extension point — override only in version-gated subclasses in this package.
	 */
	protected String appendValuesRowFragment ( ) {
		return "(uuidv7(), ?, ?, ?, ?, ?::jsonb, ?) ";
	}

	/**
	 * Appends the event_id parameter for a single row in {@link #append} when needed.
	 * <p>
	 * Default (PG18+) is a no-op — the server generates the id via {@code uuidv7()}.
	 * The legacy subclass overrides this to add a Java-generated UUIDv7 to the parameter list.
	 * <p>
	 * Internal extension point — override only in version-gated subclasses in this package.
	 */
	protected void bindEventIdParameter ( List<Object> parameters ) {
		// no-op: server-side generation
	}

	/**
	 * Statement that serializes conditional appends; see {@link #appendLockKey}.
	 * <p>
	 * It has to be executed as a <em>statement of its own, before</em> the conditional INSERT. Under
	 * READ COMMITTED a statement fixes its snapshot when it starts executing, so folding the lock into
	 * the INSERT's {@code WHERE} would block with the stale snapshot already taken and the check would
	 * still miss the other appender's row — the same race, now with a lock in front of it that proves
	 * nothing.
	 */
	private static final String ACQUIRE_APPEND_LOCK = "SELECT pg_advisory_xact_lock(?)";

	/** SQLSTATE PostgreSQL reports when a wait for a lock outlives {@code lock_timeout} ({@code lock_not_available}) */
	private static final String LOCK_NOT_AVAILABLE_SQLSTATE = "55P03";

	/**
	 * Takes an advisory lock in the transaction open on {@code connection}, waiting at most
	 * {@link #lockTimeout()} for it. The lease requests take theirs this way; a conditional append
	 * sends the same two statements at the head of its own pipeline instead, so that its lock is not
	 * held across a round trip (see {@link #conditionalAppendStatement}).
	 * <p>
	 * The bound is {@code SET LOCAL lock_timeout}, sent in the same round trip as the lock statement:
	 * pgjdbc splits a statement string on {@code ;} and pipelines the parts behind one sync, so a
	 * bounded acquisition costs the wire what an unbounded one does. {@code SET LOCAL} rather than
	 * {@code SET} because the connection goes back to a pool, and a session-level setting would follow
	 * it to whatever runs on it next. It lasts until this transaction ends, so the statements behind
	 * the lock — the append's INSERT, the lease writes — run under the same bound, which they can only
	 * meet by waiting on DDL. The alternative — the driver's {@code options} connection property, or a
	 * {@code connectionInitSql} on the pool — would bound every statement of every caller sharing the
	 * pool, and only for pools this library builds.
	 * <p>
	 * A wait that outlives the bound fails the statement with SQLSTATE {@code 55P03} and aborts the
	 * transaction; the caller's catch rolls back and names it through {@link #isLockTimeout}.
	 */
	private void acquireAdvisoryLock ( Connection connection, String acquireStatement, long key ) throws SQLException {
		Duration timeout = lockTimeout;
		String statement = timeout.isZero()
				? acquireStatement
				: "SET LOCAL lock_timeout = '%dms'; %s".formatted(timeout.toMillis(), acquireStatement);
		try ( PreparedStatement lock = connection.prepareStatement(statement) ) {
			lock.setLong(1, key);
			lock.execute();
		}
	}

	/** whether a failure is a wait for a lock that outlived {@link #lockTimeout()}, by SQLSTATE, never by message text */
	private static boolean isLockTimeout ( SQLException e ) {
		return LOCK_NOT_AVAILABLE_SQLSTATE.equals(e.getSQLState());
	}

	/** the message of the {@link EventStorageException} that reports such a wait */
	private String lockTimedOut ( String operation, String lock ) {
		return ("%s waited %dms for %s without getting it; nothing was written. Another session holds the lock: "
				+ "one still running its own check, or one that has stalled (a paused process, a session the server "
				+ "has not yet noticed losing) -- pg_locks WHERE locktype = 'advisory', joined to pg_stat_activity, "
				+ "names it. Retry with backoff; raise the storage's lockTimeout only where a holder is legitimately "
				+ "this slow").formatted(operation, lockTimeout.toMillis(), lock);
	}

	/**
	 * How the conditional append states its DCB consistency check, and why it is not a setting.
	 *
	 * <p>The check asks one question — is there any event matching the boundary's filter after the
	 * expected reference — and PostgreSQL has two fundamentally different ways to answer it, billing
	 * in different currencies:
	 *
	 * <ul>
	 *   <li><b>Through the tag index</b> ({@code WHERE NOT EXISTS (SELECT 1 …)}): collect every event
	 *       the boundary's entity ever had and discard what is before the cursor. O(entity history),
	 *       however fresh the cursor — measured ~44 ms against a 17.000-event entity on a
	 *       ten-million-event store.</li>
	 *   <li><b>Forward from the cursor</b> ({@code WHERE (SELECT event_position … ORDER BY event_tx,
	 *       event_position LIMIT 1) IS NULL}): walk the stream's position btree from the cursor,
	 *       testing the filter per event, stopping at the first match. O(stream events after the
	 *       cursor) — near-free for a cursor read moments ago, unbounded for a criteria with no
	 *       cursor at all.</li>
	 * </ul>
	 *
	 * <p><b>Which is cheaper is stated by the criteria itself</b>, so the store derives the shape per
	 * append rather than exposing a mode: an expected reference present — the ordinary
	 * decide-then-append — takes the ordered probe, whose {@code ORDER BY … LIMIT 1} steers the
	 * planner to the position index entered at the cursor and whose <em>generic</em> plan is already
	 * that index walk, so the cached plan is stable and good. Which position index that is, is not left
	 * to the estimate: the check is scoped to one stream, so {@link #addStreamScope} admits it to
	 * {@code idx_events_stream_position} and to neither wider order index — without which the cached
	 * generic plan walks the global order forward from the reference and filters on the stream columns,
	 * measured at 56ms per append against 0.02ms on a store whose checked stream sits 300.000 events
	 * behind its neighbours (see {@link #GLOBAL_ORDER_ADMISSION}). An expected reference absent — the
	 * uniqueness pattern, "I decided on an empty boundary" — takes the {@code NOT EXISTS} form with
	 * server preparation disabled for that statement (see {@link #disableServerPreparation}), so it is
	 * planned from its bound values every time and answered by the tag index in sub-millisecond.
	 *
	 * <p><b>Why the no-cursor branch must never come from the plan cache.</b> A {@code NOT EXISTS} is
	 * priced by how soon a row is expected to turn up, while a DCB check expects <em>no rows</em>, so
	 * the estimated-cost comparison that admits cached generic plans is structurally wrong for this
	 * shape: measured at ten million events, the cached plan settles into a whole-table sequential
	 * scan (~1.16 s per append) while a 0.06 ms custom plan sits unused, and OR-ing a second fact
	 * into the filter makes the cached choice 14× worse instead of marginally so. Planned from its
	 * bound values, the same statement measures 2.42 ms/op — which is why the threshold is forced to
	 * zero rather than left to the driver's default.
	 *
	 * <p>Both shapes mean exactly the same thing: same predicates, same snapshot, same advisory lock,
	 * same {@code (event_tx, event_position)} tuple comparison — the compliance suite holds both
	 * branches and the routing between them to the boundary contract. The alternative — one uniform
	 * {@code NOT EXISTS} for every criteria — loses on every measured cursor-bearing workload at 5k,
	 * 100k and 10M events (5.5× on the canonical one-type-one-tag check at the large tier), pays the
	 * or-groups cliff above, and inherits the plan-cache instability (50–150% error bars where the
	 * probe's are under 10%): binding a tag value sends the planner to the tag index with the cursor
	 * demoted to a filter, so it collects the entity's whole history however fresh the cursor. The
	 * probe's one accepted cost is a cursor far behind the stream head — linear in the events since
	 * it (~0.2 µs per event) — which a decider avoids by re-reading its boundary before appending, as
	 * the decide-then-append cycle does anyway.
	 */
	private static boolean scanFromCursor ( AppendCriteria appendCriteria ) {
		return appendCriteria.expectedLastEventReference().isPresent();
	}

	/**
	 * Appends the DCB consistency check to a conditional append's {@code INSERT}, in the shape the
	 * criteria calls for; see {@link #scanFromCursor(AppendCriteria)} for which shape and why.
	 * <p>
	 * Both shapes carry identical predicates; they differ only in how they invite the planner to answer
	 * them. The subquery stays uncorrelated with {@code new_events} either way, which is what the
	 * argument about {@code RETURNING} order rests on.
	 */
	// package-private, not private: PostgresOrderIndexAdmissionTest builds an EXPLAIN around the check
	// this produces, so that the plan it pins is the store's own statement and not a copy of it.
	void addConsistencyCheck ( StringBuilder sqlBuilder, List<Object> parameters,
			AppendCriteria appendCriteria, EventStreamId streamId ) {

		boolean scanFromCursor = scanFromCursor(appendCriteria);

		// Now add the optimistic locking conditions
		sqlBuilder.append(scanFromCursor
				? """
				WHERE (
					SELECT event_position FROM %sevents
					WHERE 1=1 """.formatted(prefix)
				: """
				WHERE NOT EXISTS (
					SELECT 1 FROM %sevents
					WHERE 1=1 """.formatted(prefix));


		// Add stream filtering -- and with it the admission to this stream's own order index, and to
		// no wider one: see GLOBAL_ORDER_ADMISSION for what the cached generic plan does otherwise.
		addStreamScope(sqlBuilder, parameters, streamId);

		if ( appendCriteria.expectedLastEventReference().isPresent() ) {

			// Look for events after the expected last one, over the same (tx, position) order
			// readers see and EventReference.happenedAfter defines. See addCursorBoundary: on a
			// position-only comparison a committed event that every reader sorts after the
			// reference can carry a lower position, and the check would not see it.
			addCursorBoundary(sqlBuilder, parameters, appendCriteria.expectedLastEventReference().get(), Direction.FORWARD);
		}


		// Add EventFilter filtering for the consistency boundary
		EventFilter lockingFilter = appendCriteria.eventFilter();

		// A consistency boundary is whatever its EventFilter matches, item bounds included: an item
		// bounded until a reference matches nothing past it, so an event beyond it is not a new relevant
		// fact and must not raise a conflict. AppendCriteria has already left out every item bounded
		// at or before the expected reference; the bounds that remain go into their own OR group.
		if (!lockingFilter.isMatchAll()) {
			addEventFilterFiltering(sqlBuilder, parameters, lockingFilter, true);
		}

		// The ORDER BY is the (event_tx, event_position) tuple order every read and the cursor
		// comparison already use -- see scanFromCursor(AppendCriteria). A bare event_tx
		// resolves to the xid8 column here: unlike the read path, this select list carries no
		// text output column shadowing the name.
		sqlBuilder.append(scanFromCursor
				? " ORDER BY event_tx, event_position LIMIT 1) IS NULL "
				: ") ");
	}

	/**
	 * Keeps a statement off the plan cache, so PostgreSQL plans it from the values bound to it on every
	 * execution: a no-cursor consistency check, and a read whose filter items carry different bounds
	 * (see {@link #perItemSql}).
	 *
	 * <p>pgjdbc only makes a statement server-prepared after {@code prepareThreshold} executions
	 * (five by default), and a statement that never becomes server-prepared has no cached plan to be
	 * chosen for it — so threshold <b>0</b>, set through the driver, costs no round trip and, unlike a
	 * {@code SET LOCAL plan_cache_mode}, cannot reach any other statement sharing the connection. It
	 * is per statement text, so the cursor-bearing check on the same connection keeps its cached probe
	 * plan.
	 *
	 * <p><b>Best effort, and loud once if it fails.</b> A {@code DataSource} that is not pgjdbc, or a
	 * proxy that will not unwrap to it, leaves the statement on the server's custom-versus-generic
	 * choice — which is worth one WARN naming what could not be applied, and not worth failing an
	 * append over.
	 */
	private void disableServerPreparation ( PreparedStatement statement ) {
		try {
			statement.unwrap(org.postgresql.PGStatement.class).setPrepareThreshold(0);
		} catch ( SQLException | RuntimeException e ) {
			if ( preparationWarningLogged.compareAndSet(false, true) ) {
				LOGGER.warn("a statement that should be planned from its bound values (a no-cursor consistency"
						+ " check, or a read whose filter items carry different bounds) cannot say so, since"
						+ " this DataSource does not expose a PostgreSQL statement; PostgreSQL will keep"
						+ " choosing between its custom and generic plans", e);
			}
		}
	}

	/**
	 * Statement that serializes schema scripts; see {@link #executeSqlScripts} and {@link #schemaLockKey}.
	 * Textually identical to {@link #ACQUIRE_APPEND_LOCK} but kept separate: the two serialize different
	 * things and share only the fact that PostgreSQL spells the lock the same way.
	 */
	private static final String ACQUIRE_SCHEMA_LOCK = "SELECT pg_advisory_xact_lock(?)";

	/**
	 * Lock scope for schema scripts. Distinct from every stream scope — those are either
	 * {@link #ANY_STREAM_SCOPE} or {@code context + UNIT_SEPARATOR + purpose}, and a stream context
	 * cannot start with a NUL — so schema work never contends with appends. Derived from the prefix as
	 * well, like the append key, so two storages sharing a database but not a table do not block each
	 * other.
	 */
	private static final String SCHEMA_SCOPE = "\u0000schema";

	/** Lock scope used when an append is not confined to one fully specified stream. */
	private static final String ANY_STREAM_SCOPE = "\u0000any-stream";

	/**
	 * Lock scope prefix for lease operations; see {@link #leaseLockKey}. NUL-prefixed like
	 * {@link #SCHEMA_SCOPE}, so no stream scope can collide with it.
	 */
	private static final String LEASE_SCOPE = "\u0000lease";

	/**
	 * Statement that serializes the contenders for one lease; see {@link #leaseLockKey}. Textually the
	 * same lock statement as the append and schema ones, kept separate because it serializes a
	 * different thing.
	 */
	private static final String ACQUIRE_LEASE_LOCK = "SELECT pg_advisory_xact_lock(?)";

	/** Separates the parts of a lock scope, so that ("ab","c") and ("a","bc") cannot hash alike. */
	private static final char UNIT_SEPARATOR = '\u001F';

	/**
	 * Advisory lock key that makes the optimistic-locking check and the insert one indivisible step.
	 * <p>
	 * <b>Why a lock is needed at all.</b> The conditional append is an {@code INSERT … WHERE NOT EXISTS
	 * (…)}, and under PostgreSQL's default READ COMMITTED isolation two of them racing each other both
	 * evaluate {@code NOT EXISTS} against a snapshot taken before the other committed. Both find the
	 * boundary empty, both insert, both commit, and the consistency boundary the caller expressed is
	 * violated with nothing raised. The conflicting row is a <em>phantom</em> at the moment of the
	 * check, so no row-level lock can cover it — there is no row yet to lock.
	 * <p>
	 * <b>Why the key is the stream and not the filter.</b> Hashing the {@link AppendCriteria}'s filter
	 * would be finer grained and wrong: two filters that overlap without being equal (say tag {@code A}
	 * versus tags {@code A + B}) hash to different keys, so they would not exclude each other even
	 * though each one's write falls inside the other's boundary. The stream is the narrowest scope that
	 * provably contains every boundary an append can express, because the {@code NOT EXISTS} is itself
	 * confined to the stream. An append not confined to one fully specified stream can range over the
	 * whole table, so it falls back to a single storage-wide scope.
	 * <p>
	 * Only conditional appends take it. An {@link AppendCriteria#none()} append reads nothing, so it
	 * cannot observe a stale boundary, and a conditional append that misses it is still equivalent to
	 * the two having run in the order conditional-then-unconditional — a legitimate history. Leaving
	 * the unconditional path lock-free keeps bulk ingestion fully parallel.
	 * <p>
	 * The key is derived from the table prefix as well as the stream, so two storages sharing a
	 * database but not a table do not contend. Collisions are possible — the key is 64 bits of a digest
	 * and PostgreSQL's advisory lock space is global to the database — but they can only make two
	 * unrelated appends take turns, never let a real conflict through.
	 */
	long appendLockKey ( EventStreamId streamId ) {

		String scope = ANY_STREAM_SCOPE;
		if ( !streamId.isAnyContext() && !streamId.isAnyPurpose() ) {
			scope = streamId.context() + UNIT_SEPARATOR + streamId.purpose();
		}

		return advisoryLockKey(scope);
	}

	/**
	 * Advisory lock key that serializes the schema scripts of this prefix against each other; see
	 * {@link #executeSqlScripts} for what goes wrong without it.
	 * <p>
	 * It deliberately shares {@link #advisoryLockKey}'s derivation with {@link #appendLockKey}, on a
	 * scope no stream can produce, so schema work and appends never contend.
	 */
	private long schemaLockKey ( ) {
		return advisoryLockKey(SCHEMA_SCOPE);
	}

	/**
	 * Advisory lock key that serializes {@code requestLease}/{@code releaseLease} calls for one lease,
	 * so the expiry check and the takeover are one indivisible step: two contenders racing an expired
	 * lease cannot both read it as expired and both acquire it. Keyed per lease name, so contenders
	 * for different leases never take turns, and derived exactly like the append and schema keys —
	 * from a scope no stream can produce, so lease traffic never contends with an append, and never
	 * with an event query, which takes no lock at all.
	 * <p>
	 * Transaction-scoped ({@code pg_advisory_xact_lock}), held only for the few statements of one
	 * lease request — and a transaction that has only taken an advisory lock holds no transaction id,
	 * so a waiting contender does not pin {@code pg_snapshot_xmin} and cannot stall event visibility.
	 */
	long leaseLockKey ( String leaseName ) {
		return advisoryLockKey(LEASE_SCOPE + UNIT_SEPARATOR + leaseName);
	}

	/**
	 * Folds the table prefix and a scope into the 64-bit key {@code pg_advisory_xact_lock} takes.
	 * <p>
	 * Collisions are possible — 64 bits of a digest, and PostgreSQL's advisory lock space is global to
	 * the database — but they can only make two unrelated holders take turns, never let a real conflict
	 * through.
	 */
	private long advisoryLockKey ( String scope ) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256")
					.digest((prefix + UNIT_SEPARATOR + scope).getBytes(StandardCharsets.UTF_8));
			long key = 0;
			for ( int i = 0; i < Long.BYTES; i++ ) {
				key = (key << 8) | (digest[i] & 0xffL);
			}
			return key;
		} catch (NoSuchAlgorithmException e) {
			// SHA-256 is required of every JRE
			throw new EventStorageException("SHA-256 is unavailable, cannot derive an advisory lock key", e);
		}
	}

	/**
	 * Appends events, pairing each {@code RETURNING} row with the input event at the same index.
	 * <p>
	 * Nothing promises that order — {@code RETURNING} is not in the SQL standard, and PostgreSQL
	 * documents only "a row per row actually inserted". It holds because the consistency check below
	 * (whichever shape the criteria selects — see {@link #scanFromCursor(AppendCriteria)})
	 * is <em>uncorrelated</em>: it references the events table and bound parameters, never a column of
	 * {@code new_events}. PostgreSQL therefore evaluates it once as an InitPlan and applies it as a
	 * One-Time Filter over the VALUES list, and every node in that plan preserves order. Being
	 * all-or-nothing is also what makes the {@code storedEvents.size() != events.size()} check below a
	 * sound conflict detector — the statement inserts every row or none, never a subset.
	 * <p>
	 * Correlating that predicate with {@code new_events} would let the planner turn it into an
	 * anti-join, which reorders and would silently mispair every event with another's id and position.
	 * Note the rows would still carry ascending positions, since the reordering precedes the insert, so
	 * a defensive monotonicity check would not catch it.
	 * <p>
	 * {@code importEvents} keys on the id it supplied instead, because {@code ON CONFLICT} makes its
	 * result a subset of its input. That is not an option here: from PG18 the id comes from a
	 * server-side {@code uuidv7()}, and {@code RETURNING} cannot return a source-only ordinal to key on.
	 */
	@Override
	public List<StoredEvent> append(AppendCriteria appendCriteria, EventStreamId streamId, List<EventToStore> events) {
		checkNotClosed();
		requireStream(streamId);
		rejectRepeatedIdempotencyKeys(events);
		List<StoredEvent> storedEvents = new ArrayList<>();

		if ( events.size() != 0 ) {

			// The events as written: on a storage set to detach, each sealed value's ciphertext is taken out
			// of the payload and written to the detached values table by the same statement. The events
			// handed back keep the payload they were given, ciphertext embedded.
			List<EventToStore> toWrite = events;
			List<DetachedValue> detachedValues = new ArrayList<>();
			if ( shreddableValuePlacement == ShreddableValuePlacement.DETACHED ) {
				toWrite = new ArrayList<>(events.size());
				for ( EventToStore event : events ) {
					DetachedEvent detached = DetachedPayloads.detach(event);
					toWrite.add(detached.event());
					detachedValues.addAll(detached.values());
				}
			}

			// Build conditional insert with optimistic locking check
			StringBuilder sqlBuilder = new StringBuilder();
			sqlBuilder.append("INSERT INTO %sevents (event_id, idempotency_key, stream_context, stream_purpose, event_type, event_data, event_tags) SELECT * FROM ( VALUES ".formatted(prefix));
			String valuesRowFragment = appendValuesRowFragment();
			for ( int i = 0; i < events.size(); i++ ) {
				if ( i > 0 ) {
					sqlBuilder.append(", ");
				}
				sqlBuilder.append(valuesRowFragment);
			}
			// PostgreSQL made the alias optional for a FROM-clause subquery in 16, so it is not strictly
			// required at the current support floor. It is kept because omitting it is what made every
			// conditional append fail on 15 and older with "VALUES in FROM must have an alias" — the bug
			// that went unnoticed for as long as nothing ran below 17. Nothing references the alias; the
			// rows are consumed positionally by SELECT *.
			sqlBuilder.append(") AS new_events ");

			List<Object> parameters = new ArrayList<>();

			for ( EventToStore event: toWrite ) {

				bindEventIdParameter(parameters);

				// Add to-be-appended-event parameters first
				parameters.add(event.idempotencyKey());
				parameters.add(event.stream().context());
				parameters.add(event.stream().purpose());
				parameters.add(event.type().name());

				parameters.add(event.payload());

				// Convert tags to array
				// sized from the string set, not from tags(): a set sized larger than its contents leaves a
				// trailing null element, which would be written into the text[] column as a NULL tag
				String[] tagsArray = event.tags().toStrings().toArray(new String[0]);
				parameters.add(tagsArray);
			}

			// Both shapes carry identical predicates between these two fragments; they differ only in
			// how they invite the planner to answer them. The subquery stays uncorrelated with
			// new_events either way, which is what the RETURNING-order argument above rests on. The
			// shape is the criteria's own: a cursor gives the ordered probe a place to start; without
			// one the probe would walk the whole stream, and the tag path answers instantly -- provided
			// it is planned from the bound values, which disableServerPreparation below sees to.
			boolean scanFromCursor = scanFromCursor(appendCriteria);

			if ( ! appendCriteria.isNone() ) {
				addConsistencyCheck(sqlBuilder, parameters, appendCriteria, streamId);
			}

			sqlBuilder.append("RETURNING event_position, event_timestamp, event_tx::text, event_id::text");

			if ( !detachedValues.isEmpty() ) {
				// One statement for both tables, so the values commit or roll back with their events, and
				// stay within the one pipelined round trip a conditional append is. The values are inserted
				// only when the events were: a conflict inserts no event, and so no value. Its rows are what
				// the statement returns, in the order the event insert returned them.
				StringBuilder withValues = new StringBuilder("WITH appended AS ( ").append(sqlBuilder).append(" ), detached AS ( INSERT INTO %sdetached_values (ref, key_id, subject_type, subject_id, subject_category, iv, ciphertext) SELECT * FROM ( VALUES ".formatted(prefix));
				for ( int i = 0; i < detachedValues.size(); i++ ) {
					withValues.append(i == 0 ? "" : ", ").append(DETACHED_VALUE_ROW);
				}
				withValues.append(" ) AS new_values WHERE EXISTS ( SELECT 1 FROM appended ) ) SELECT * FROM appended");
				for ( DetachedValue value : detachedValues ) {
					parameters.add(value.ref());
					parameters.add(value.key().value());
					parameters.add(value.subject().type());
					parameters.add(value.subject().id());
					parameters.add(value.subject().category());
					parameters.add(value.iv());
					parameters.add(value.ciphertext());
				}
				sqlBuilder = withValues;
			}


			// A conditional append serializes on its stream's advisory lock, and sends the lock, the
			// INSERT and the COMMIT as one pipelined round trip, so the lock is held for the server's
			// own work and never across the network; see conditionalAppendStatement. An unconditional
			// append takes no lock and is the INSERT alone, committed below.
			boolean conditional = ! appendCriteria.isNone();
			Duration timeout = lockTimeout; // read once: the statement and the reading of its results agree
			String statement = sqlBuilder.toString();
			if ( conditional ) {
				parameters.addFirst(appendLockKey(streamId));
				statement = conditionalAppendStatement(statement, timeout);
			}

			try ( Connection writeConnection = dataSource.getConnection()) {
				writeConnection.setAutoCommit(false);

				try ( PreparedStatement stmt = writeConnection.prepareStatement(statement) ) {

					if ( conditional && !scanFromCursor ) {
						disableServerPreparation(stmt);
					}

					// Set parameters. An absent value -- an event without an idempotency key -- is bound as
					// a typed NULL, never through setObject(null): pgjdbc binds that as of unknown type, and
					// a server-prepared statement bound with a parameter of unknown type is described again
					// on every execution, with a sync after each of its statements. That would split the
					// conditional append's pipeline back into a round trip per statement, with the lock held
					// across each (see conditionalAppendStatement). The values that can be absent are text,
					// so VARCHAR is their type.
					for (int i = 0; i < parameters.size(); i++) {
						Object param = parameters.get(i);
						if (param instanceof String[]) {
							stmt.setArray(i + 1, writeConnection.createArrayOf("text", (String[]) param));
						} else if (param == null) {
							stmt.setNull(i + 1, Types.VARCHAR);
						} else {
							stmt.setObject(i + 1, param);
						}
					}

					try (ResultSet rs = conditional ? insertedRows(stmt, timeout) : stmt.executeQuery()) {

						Iterator<EventToStore> it = events.iterator();

						while (rs.next()) {
							long position = rs.getLong("event_position");
							long tx = Long.parseUnsignedLong(rs.getString("event_tx"));
							Instant timestamp = rs.getObject("event_timestamp", OffsetDateTime.class).toInstant();
							EventId id = new EventId(rs.getString("event_id"));

							EventToStore e = it.next();

							EventReference reference = EventReference.of(id, position, tx);
							storedEvents.add(e.positionAt(reference, timestamp));
						}

						if ( storedEvents.size() != events.size() ) {
							// Insert failed due to optimistic locking conflict. The statement stored
							// nothing, so the COMMIT pipelined behind a conditional append committed an
							// empty transaction and this rollback has nothing left to do.
							writeConnection.rollback();
							throw new OptimisticLockingException(appendCriteria.eventFilter(), appendCriteria.expectedLastEventReference());
						}
					}
					// a no-op after a conditional append, whose COMMIT went with its INSERT
					writeConnection.commit();

				} catch (SQLException e) {
					try {
						writeConnection.rollback();
					} catch (SQLException rollbackEx) {
						e.addSuppressed(rollbackEx);
					}

					// idempotency conflict: a duplicate (stream, idempotency_key) is silently ignored.
					// Detected via SQLState 23505 (unique_violation) on the stream-scoped idempotency index,
					// by the index name the server reports rather than a substring match on the message: the
					// message is translated under a non-English lc_messages, and matching it as a substring
					// also swallows an event_id or primary-key violation whenever the table prefix happens to
					// contain the word "idempotency".
					if ( isIdempotencyKeyViolation(e) ) {
						return deduplicatedOrConflicting(writeConnection, events, e);
					} else if ( isLockTimeout(e) ) {
						throw new EventStorageException(lockTimedOut(
								"conditional append to " + streamId,
								"the stream's append lock"), e);
					} else {
						throw new EventStorageException("SQLException during append", e);
					}
				}
				
			} catch (SQLException e) {
				throw new EventStorageException("SQLException during append", e);
			}
		}
		
		return storedEvents;
			
	}

	/**
	 * The conditional append as one pipelined round trip: the lock's bound, the stream's advisory lock,
	 * the checked INSERT and the {@code COMMIT}, in that order, behind one sync. The lock key is the
	 * first parameter, the INSERT's follow.
	 *
	 * <p><b>Why.</b> Sent as separate calls, the lock is granted in the first round trip, the INSERT
	 * travels in the second and the {@code COMMIT} in the third, so the server holds the lock for two
	 * round trips on top of its own work. On one hot stream that is the ceiling: every other conditional
	 * appender waits for it, so the stream's throughput is bounded by the network between the
	 * application and the database rather than by the database. pgjdbc splits a statement string on
	 * {@code ;} and sends its parts as one pipeline, so here the server receives all three at once and
	 * the lock is held for the check, the insert and the commit's WAL flush, nothing else.
	 *
	 * <p><b>Why it means exactly what the separate calls meant.</b>
	 * <ul>
	 *   <li>The lock is still a statement of its own before the INSERT (see {@link #ACQUIRE_APPEND_LOCK}).
	 *       The server executes a pipeline's statements one after another, so the INSERT starts, and
	 *       takes its READ COMMITTED snapshot, only once the lock statement has returned: after the
	 *       previous holder committed, as before.</li>
	 *   <li>{@code SET LOCAL lock_timeout} still precedes it in the same transaction, which pgjdbc opens
	 *       with its {@code BEGIN} ahead of the pipeline, so the wait is bounded as before.</li>
	 *   <li>A conflict inserts no row, and committing a transaction that wrote nothing stores nothing,
	 *       which is what the rollback that followed it did; the lock is released at that commit.</li>
	 *   <li>A failure -- the lock wait timing out, a duplicate idempotency key -- aborts the transaction,
	 *       and the server skips the rest of the pipeline up to its sync, the {@code COMMIT} included.
	 *       PostgreSQL releases the locks of an aborted transaction at the failure, and the caller's
	 *       catch rolls back and classifies it exactly as before, the idempotency lookup running on the
	 *       same connection after the rollback.</li>
	 *   <li>pgjdbc tracks the transaction state the server reports, so the connection's own
	 *       {@code commit()} and {@code rollback()} after a pipelined {@code COMMIT} send nothing.</li>
	 * </ul>
	 *
	 * <p><b>What keeps it one round trip.</b> pgjdbc pipelines a statement string only as long as it can
	 * bind it without asking the server first. Once a statement is server-prepared (after the driver's
	 * {@code prepareThreshold} executions, five by default), a parameter bound as of unknown type --
	 * {@code setObject(i, null)} -- makes it describe the statement again on every execution and sync
	 * after each part: the lock, the INSERT and the COMMIT then travel one round trip each, exactly as
	 * separate calls do. So every NULL is bound typed. {@code PostgresAppendLockHoldTest} runs past the
	 * threshold through a delaying proxy and watches the lock holder's state to keep it that way.
	 *
	 * <p>The alternative -- the same pipeline on an autocommit connection, relying on the server running
	 * everything up to the sync as one implicit transaction -- loses on what it leans on: {@code SET LOCAL}
	 * and a transaction-scoped lock would then depend on how the server scopes an implicit transaction in
	 * the extended protocol, where an explicit transaction states it. The other alternative -- folding the
	 * lock into the INSERT itself -- is the race {@link #ACQUIRE_APPEND_LOCK} describes.
	 */
	private static String conditionalAppendStatement ( String insert, Duration timeout ) {
		return ( timeout.isZero() ? "" : "SET LOCAL lock_timeout = '%dms'; ".formatted(timeout.toMillis()) )
				+ ACQUIRE_APPEND_LOCK + "; " + insert + "; COMMIT";
	}

	/**
	 * Executes {@link #conditionalAppendStatement} and hands back the INSERT's {@code RETURNING} rows,
	 * which come after the result of the lock statement, and of the {@code SET LOCAL} where there is one.
	 */
	private static ResultSet insertedRows ( PreparedStatement stmt, Duration timeout ) throws SQLException {
		stmt.execute();
		int skip = timeout.isZero() ? 1 : 2;
		for ( int i = 0; i < skip; i++ ) {
			stmt.getMoreResults();
		}
		ResultSet rows = stmt.getResultSet();
		if ( rows == null ) {
			throw new SQLException("the conditional append returned no rows from its INSERT");
		}
		return rows;
	}

	/**
	 * Decides what a unique violation on the idempotency index means for the batch: a retry, or a
	 * conflict.
	 * <p>
	 * The server reports the first violating row only, so a batch carrying several keys needs one
	 * lookup of them on its stream — run on the same connection after the rollback — to tell the two
	 * apart. Every key stored is a retry of an atomically stored batch, swallowed whole and reported
	 * as an empty result. Some keys stored and some not is a batch the store cannot hold and never
	 * held, raised as {@link IdempotencyKeyConflictException} with nothing stored. No key stored at
	 * all can only mean the writer that held the key rolled back after rejecting this one, which is a
	 * transient {@link EventStorageException} to retry. A batch carrying a single key skips the
	 * lookup: the violation names the whole of what it carries.
	 */
	private List<StoredEvent> deduplicatedOrConflicting ( Connection connection, List<EventToStore> events, SQLException violation ) throws SQLException {
		Map<EventStreamId,Set<String>> keysByStream = new LinkedHashMap<>();
		for ( EventToStore event : events ) {
			if ( event.idempotencyKey() != null ) {
				keysByStream.computeIfAbsent(event.stream(), s -> new HashSet<>()).add(event.idempotencyKey());
			}
		}
		if ( keysByStream.size() == 1 && keysByStream.values().iterator().next().size() == 1 ) {
			return Collections.emptyList();
		}
		Set<String> storedKeys = new HashSet<>();
		Set<String> newKeys = new HashSet<>();
		EventStreamId keyedStream = null;
		for ( Map.Entry<EventStreamId,Set<String>> entry : keysByStream.entrySet() ) {
			keyedStream = entry.getKey();
			Set<String> stored = storedIdempotencyKeys(connection, entry.getKey(), entry.getValue());
			storedKeys.addAll(stored);
			for ( String key : entry.getValue() ) {
				if ( !stored.contains(key) ) {
					newKeys.add(key);
				}
			}
		}
		if ( storedKeys.isEmpty() ) {
			throw new EventStorageException("SQLException during append", violation);
		}
		if ( !newKeys.isEmpty() ) {
			throw new IdempotencyKeyConflictException(keyedStream, storedKeys, newKeys);
		}
		return Collections.emptyList();
	}

	/** Which of the given keys events on the stream already hold; answered from the idempotency index. */
	private Set<String> storedIdempotencyKeys ( Connection connection, EventStreamId stream, Set<String> keys ) throws SQLException {
		Set<String> stored = new HashSet<>();
		try ( PreparedStatement stmt = connection.prepareStatement(
				"SELECT idempotency_key FROM %sevents WHERE stream_context = ? AND stream_purpose = ? AND idempotency_key = ANY(?)".formatted(prefix)) ) {
			stmt.setString(1, stream.context());
			stmt.setString(2, stream.purpose());
			stmt.setArray(3, connection.createArrayOf("text", keys.toArray(new String[0])));
			try ( ResultSet rs = stmt.executeQuery() ) {
				while ( rs.next() ) {
					stored.add(rs.getString(1));
				}
			}
			connection.commit();
		}
		return stored;
	}

	/**
	 * Rejects a batch carrying one idempotency key on two of its events, before the insert. Left to the
	 * server, the stream-scoped unique index rejects the second row and the catch in {@link #append}
	 * reads that violation as "this key was appended before" — so the first ever attempt at such a
	 * batch would store nothing and be reported as a successful de-duplication. The violation carries
	 * no way to tell the two apart, and a batch that repeats a key has no meaning a storage could give
	 * it, so it is refused as a caller error.
	 */
	private static void rejectRepeatedIdempotencyKeys ( List<EventToStore> events ) {
		Set<List<Object>> scopes = new HashSet<>();
		for ( EventToStore event : events ) {
			if ( event.idempotencyKey() != null && !scopes.add(List.of(event.stream(), event.idempotencyKey())) ) {
				throw new IllegalArgumentException("idempotency key '%s' is carried by more than one event of the batch on stream %s".formatted(event.idempotencyKey(), event.stream()));
			}
		}
	}

	/**
	 * Number of events bound into a single INSERT statement.
	 * <p>
	 * Bounded by the wire protocol: each row binds 8 parameters against a hard ceiling of 65535 per
	 * statement, so roughly 8000 rows would fit. 5000 leaves headroom. This is a <em>statement</em>
	 * boundary only — every statement of one {@code importEvents} call runs in the same transaction,
	 * so the call stays all-or-nothing however many chunks it takes.
	 */
	private static final int IMPORT_CHUNK_SIZE = 5000;

	/** Matches the parenthesised value list Postgres reports in the DETAIL of a unique violation. */
	private static final Pattern CONFLICT_DETAIL_VALUES = Pattern.compile("\\)=\\((.*)\\) already exists", Pattern.DOTALL);

	@Override
	public List<StoredEvent> importEvents ( List<EventToImport> events, ImportMode mode ) {
		checkNotClosed();
		if ( events == null ) {
			throw new IllegalArgumentException("events to import must not be null");
		}
		if ( mode == null ) {
			throw new IllegalArgumentException("import mode must not be null");
		}
		if ( events.isEmpty() ) {
			return Collections.emptyList();
		}

		validateImportBatch(events);

		List<StoredEvent> imported = new ArrayList<>(events.size());

		try ( Connection writeConnection = dataSource.getConnection() ) {
			writeConnection.setAutoCommit(false);
			try {
				// Statement chunking is a wire-protocol concern; the transaction spans all chunks so the
				// whole call commits or rolls back as one unit.
				for ( int from = 0; from < events.size(); from += IMPORT_CHUNK_SIZE ) {
					List<EventToImport> chunk = events.subList(from, Math.min(from + IMPORT_CHUNK_SIZE, events.size()));
					imported.addAll(importChunk(writeConnection, chunk, mode));
				}
				writeConnection.commit();
			} catch (SQLException e) {
				try {
					writeConnection.rollback();
				} catch (SQLException rollbackEx) {
					e.addSuppressed(rollbackEx);
				}
				throw classifyImportFailure(e, events);
			} catch (RuntimeException e) {
				try {
					writeConnection.rollback();
				} catch (SQLException rollbackEx) {
					e.addSuppressed(rollbackEx);
				}
				throw e;
			}
		} catch (SQLException e) {
			throw new EventStorageException("SQLException during import", e);
		}

		return imported;
	}

	/**
	 * Rejects a batch that cannot possibly be inserted, before opening a connection: duplicate identifiers
	 * within the batch (which the unique index would reject in a way that varies by mode), and identifiers
	 * that are not UUIDs (which would fail on the {@code ::uuid} cast with an opaque message).
	 */
	private void validateImportBatch ( List<EventToImport> events ) {
		Set<EventId> seen = new HashSet<>();
		for ( EventToImport event : events ) {
			if ( !seen.add(event.id()) ) {
				throw new IllegalArgumentException("batch to import holds more than one event with id %s".formatted(event.id().value()));
			}
			try {
				UUID.fromString(event.id().value());
			} catch (IllegalArgumentException e) {
				throw new EventStorageException("event id '%s' cannot be imported: this storage requires event ids to be UUIDs".formatted(event.id().value()), e);
			}
		}
	}

	private List<StoredEvent> importChunk ( Connection writeConnection, List<EventToImport> chunk, ImportMode mode ) throws SQLException {

		StringBuilder sqlBuilder = new StringBuilder();
		sqlBuilder.append("INSERT INTO %sevents (event_id, idempotency_key, stream_context, stream_purpose, event_type, event_timestamp, event_data, event_tags) VALUES ".formatted(prefix));
		for ( int i = 0; i < chunk.size(); i++ ) {
			if ( i > 0 ) {
				sqlBuilder.append(", ");
			}
			sqlBuilder.append("(?::uuid, ?, ?, ?, ?, ?, ?::jsonb, ?)");
		}

		if ( mode == ImportMode.SKIP_EXISTING_ID ) {
			// Infer on event_id specifically rather than a bare DO NOTHING: a violation of the stream-scoped
			// idempotency index must still raise, since skipping it would drop an event the target never saw.
			sqlBuilder.append(" ON CONFLICT (event_id) DO NOTHING");
		}

		sqlBuilder.append(" RETURNING event_position, event_tx::text, event_id::text");

		List<Object> parameters = new ArrayList<>(chunk.size() * 8);
		Map<String,EventToImport> byId = new HashMap<>(chunk.size());
		// an imported event arrives embedded whichever form its source stored it in, and is written in this
		// storage's own; the values of an event skipped as already present are not written
		Map<String,List<DetachedValue>> valuesById = new HashMap<>();

		for ( EventToImport importedEvent : chunk ) {
			byId.put(normalizedId(importedEvent.id()), importedEvent);
			EventToImport event = importedEvent;
			if ( shreddableValuePlacement == ShreddableValuePlacement.DETACHED ) {
				DetachedImport detached = DetachedPayloads.detach(importedEvent);
				event = detached.event();
				if ( !detached.values().isEmpty() ) {
					valuesById.put(normalizedId(importedEvent.id()), detached.values());
				}
			}

			parameters.add(event.id().value());
			parameters.add(event.idempotencyKey());
			parameters.add(event.stream().context());
			parameters.add(event.stream().purpose());
			parameters.add(event.type().name());
			// The timestamp travels with the event. Bound as an OffsetDateTime at UTC, which the driver
			// maps to timestamptz unambiguously; the read path hands the column back as the Instant it
			// is. Note timestamptz keeps microseconds and rounds anything finer, so a nanosecond-precision
			// source timestamp lands up to half a microsecond off.
			parameters.add(OffsetDateTime.ofInstant(event.timestamp(), ZoneOffset.UTC));
			parameters.add(event.payload());
			parameters.add(event.tags().toStrings().toArray(new String[0]));
		}

		List<StoredEvent> imported = new ArrayList<>(chunk.size());
		List<DetachedValue> values = new ArrayList<>();

		try ( PreparedStatement stmt = writeConnection.prepareStatement(sqlBuilder.toString()) ) {
			for ( int i = 0; i < parameters.size(); i++ ) {
				Object param = parameters.get(i);
				if ( param instanceof String[] ) {
					stmt.setArray(i + 1, writeConnection.createArrayOf("text", (String[]) param));
				} else {
					stmt.setObject(i + 1, param);
				}
			}

			try ( ResultSet rs = stmt.executeQuery() ) {
				while ( rs.next() ) {
					long position = rs.getLong("event_position");
					long tx = Long.parseUnsignedLong(rs.getString("event_tx"));
					String returnedId = rs.getString("event_id");

					// Matched on the identifier we supplied rather than on RETURNING row order: with
					// ON CONFLICT the returned rows are a subset of the input, so position in the result
					// set carries no meaning.
					EventToImport event = byId.get(returnedId == null ? null : returnedId.toLowerCase(Locale.ROOT));
					if ( event == null ) {
						throw new EventStorageException("import returned event id %s which was not part of the batch".formatted(returnedId));
					}

					imported.add(event.positionAt(position, tx));
					values.addAll(valuesById.getOrDefault(normalizedId(event.id()), List.of()));
				}
			}
		}
		// in the import's transaction, which commits or rolls back the events and their values together
		insertDetachedValues(writeConnection, values);

		return imported;
	}

	private static String normalizedId ( EventId id ) {
		return id.value().toLowerCase(Locale.ROOT);
	}

	/** SQLSTATE for {@code unique_violation}. */
	private static final String UNIQUE_VIOLATION = "23505";

	private static final String FOREIGN_KEY_VIOLATION = "23503";

	/**
	 * Name of the foreign key from the bookmarks table to the events table, as
	 * {@code ensure-schema.sql} writes it. Constraint names are table-scoped in PostgreSQL, so the
	 * name carries no table prefix and is shared by every store in a schema without colliding.
	 */
	private static final String BOOKMARKS_EVENT_FK = "fk_bookmarks_event_id";

	/** Name of the foreign key from the bookmarks table's read position to the events table. */
	private static final String BOOKMARKS_READ_UP_TO_FK = "fk_bookmarks_read_up_to_event_id";

	/** Unprefixed name of the partial unique index that scopes idempotency keys to a stream. */
	private static final String IDEMPOTENCY_INDEX = "idx_events_stream_idempotency";

	/**
	 * Name of the stream-scoped idempotency index for this storage's table prefix, as
	 * {@code ensure-schema.sql} writes it.
	 * <p>
	 * The identifier there is unquoted, so the server folds it to lower case — hence the
	 * case-insensitive comparison in {@link #isIdempotencyKeyViolation}. It also truncates identifiers
	 * at 63 bytes, which this name cannot reach: {@code MAX_PREFIX_LENGTH} caps the prefix at 32
	 * characters, leaving 61 at most.
	 *
	 * @return the unprefixed index name with this storage's prefix applied
	 */
	private String idempotencyIndexName ( ) {
		return prefix + IDEMPOTENCY_INDEX;
	}

	/**
	 * The structured error the server sent with a failure, or {@code null} for any {@link SQLException}
	 * that does not carry one — anything not raised by the server, and anything the driver produced
	 * itself.
	 *
	 * @param e the failure to inspect
	 * @return the server error message, or {@code null}
	 */
	private static ServerErrorMessage serverError ( SQLException e ) {
		return e instanceof PSQLException psqlException ? psqlException.getServerErrorMessage() : null;
	}

	/**
	 * The constraint or index the server blamed for a failed statement, or {@code null} if it did not
	 * say.
	 * <p>
	 * This is the field PostgreSQL fills in on a unique violation, and it names the offending
	 * <em>index</em> for a violation of a bare {@code CREATE UNIQUE INDEX} just as it names the
	 * constraint for a table constraint. It is the only structured way to tell one unique violation on
	 * the events table from another: the message text is translated when the server runs under a
	 * non-English {@code lc_messages}, and matching it as a substring also picks up the prefixed names
	 * of the <em>other</em> unique keys on the table.
	 *
	 * @param e the failure to inspect
	 * @return the constraint/index name, or {@code null} if the server did not report one
	 */
	private static String serverConstraintName ( SQLException e ) {
		ServerErrorMessage serverError = serverError(e);
		return serverError == null ? null : serverError.getConstraint();
	}

	/**
	 * Whether a failure is a duplicate of an idempotency key already used on the same stream, as opposed
	 * to any other unique violation the events table can raise.
	 * <p>
	 * Routed by the index name the server reports rather than by the exception message, so that it is
	 * unaffected by the server's message locale and cannot be triggered by a violation of
	 * {@code <prefix>events_pkey} or {@code <prefix>events_event_id_key} — which a substring match on
	 * the message does whenever the caller-supplied table prefix happens to contain the word
	 * "idempotency". Silently swallowing one of those would report a successful de-duplication for an
	 * append that in fact wrote nothing.
	 *
	 * @param e the failure to classify
	 * @return {@code true} if the stream-scoped idempotency index rejected the row
	 */
	private boolean isIdempotencyKeyViolation ( SQLException e ) {
		return UNIQUE_VIOLATION.equals(e.getSQLState())
				&& idempotencyIndexName().equalsIgnoreCase(serverConstraintName(e));
	}

	/**
	 * Whether a failed bookmark upsert was rejected because the reference names an event this store
	 * never stored — the {@code fk_bookmarks_event_id} foreign key — as opposed to any other failure
	 * the statement can produce. Routed by the constraint name the server reports, for the same
	 * reasons as {@link #isIdempotencyKeyViolation}.
	 *
	 * @param e the failure to classify
	 * @return {@code true} if the bookmarks-to-events foreign key rejected the row
	 */
	/** SQLSTATE 23502 */
	private static final String NOT_NULL_VIOLATION = "23502";

	/**
	 * The hand-applied migration for a bookmarks table created while bookmarks still stored the two
	 * ordering columns. {@code %s} is the prefix. Dropping the columns loses nothing: they were the
	 * caller's copy of what the event row says, and every read now answers them from that row.
	 */
	static final String BOOKMARKS_ID_ONLY_MIGRATION =
		"ALTER TABLE %sbookmarks DROP COLUMN event_position, DROP COLUMN event_tx;";

	/** SQLSTATE 42703 */
	private static final String UNDEFINED_COLUMN = "42703";

	/**
	 * The hand-applied migration for a bookmarks table created before bookmarks recorded a read position.
	 * Every {@code %s} is the prefix. Additive and nullable: nothing is backfilled, a bookmark without a
	 * read position falls back to the event it names, and its reader fills the column in on its next
	 * placement. {@code ENSURE} applies the same statements itself.
	 */
	static final String BOOKMARKS_READ_UP_TO_MIGRATION =
		"ALTER TABLE %sbookmarks ADD COLUMN IF NOT EXISTS read_up_to_event_id UUID; "
		+ "ALTER TABLE %sbookmarks ADD CONSTRAINT fk_bookmarks_read_up_to_event_id FOREIGN KEY (read_up_to_event_id) REFERENCES %sevents(event_id); "
		+ "CREATE INDEX IF NOT EXISTS %sidx_bookmarks_read_up_to_event_id ON %sbookmarks(read_up_to_event_id);";

	/**
	 * Name of the check that a bookmark row names a handled event, a read position, or both, as
	 * {@code ensure-schema.sql} writes it. Table-scoped like the foreign keys, so it carries no prefix.
	 */
	static final String BOOKMARKS_HANDLED_OR_READ_POSITION_CHECK = "ck_bookmarks_handled_or_read_position";

	/**
	 * The hand-applied migration for a bookmarks table created while every bookmark had to name a handled
	 * event: {@code event_id} becomes nullable, so a reader that has read the stream without handling
	 * anything can record its read position alone, and the check keeps a row from naming neither. Every
	 * {@code %s} is the prefix. No data change: every row already names a handled event. The foreign key
	 * stays as it is, since MATCH SIMPLE does not check a {@code NULL}. {@code ENSURE} applies the same
	 * statements itself.
	 */
	static final String BOOKMARKS_READ_POSITION_ONLY_MIGRATION =
		"ALTER TABLE %sbookmarks ALTER COLUMN event_id DROP NOT NULL; "
		+ "ALTER TABLE %sbookmarks ADD CONSTRAINT " + BOOKMARKS_HANDLED_OR_READ_POSITION_CHECK
		+ " CHECK (event_id IS NOT NULL OR read_up_to_event_id IS NOT NULL);";

	private static boolean isUndefinedColumn ( SQLException e ) {
		return UNDEFINED_COLUMN.equals(e.getSQLState());
	}

	/** Whether a not-null violation was raised on the bookmarks table's handled-event column. */
	private static boolean isHandledEventNotNullViolation ( SQLException e ) {
		ServerErrorMessage serverError = serverError(e);
		return isNotNullViolation(e) && serverError != null && "event_id".equalsIgnoreCase(serverError.getColumn());
	}

	private static boolean isBookmarkReadUpToFkViolation ( SQLException e ) {
		return FOREIGN_KEY_VIOLATION.equals(e.getSQLState())
				&& BOOKMARKS_READ_UP_TO_FK.equalsIgnoreCase(serverConstraintName(e));
	}

	private static boolean isNotNullViolation ( SQLException e ) {
		return NOT_NULL_VIOLATION.equals(e.getSQLState());
	}

	private static boolean isBookmarkEventFkViolation ( SQLException e ) {
		return FOREIGN_KEY_VIOLATION.equals(e.getSQLState())
				&& BOOKMARKS_EVENT_FK.equalsIgnoreCase(serverConstraintName(e));
	}

	/**
	 * Turns a failed import into the most specific exception the server error allows.
	 * <p>
	 * A unique violation is routed by constraint name — the stream-scoped idempotency index versus the
	 * event_id uniqueness constraint — rather than by inspecting the message text. The offending event is
	 * recovered by matching the values Postgres reports in the error DETAIL against the batch; when the
	 * server does not supply a parseable DETAIL the conflict is still reported, without the specifics.
	 */
	private EventStorageException classifyImportFailure ( SQLException e, List<EventToImport> events ) {
		if ( !UNIQUE_VIOLATION.equals(e.getSQLState()) ) {
			return new EventStorageException("SQLException during import", e);
		}

		ServerErrorMessage serverError = serverError(e);
		List<String> conflictingValues = parseConflictValues(serverError == null ? null : serverError.getDetail());

		if ( isIdempotencyKeyViolation(e) ) {
			// DETAIL reports (stream_context, stream_purpose, idempotency_key)=(ctx, purpose, key)
			EventToImport conflicting = conflictingValues.size() == 3
					? events.stream()
						.filter(ev -> ev.stream().context().equals(conflictingValues.get(0))
								&& ev.stream().purpose().equals(conflictingValues.get(1))
								&& conflictingValues.get(2).equals(ev.idempotencyKey()))
						.findFirst().orElse(null)
					: null;
			return EventImportConflictException.duplicateIdempotencyKey(
					conflicting == null ? null : conflicting.stream(),
					conflicting == null ? null : conflicting.idempotencyKey(),
					e);
		}

		// DETAIL reports (event_id)=(uuid)
		EventId conflictingId = null;
		if ( conflictingValues.size() == 1 ) {
			String value = conflictingValues.get(0).toLowerCase(Locale.ROOT);
			conflictingId = events.stream()
					.map(EventToImport::id)
					.filter(id -> normalizedId(id).equals(value))
					.findFirst().orElse(null);
		}
		return EventImportConflictException.duplicateEventId(conflictingId, e);
	}

	private static List<String> parseConflictValues ( String detail ) {
		if ( detail == null ) {
			return List.of();
		}
		Matcher matcher = CONFLICT_DETAIL_VALUES.matcher(detail);
		if ( !matcher.find() ) {
			return List.of();
		}
		return List.of(matcher.group(1).split(", ", -1));
	}

	/**
	 * The statement behind {@link #head(EventStreamId)}: the reference columns only, off
	 * {@code idx_events_stream_position} walked backwards — off {@code idx_events_context_order} when
	 * only the context is bound, off {@code idx_events_global_order}, the global
	 * {@code (event_tx, event_position)} order, for a wildcard stream — behind the same
	 * {@code pg_snapshot_xmin} barrier as {@link #query}. Which of the three it can be is decided by the
	 * scope and not by an estimate: {@link #addStreamScope} admits the statement to the order index of
	 * its own scope and to no wider one, which is what keeps the head of a quiet stream from walking
	 * everything its neighbours have written since (see {@link #GLOBAL_ORDER_ADMISSION}).
	 * Package-private so the postgres module's tests can pin its shape — that it reads no payload and
	 * sits behind the barrier are properties nothing else would notice.
	 */
	static String headSql ( String prefix, EventStreamId stream ) {
		StringBuilder sql = new StringBuilder();
		sql.append(
			"""
				SELECT event_position, event_tx::text, event_id
				FROM %sevents
				WHERE event_tx < pg_snapshot_xmin(pg_current_snapshot())
			""".formatted(prefix)
			);
		addStreamScope(sql, new ArrayList<>(), stream);
		sql.append(" ORDER BY event_tx::xid8 DESC, event_position DESC LIMIT 1");
		return sql.toString();
	}

	/**
	 * Binds the stream columns a stream scope fixes: the context unless it is the wildcard, the purpose
	 * unless it is the wildcard. The wildcard stream ({@link EventStreamId#anyContext()}) binds nothing
	 * and so scopes a statement to the whole table. Every statement scoped by a stream -- a query, the
	 * lock check of a conditional append, the head -- goes through here, so the three agree on what a
	 * wildcard component means, and all three are admitted to the same order index by
	 * {@link #addOrderIndexAdmission}.
	 */
	// package-private, not private: PostgresGlobalOrderIndexTest builds the statements it explains
	// through this, so that the scope it pins a plan for is spelled the way the store spells it.
	static void addStreamScope ( StringBuilder sql, List<Object> parameters, EventStreamId stream ) {
		if ( !stream.isAnyContext() ) {
			sql.append(" AND stream_context = ?");
			parameters.add(stream.context());
		}
		if ( !stream.isAnyPurpose() ) {
			sql.append(" AND stream_purpose = ?");
			parameters.add(stream.purpose());
		}
		addOrderIndexAdmission(sql, stream);
	}

	/**
	 * The predicate that admits a statement to {@code idx_events_global_order}, the
	 * {@code (event_tx, event_position)} order over the whole table.
	 *
	 * <p>It is a tautology: {@code event_position} is a {@code bigserial} the store never writes itself,
	 * so every row carries a value the sequence produced and the lowest one there is, is 1. The index
	 * covers every row and is the index it would be without the predicate. What the predicate decides is
	 * who may <em>enter</em> it — PostgreSQL admits a partial index only to a statement whose own
	 * predicates imply the index's, and a tautology over a column carrying no {@code CHECK} constraint is
	 * one the planner cannot prove for itself. So this string is written into exactly the statements
	 * whose scope binds no stream column, and into no others.
	 *
	 * <p><b>Why an order index has to be kept away from a narrower read at all.</b> A wider order index
	 * can serve a narrower read's {@code ORDER BY}: walk it in order and filter on the stream columns it
	 * does not lead with. The planner does that whenever the stream is a large share of the table,
	 * because the wider index is smaller and it prices the filter as though the stream's events were
	 * spread evenly through the order. They are not — a stream that has been quiet while other streams
	 * wrote sits behind everything written since, so the walk covers all of it one row at a time, and
	 * grows with everything those streams write. Every answer stays correct and nothing is logged.
	 * Measured on a 500.000-event table whose quiet stream sits 300.000 events back: {@link #head} of
	 * that stream 24ms against 0.08ms off {@code idx_events_stream_position}, and the consistency check
	 * of a conditional append 56ms against 0.02ms — the check worst of all, because it is
	 * server-prepared and the cached generic plan <em>is</em> that walk.
	 *
	 * <p><b>Why a predicate and not an expression.</b> The alternative — keying each order index on its
	 * own no-op expression of the position ({@code event_position + 0}, {@code event_position * 1}) and
	 * spelling the matching expression in each scope's {@code ORDER BY} and boundaries, so that the
	 * statement picks the index and the cost estimate cannot — fixes the same reads and loses a
	 * stream-scoped cursor walk: a wider order index still supplies {@code event_tx} as a presorted
	 * prefix, so the cached plan takes it with an {@code Incremental Sort} and demotes the cursor from an
	 * index start condition to a {@code Filter} (5.8ms against 0.15ms at 500.000 rows) — exactly the
	 * shape {@link #appendTupleBoundary} exists to protect. An admission predicate removes the index from
	 * the choice altogether instead of making it look dearer, so a scoped read gets the plan it would
	 * have had if the wider index did not exist. And it is a property of the statement text rather than
	 * of an estimate, so it holds for a cached generic plan exactly as for one planned from bound values.
	 *
	 * @see #CONTEXT_ORDER_ADMISSION
	 */
	static final String GLOBAL_ORDER_ADMISSION = "event_position > 0";

	/**
	 * The predicate that admits a statement to {@code idx_events_context_order}, the
	 * {@code (event_tx, event_position)} order within one context. See {@link #GLOBAL_ORDER_ADMISSION}
	 * for the mechanism and what it is worth.
	 *
	 * <p>A tautology on the other order column: {@code event_tx} comes from {@code pg_current_xact_id()},
	 * which never returns 0 ({@code InvalidTransactionId}), and the store never writes the column itself.
	 * It has to be a <em>different</em> tautology from the global index's, since a context read carrying
	 * that one would admit the global index too and be back where it started. Being about another
	 * column, neither implies the other whichever way round the planner tries it.
	 */
	static final String CONTEXT_ORDER_ADMISSION = "event_tx > '0'::xid8";

	/**
	 * The hand-applied migration for a database created while the two order indexes still indexed every
	 * row unconditionally — v0.11, before either carried the admission predicate that keeps a wider
	 * order index away from a narrower read (see {@link #GLOBAL_ORDER_ADMISSION}). {@code %s} is the
	 * prefix, repeated. Both halves matter: without the new indexes a wildcard or whole-context read
	 * scans and sorts, and with the old ones still in place a stream or context read walks one of them
	 * and filters, which is the whole reason the new ones are partial. {@code CONCURRENTLY} throughout,
	 * so it runs against a live store; it cannot run inside a transaction block.
	 */
	static final String ORDER_INDEX_MIGRATION =
		"CREATE INDEX CONCURRENTLY IF NOT EXISTS %1$sidx_events_global_order ON %1$sevents "
			+ "(event_tx, event_position) WHERE " + GLOBAL_ORDER_ADMISSION + "; "
		+ "CREATE INDEX CONCURRENTLY IF NOT EXISTS %1$sidx_events_context_order ON %1$sevents "
			+ "(stream_context, event_tx, event_position) WHERE " + CONTEXT_ORDER_ADMISSION + "; "
		+ "DROP INDEX CONCURRENTLY IF EXISTS %1$sidx_events_tx_position; "
		+ "DROP INDEX CONCURRENTLY IF EXISTS %1$sidx_events_context_tx_position;";

	/**
	 * Admits the statement being built to the order index of its own scope, and to no wider one.
	 * <p>
	 * A fully specified stream carries neither predicate: {@code idx_events_stream_position} is its own
	 * index, entered at both stream columns, and both wider order indexes are closed to it. A scope that
	 * binds the context and leaves the purpose open carries the context index's predicate, and one that
	 * binds no context — the wildcard stream, and the odd id naming a purpose without a context, which
	 * no order index can enter at — carries the global one.
	 */
	private static void addOrderIndexAdmission ( StringBuilder sql, EventStreamId stream ) {
		if ( stream.isAnyContext() ) {
			sql.append(" AND ").append(GLOBAL_ORDER_ADMISSION);
		} else if ( stream.isAnyPurpose() ) {
			sql.append(" AND ").append(CONTEXT_ORDER_ADMISSION);
		}
	}

	/**
	 * The stream scope of a read or a check is never absent: the whole storage is
	 * {@link EventStreamId#anyContext()}, which {@link #addStreamScope} binds as no column at all.
	 */
	private static void requireStream ( EventStreamId stream ) {
		if ( stream == null ) {
			throw new IllegalArgumentException("stream cannot be null; use EventStreamId.anyContext() for the whole storage");
		}
	}

	/**
	 * The newest stored event of the stream a reader can see, as a reference and nothing else.
	 * <p>
	 * Behind the same visibility barrier as {@link #query}, on purpose: the head is what a read would
	 * see, never what has been committed. A boundary pinned at the head bounds the reads and feeds the
	 * lock check, and a head that ran ahead of the reads would let the two disagree during a
	 * visibility stall — the reads still denied the withheld event, the check treating it as accounted
	 * for. {@code PostgresVisibilityStallTest} pins it.
	 */
	@Override
	public Optional<EventReference> head ( EventStreamId stream ) {
		checkNotClosed();
		requireStream(stream);
		String sql = headSql(prefix, stream);

		try ( Connection readConnection = dataSource.getConnection() ) {
			readConnection.setAutoCommit(true);
			try ( PreparedStatement stmt = readConnection.prepareStatement(sql) ) {
				int parameter = 1;
				if ( !stream.isAnyContext() ) {
					stmt.setString(parameter++, stream.context());
				}
				if ( !stream.isAnyPurpose() ) {
					stmt.setString(parameter++, stream.purpose());
				}
				try ( ResultSet rs = stmt.executeQuery() ) {
					if ( rs.next() ) {
						long position = rs.getLong("event_position");
						long tx = Long.parseUnsignedLong(rs.getString("event_tx"));
						EventId eventId = new EventId(rs.getString("event_id"));
						return Optional.of(EventReference.of(eventId, position, tx));
					}
					return Optional.empty();
				}
			}
		} catch ( SQLException e ) {
			throw new EventStorageException("Failed to read the stream head", e);
		}
	}

	@Override
	public Optional<StoredEvent> getEventById(EventId eventId) {
		checkNotClosed();
		if ( eventId != null ) {
			String sql = """
				SELECT event_position, event_tx::text, event_id, stream_context, stream_purpose, event_type, event_timestamp, event_data, event_tags, idempotency_key
				FROM %sevents
				WHERE event_id = ?::uuid
			""".formatted(prefix);
			
			try ( Connection readConnection = dataSource.getConnection() ) {
				readConnection.setAutoCommit(true);
				try (PreparedStatement stmt = readConnection.prepareStatement(sql)) {
					stmt.setString(1, eventId.value());
					
					try (ResultSet rs = stmt.executeQuery()) {
						if (rs.next()) {
							StoredEvent event = mapResultSetToEvent(rs);
							return Optional.of(withDetachedValuesEmbedded(readConnection, List.of(event)).getFirst());
						}
					}
				} catch (SQLException e) {
					throw new EventStorageException("Failed to retrieve event by ID: " + eventId.value(), e);
				}
			} catch (SQLException e) {
				throw new EventStorageException("Failed to close connection", e);
			}
		}		
		return Optional.empty();
	}
	
	/**
	 * Puts the ciphertext of every detached value back in its envelope, reading the values the events
	 * refer to in one statement on the connection the events were read on. A value no longer held -- its
	 * subject was erased -- is left as its label and reference, for the reader to judge by its key.
	 */
	private List<StoredEvent> withDetachedValuesEmbedded ( Connection connection, List<StoredEvent> events ) {
		return DetachedPayloads.embed(events, refs -> findDetachedValues(connection, refs));
	}

	private Map<String, DetachedValue> findDetachedValues ( Connection connection, Set<String> refs ) {
		String sql = "SELECT ref, key_id, subject_type, subject_id, subject_category, iv, ciphertext FROM %sdetached_values WHERE ref = ANY(?)".formatted(prefix);
		Map<String, DetachedValue> found = new HashMap<>();
		try ( PreparedStatement stmt = connection.prepareStatement(sql) ) {
			stmt.setArray(1, connection.createArrayOf("text", refs.toArray(new String[0])));
			try ( ResultSet rs = stmt.executeQuery() ) {
				while ( rs.next() ) {
					DetachedValue value = new DetachedValue(
							rs.getString("ref"),
							KeyId.of(rs.getString("key_id")),
							new DataSubject(rs.getString("subject_type"), rs.getString("subject_id"), rs.getString("subject_category")),
							rs.getString("iv"),
							rs.getString("ciphertext"));
					found.put(value.ref(), value);
				}
			}
		} catch ( SQLException e ) {
			if ( isUndefinedTable(e) ) {
				throw new EventStorageException("events in storage '%s' refer to values held in table '%sdetached_values', which does not exist".formatted(name, prefix), e);
			}
			throw new EventStorageException("failed to read detached values", e);
		}
		return found;
	}

	/**
	 * Inserts values on the connection of the transaction their events are written in.
	 */
	private void insertDetachedValues ( Connection connection, List<DetachedValue> values ) throws SQLException {
		if ( values.isEmpty() ) {
			return;
		}
		StringBuilder sql = new StringBuilder("INSERT INTO %sdetached_values (ref, key_id, subject_type, subject_id, subject_category, iv, ciphertext) VALUES ".formatted(prefix));
		for ( int i = 0; i < values.size(); i++ ) {
			sql.append(i == 0 ? "" : ", ").append(DETACHED_VALUE_ROW);
		}
		try ( PreparedStatement stmt = connection.prepareStatement(sql.toString()) ) {
			int i = 1;
			for ( DetachedValue value : values ) {
				i = bindDetachedValue(stmt, i, value);
			}
			stmt.executeUpdate();
		}
	}

	private static final String DETACHED_VALUE_ROW = "(?, ?, ?, ?, ?, ?, ?)";

	private static int bindDetachedValue ( PreparedStatement stmt, int index, DetachedValue value ) throws SQLException {
		stmt.setString(index++, value.ref());
		stmt.setString(index++, value.key().value());
		stmt.setString(index++, value.subject().type());
		stmt.setString(index++, value.subject().id());
		stmt.setString(index++, value.subject().category());
		stmt.setString(index++, value.iv());
		stmt.setString(index++, value.ciphertext());
		return index;
	}

	/**
	 * Deletes a subject's detached values, found by subject. A closed storage set to detach refuses, its
	 * keys already destroyed by the caller, so repeating the erasure on an open storage finishes it; one
	 * set to embed answers that it deleted nothing rather than failing an erasure on a storage that never
	 * detached. A database without the table holds nothing to delete.
	 */
	@Override
	public long eraseDetachedValues ( String subjectType, String subjectId, String category ) {
		if ( stopped.get() ) {
			if ( shreddableValuePlacement == ShreddableValuePlacement.DETACHED ) {
				checkNotClosed();
			}
			return 0;
		}
		String sql = "DELETE FROM %sdetached_values WHERE subject_type = ? AND subject_id = ?%s"
				.formatted(prefix, category == null ? "" : " AND subject_category = ?");
		try ( Connection connection = dataSource.getConnection() ) {
			connection.setAutoCommit(true);
			try ( PreparedStatement stmt = connection.prepareStatement(sql) ) {
				stmt.setString(1, subjectType);
				stmt.setString(2, subjectId);
				if ( category != null ) {
					stmt.setString(3, category);
				}
				return stmt.executeUpdate();
			}
		} catch ( SQLException e ) {
			if ( isUndefinedTable(e) && shreddableValuePlacement == ShreddableValuePlacement.EMBEDDED ) {
				return 0; // never created here: nothing was ever detached
			}
			throw new EventStorageException("failed to delete the detached values of subject %s/%s".formatted(subjectType, subjectId), e);
		}
	}

	/**
	 * Counts the sealed envelopes that carry their ciphertext, in the events tagged with a key: the SQL
	 * form of {@code DetachedPayloads.isEmbeddedEnvelope}. The path is {@code strict} because {@code .**}
	 * in lax mode unwraps arrays as well and so meets an envelope inside one twice; the absence of a
	 * reference is checked outside the path because in strict mode {@code exists} on a missing member is
	 * unknown rather than false. No index serves it: the tag indexes hold whole tags, and "any tag
	 * starting with dek:" is not one.
	 */
	private static final String EMBEDDED_CATEGORIES_SQL = """
			SELECT envelope->'sub'->>'category' AS category,
			       count(DISTINCT (envelope->'sub'->>'type', envelope->'sub'->>'id')) AS subjects,
			       count(*) AS embedded
			FROM %1$sevents e
			CROSS JOIN LATERAL jsonb_path_query(e.event_data, 'strict $.** ? (
			       @.alg.type() == "string" && @.dek.type() == "string" && @.iv.type() == "string" && @.ct.type() == "string"
			       && @.sub.type.type() == "string" && @.sub.id.type() == "string" && @.sub.category.type() == "string")') AS envelope
			WHERE EXISTS (SELECT 1 FROM unnest(e.event_tags) AS tag WHERE starts_with(tag, 'dek:'))
			  AND envelope->'ref' IS NULL
			GROUP BY 1 ORDER BY 1
			""";

	/**
	 * Counts what {@code <prefix>detached_values} holds, never selecting a value. A table that was never
	 * created holds nothing, whatever the setting: under {@code VALIDATE}/{@code NONE} a storage set to
	 * embed may run on a database without it.
	 */
	@Override
	public Optional<DetachedValueAudit> detachedValueAudit ( ) {
		return Optional.of(new DetachedValueAudit() {

			@Override
			public List<CategoryTotals> categories ( ) {
				checkNotClosed();
				String sql = ( "SELECT subject_category, count(DISTINCT (subject_type, subject_id)) AS subjects, count(*) AS detached "
						+ "FROM %sdetached_values GROUP BY subject_category ORDER BY subject_category" ).formatted(prefix);
				try ( Connection connection = dataSource.getConnection();
						PreparedStatement stmt = connection.prepareStatement(sql);
						ResultSet rs = stmt.executeQuery() ) {
					List<CategoryTotals> totals = new ArrayList<>();
					while ( rs.next() ) {
						totals.add(new CategoryTotals(rs.getString("subject_category"), rs.getLong("subjects"), rs.getLong("detached")));
					}
					return totals;
				} catch ( SQLException e ) {
					if ( isUndefinedTable(e) ) {
						return List.of();
					}
					throw new EventStorageException("failed to count the detached values", e);
				}
			}

			@Override
			public Optional<List<CategoryTotals>> embeddedCategories ( ) {
				checkNotClosed();
				String sql = EMBEDDED_CATEGORIES_SQL.formatted(prefix);
				try ( Connection connection = dataSource.getConnection();
						PreparedStatement stmt = connection.prepareStatement(sql);
						ResultSet rs = stmt.executeQuery() ) {
					List<CategoryTotals> totals = new ArrayList<>();
					while ( rs.next() ) {
						totals.add(new CategoryTotals(rs.getString("category"), rs.getLong("subjects"), rs.getLong("embedded")));
					}
					return Optional.of(totals);
				} catch ( SQLException e ) {
					throw new EventStorageException("failed to count the values embedded in the events", e);
				}
			}

			@Override
			public Map<KeyId, Long> valuesSealedUnder ( Collection<SealedUnder> keys ) {
				if ( keys == null || keys.stream().anyMatch(Objects::isNull) ) {
					throw new IllegalArgumentException("keys cannot be null or hold a null");
				}
				checkNotClosed();
				Map<KeyId, Long> counts = new LinkedHashMap<>();
				keys.forEach(key -> counts.put(key.key(), 0L));
				if ( keys.isEmpty() ) {
					return counts;
				}
				// the subject columns lead the subject index, so each tuple is an index probe; the key id
				// alone has no index and needs none
				String tuples = String.join(", ", java.util.Collections.nCopies(keys.size(), "(?, ?, ?, ?)"));
				String sql = ( "SELECT key_id, count(*) AS detached FROM %sdetached_values "
						+ "WHERE (subject_type, subject_id, subject_category, key_id) IN (%s) GROUP BY key_id" ).formatted(prefix, tuples);
				try ( Connection connection = dataSource.getConnection();
						PreparedStatement stmt = connection.prepareStatement(sql) ) {
					int i = 1;
					for ( SealedUnder key : keys ) {
						stmt.setString(i++, key.subject().type());
						stmt.setString(i++, key.subject().id());
						stmt.setString(i++, key.subject().category());
						stmt.setString(i++, key.key().value());
					}
					try ( ResultSet rs = stmt.executeQuery() ) {
						while ( rs.next() ) {
							counts.put(KeyId.of(rs.getString("key_id")), rs.getLong("detached"));
						}
					}
					return counts;
				} catch ( SQLException e ) {
					if ( isUndefinedTable(e) ) {
						return counts;
					}
					throw new EventStorageException("failed to count the detached values", e);
				}
			}

		});
	}

	/** SQLSTATE {@code undefined_table}. */
	private static boolean isUndefinedTable ( SQLException e ) {
		return "42P01".equals(e.getSQLState());
	}

	private <EVENT_TYPE> StoredEvent mapResultSetToEvent(ResultSet rs) throws SQLException {
		long position = rs.getLong("event_position");
		String eventIdValue = rs.getString("event_id");
		long eventTx = Long.parseUnsignedLong(rs.getString("event_tx"));
		String streamContext = rs.getString("stream_context");
		String streamPurpose = rs.getString("stream_purpose");
		String eventTypeName = rs.getString("event_type");
		Instant timestamp = rs.getObject("event_timestamp", OffsetDateTime.class).toInstant();
		String eventDataJson = rs.getString("event_data");
		String[] tagsArray = null;
		if (rs.getArray("event_tags") != null) {
			tagsArray = (String[]) rs.getArray("event_tags").getArray();
		}
		String idempotencyKey = rs.getString("idempotency_key");

		// Create EventReference
		EventId eventId = new EventId(eventIdValue);
		EventReference eventReference = EventReference.of(eventId, position, eventTx);

		// Create EventStreamId
		EventStreamId streamId = new EventStreamId(streamContext, streamPurpose);


		// Create Tags from tag array
		Tags tags = Tags.parse(tagsArray);

		return new StoredEvent(streamId, EventType.named(eventTypeName), eventReference, eventDataJson, tags, timestamp, idempotencyKey);
	}

	
	
	/**
	 * Gives a monitoring connection a deadline on every read, so that nothing a monitor sends can wait
	 * forever on a socket whose peer is gone; see {@link #NOTIFICATION_PROBE_TIMEOUT}.
	 * <p>
	 * Best effort: a DataSource that does not support {@link Connection#setNetworkTimeout} keeps the
	 * driver's own setting, and the liveness probe still bounds itself. The wait for notifications is
	 * unaffected either way — the driver puts its own poll slice on the socket for that read and
	 * restores this deadline afterwards.
	 */
	private void boundMonitorReads ( Connection connection ) {
		try {
			connection.setNetworkTimeout(executorService, (int) NOTIFICATION_PROBE_TIMEOUT.toMillis());
		} catch ( SQLException | RuntimeException e ) {
			LOGGER.debug("{}: could not put a network timeout on the monitoring connection, its reads keep the driver's own: {}",
				Thread.currentThread().getName(), e.getMessage());
		}
	}

	/**
	 * Detects a monitoring connection whose socket has died without saying so; see
	 * {@link #notificationProbeInterval(Duration)} for why nothing else would.
	 * <p>
	 * One per connection, touched by its monitor thread only. Anything the server sends is proof the
	 * socket is alive; after {@link #notificationProbeInterval()} without any, the monitor asks for
	 * proof with one round trip, and a connection that gives none within
	 * {@link #NOTIFICATION_PROBE_TIMEOUT} is reported as failed — which the monitor's loop treats like
	 * any other lost connection: drop it, clear the gauge, back off, take a new one.
	 */
	private final class MonitorLiveness {

		private final String channel;
		private long lastProofNanos = System.nanoTime();

		MonitorLiveness ( String channel ) {
			this.channel = channel;
		}

		/** the server just sent something on this connection */
		void proven ( ) {
			lastProofNanos = System.nanoTime();
		}

		/** asks the server for proof of life if none has arrived for the probe interval */
		void probeIfSilent ( Connection connection ) throws SQLException {
			long silentNanos = System.nanoTime() - lastProofNanos;
			if ( silentNanos < notificationProbeInterval.toNanos() ) {
				return;
			}
			boolean alive;
			try {
				alive = connection.isValid((int) NOTIFICATION_PROBE_TIMEOUT.toSeconds());
			} catch ( SQLException | RuntimeException e ) {
				// isValid is specified to answer rather than throw; a wrapper that throws anyway has answered
				LOGGER.debug("liveness probe on the monitoring connection of channel '{}{}' threw: {}", prefix, channel, e.getMessage());
				alive = false;
			}
			if ( !alive ) {
				throw new SQLException(("the monitoring connection of channel '%s%s' was silent for %dms and then did not "
						+ "answer a liveness probe within %dms: the socket is presumed dead -- its peer gone without closing it, "
						+ "the way a dropped NAT or firewall state, a network partition or a crashed host leave one -- and is dropped")
						.formatted(prefix, channel, TimeUnit.NANOSECONDS.toMillis(silentNanos), NOTIFICATION_PROBE_TIMEOUT.toMillis()));
			}
			proven();
		}
	}

	/**
	 * Delivers append notifications to the storage's listeners — once the appended events are readable.
	 * <p>
	 * A {@code NOTIFY} is delivered when the appending transaction commits, but this store's reads sit
	 * behind {@code event_tx < pg_snapshot_xmin(pg_current_snapshot())}, so a committed event is not
	 * necessarily readable yet: while an older transaction that has written anything is still open
	 * anywhere in the cluster, every event appended since it took its id is withheld from every query.
	 * Delivering such a notification as it arrives would wake a subscriber that then reads nothing —
	 * and a subscriber that reads nothing counts as caught up, so nothing wakes it again when the
	 * events finally surface. Until the next append to its stream, that is, which for a quiet stream
	 * is indefinitely: a projection stuck exactly as many events behind as were appended during the
	 * stall, with nothing failing to say so.
	 * <p>
	 * So the monitor parks a notification whose transaction is not yet below the barrier, and re-checks
	 * the barrier every poll slice while anything is parked, delivering what has become readable. The
	 * check is one {@code SELECT pg_snapshot_xmin(pg_current_snapshot())} on the monitoring connection,
	 * costing nothing while nothing is parked. Parked notifications are coalesced to the latest reference
	 * per stream, exactly as the trigger already coalesces per statement, so a stall on a busy stream
	 * holds one entry per stream, not one per append. They live on the monitor rather than on its
	 * connection, so losing the connection during a stall does not lose them.
	 * <p>
	 * The alternative — leaving this to the subscriber, by having a listener report how far it could
	 * read and re-delivering until it reaches the target — loses on two counts: a listener cannot tell
	 * "nothing to read yet" from "nothing matches my query" (both are an empty read), and re-delivering
	 * on either is the busy loop {@code OptimizingAppendListenerDecorator} exists to prevent. The
	 * barrier is this backend's, so this backend accounts for it, and the listener contract stays what
	 * it reads as: what a notification announces, a query can see.
	 * <p>
	 * The bookmark monitor has no such concern: a bookmark read is deliberately not behind the barrier.
	 */
	class NewEventsAppendedMonitor implements Runnable {

		private static final Logger LOGGER = LoggerFactory.getLogger(NewEventsAppendedMonitor.class);

		private String name;
		private List<EventStoreListener> listeners;
		private DataSource monitoringDataSource;
		private CountDownLatch readyLatch;
		/** the outer storage's flag for this channel: true exactly while this monitor holds a live LISTEN */
		private final ChannelState listening = eventMonitorListening;
		/**
		 * Notifications whose events are not readable yet, the latest reference per stream, in the
		 * order the streams were first parked — so the first entry is the one parked longest, since a
		 * merge keeps the entry's position and its park time. Only the monitor thread touches it.
		 */
		private final Map<EventStreamId, Parked> withheld = new LinkedHashMap<>();
		/** when the stall being reported began, for the line that reports it over; meaningful only while one is reported */
		private long reportedStallSinceNanos;

		/** a parked notification and when it was parked, which a later notification for the same stream keeps */
		private record Parked ( AppendsToEventStoreNotification notification, long sinceNanos ) { }

		public NewEventsAppendedMonitor ( String name, List<EventStoreListener> listeners, DataSource monitoringDataSource, CountDownLatch readyLatch ) {
			this.name = name;
			this.listeners = listeners;
			this.monitoringDataSource = monitoringDataSource;
			this.readyLatch = readyLatch;
		}

		@Override
		public void run() {
			Thread.currentThread().setName(name);

			LOGGER.info("starting ...");
			
			String listenStatement = "LISTEN %sevent_appended;".formatted(prefix);
			String unlistenStatement = "UNLISTEN %sevent_appended;".formatted(prefix);
			String barrierStatement = "SELECT pg_snapshot_xmin(pg_current_snapshot())::text";

			long retryDelayMs = INITIAL_RETRY_DELAY_MS;
			while ( !stopped.get() ) {

				try ( Connection monitorConnection = monitoringDataSource.getConnection();
					  Statement stmt = monitorConnection.createStatement();
					  PreparedStatement barrierStmt = monitorConnection.prepareStatement(barrierStatement) ){
					// Ensure connection is in the right state for LISTEN
					monitorConnection.setAutoCommit(true);
					// and give every read on it a deadline, the LISTEN included: this connection is held for
					// the life of the storage, and a socket whose peer has silently gone must not hold it forever
					boundMonitorReads(monitorConnection);

					stmt.execute(listenStatement);

					LOGGER.debug("... listening for event appends.");
					if ( listening.compareAndSet(false, true) ) {
						LOGGER.info("event append notifications are available for event storage '{}'", PostgresEventStorageImpl.this.name);
					}
					readyLatch.countDown();

					PGConnection pgConn = monitorConnection.unwrap(PGConnection.class);
					MonitorLiveness liveness = new MonitorLiveness("event_appended");

					retryDelayMs = INITIAL_RETRY_DELAY_MS;

					while ( !stopped.get() ) { // loop using a single connnection without returning it to the pool

						LOGGER.debug("checking for notifications...");

						PGNotification[] notifications = pgConn.getNotifications(WAIT_FOR_NOTIFICATIONS_TIMEOUT); // returns as soon as a notification arrives, otherwise empty-handed after the poll slice

					    if (notifications != null && notifications.length > 0) {
					    	liveness.proven();   // whatever it says, it came from the server
					        for (PGNotification notification : notifications) {
					            LOGGER.debug("Received: {}", notification.getParameter());
					            parse(notification.getParameter()).ifPresent(this::withhold);
					        }
					    }

					    if ( !withheld.isEmpty() ) {
					    	deliverReadable(barrierStmt);
					    	liveness.proven();   // the barrier read is an answered round trip
					    } else {
					    	liveness.probeIfSilent(monitorConnection);
					    }
					}

					// drop the registration so the connection is hygienic when returned to the pool
					try {
						stmt.execute(unlistenStatement);
					} catch (SQLException ue) {
						LOGGER.debug("UNLISTEN failed: {}", ue.getMessage());
					}

				} catch (SQLException | RuntimeException e) {
					// notifications stop the moment this connection does, whether that is at startup or an
					// hour in; say so before anything else, so the gauge never claims a channel is up while
					// this monitor is sitting in the backoff below. A RuntimeException here is a DataSource or
					// driver misbehaving, which is the same outage from where this monitor stands
					boolean wasListening = listening.getAndSet(false);
					if ( stopped.get() || Thread.currentThread().isInterrupted() ) {
						// shutting down: the connection was closed underneath us on purpose, nothing to report
						return;
					}
					if ( wasListening ) {
						LOGGER.warn("lost the notification connection of event storage '{}'; retrying with backoff. "
							+ "Until it is back, subscribers are not woken and projections only advance when run explicitly.",
							PostgresEventStorageImpl.this.name);
					}
					LOGGER.error(e.getMessage(), e);
					try {
						Thread.sleep(retryDelayMs);
						retryDelayMs = Math.min(retryDelayMs * 2, MAX_RETRY_DELAY_MS);
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
						return;
					}
				} finally {
					// however the try was left -- a stop, a caught failure, or something nothing above catches --
					// the connection is closed by now and the LISTEN gone with it, so the gauge has to say so.
					// Set here rather than only on the paths above, so that no exit can leave it reading 1 over
					// a monitor that is no longer there
					listening.set(false);
					LOGGER.debug("loop done.");
				}
			}
		}

		/**
		 * Parks a notification until the barrier check finds its events readable, keeping the latest
		 * reference per stream. Every notification goes through here, including one that is readable
		 * already: it is delivered by the check that follows in the same slice, so an unstalled store
		 * pays one barrier read per batch of notifications and no delay.
		 */
		private void withhold ( AppendsToEventStoreNotification notification ) {
			withheld.merge(notification.stream(), new Parked(notification, System.nanoTime()),
				(parked, arrived) -> arrived.notification().atLeastUntil().happenedAfter(parked.notification().atLeastUntil())
					? new Parked(arrived.notification(), parked.sinceNanos())
					: parked);
		}

		/**
		 * Delivers every parked notification whose transaction is below the read barrier, and keeps
		 * the rest. Visibility is monotone in the transaction id, so the barrier read once here holds
		 * for every reader that runs after it: once {@code event_tx < xmin} it stays so, because the
		 * oldest running transaction only ever gets younger.
		 */
		private void deliverReadable ( PreparedStatement barrierStmt ) throws SQLException {
			long barrier;
			try ( ResultSet rs = barrierStmt.executeQuery() ) {
				if ( !rs.next() ) {
					throw new SQLException("pg_snapshot_xmin(pg_current_snapshot()) returned no row");
				}
				barrier = Long.parseUnsignedLong(rs.getString(1));
			}

			Iterator<Parked> parked = withheld.values().iterator();
			while ( parked.hasNext() ) {
				AppendsToEventStoreNotification notification = parked.next().notification();
				if ( Long.compareUnsigned(notification.atLeastUntil().tx(), barrier) < 0 ) {
					parked.remove();
					deliver(notification);
				}
			}

			// The age that matters is that of the notification parked longest, never how long the map
			// has been non-empty: on a busy store with appends in flight there is nearly always something
			// parked for a slice, and the map may not drain for minutes while nothing is stalled.
			long now = System.nanoTime();
			withheldNotifications = withheld.isEmpty() ? null : new Withheld(withheld.values().iterator().next().sinceNanos(), withheld.size());
			long oldestWithheldForMillis = withheld.isEmpty() ? 0 : (now - withheld.values().iterator().next().sinceNanos()) / 1_000_000;
			boolean stallReported = visibilityStalled.get();
			if ( stallReported && oldestWithheldForMillis < stallThresholdMillis ) {
				LOGGER.info("the withheld event append notifications of event storage '{}' were delivered after {}s: "
					+ "the blocking transaction has ended and the appended events are readable",
					PostgresEventStorageImpl.this.name, (now - reportedStallSinceNanos) / 1_000_000_000);
				reportVisibilityStall(false);
			} else if ( !stallReported && oldestWithheldForMillis >= stallThresholdMillis ) {
				LOGGER.warn("event append notifications of event storage '{}' have been withheld for {}s on {} stream(s): "
					+ "a writing transaction older than the appended events is still open somewhere in the cluster, "
					+ "holding pg_snapshot_xmin down, so the events are committed but not readable yet. Subscribers are "
					+ "woken as soon as it ends. To find it: SELECT pid, datname, now() - xact_start, query "
					+ "FROM pg_stat_activity WHERE backend_xid IS NOT NULL ORDER BY xact_start",
					PostgresEventStorageImpl.this.name, oldestWithheldForMillis / 1000, withheld.size());
				reportedStallSinceNanos = withheld.values().iterator().next().sinceNanos();
				reportVisibilityStall(true);
			}
		}

		/**
		 * Turns one payload from the channel into a notification, or nothing.
		 * <p>
		 * The channel is a database-wide name: any session in the database can {@code NOTIFY} on it, and the
		 * trigger of another release of this library may not agree with this one on the payload. So a
		 * payload that does not parse, or parses into something {@link EventReference} refuses (a null id,
		 * a position of 0), is logged and dropped -- caught as {@code RuntimeException} rather than as the
		 * parser's own type, because the conversion throws {@code IllegalArgumentException} and an escape
		 * from here would end the only monitor this storage has.
		 */
		Optional<AppendsToEventStoreNotification> parse ( String payload ) {
			try {
				return Optional.of(JSONMAPPER.readValue(payload, EventAppendedPostgresNotification.class).toNotification());
			} catch ( RuntimeException e ) {
				LOGGER.error("ignoring a notification on channel '{}event_appended' that is not a valid append notification: {} (payload: {})", prefix, e.getMessage(), payload);
				return Optional.empty();
			}
		}

		/** hands a notification whose events are readable to every listener; see {@link #notifyEach} */
		void deliver ( AppendsToEventStoreNotification notification ) {
			notifyEach(listeners, listener -> listener.notify(notification), LOGGER);
		}
	}
	
	
	class BookmarkPlacedMonitor implements Runnable {

		private static final Logger LOGGER = LoggerFactory.getLogger(BookmarkPlacedMonitor.class);

		private String name;
		private List<EventStoreListener> listeners;
		private DataSource monitoringDataSource;
		private CountDownLatch readyLatch;
		/** the outer storage's flag for this channel: true exactly while this monitor holds a live LISTEN */
		private final ChannelState listening = bookmarkMonitorListening;
		private final JsonMapper jsonMapper = JsonMapper.builder().build();

		public BookmarkPlacedMonitor ( String name, List<EventStoreListener> listeners, DataSource monitoringDataSource, CountDownLatch readyLatch ) {
			this.name = name;
			this.listeners = listeners;
			this.monitoringDataSource = monitoringDataSource;
			this.readyLatch = readyLatch;
		}

		@Override
		public void run() {
			Thread.currentThread().setName(name);

			LOGGER.info("starting ...");
			
			String listenStatement = "LISTEN %sbookmark_placed;".formatted(prefix);
			String unlistenStatement = "UNLISTEN %sbookmark_placed;".formatted(prefix);

			long retryDelayMs = INITIAL_RETRY_DELAY_MS;
			while ( !stopped.get() ) {

				try ( Connection monitorConnection = monitoringDataSource.getConnection(); Statement stmt = monitorConnection.createStatement() ){
					// Ensure connection is in the right state for LISTEN
					monitorConnection.setAutoCommit(true);
					// and give every read on it a deadline, the LISTEN included: this connection is held for
					// the life of the storage, and a socket whose peer has silently gone must not hold it forever
					boundMonitorReads(monitorConnection);

					stmt.execute(listenStatement);

					LOGGER.debug("... listening for bookmark updates.");
					if ( listening.compareAndSet(false, true) ) {
						LOGGER.info("bookmark notifications are available for event storage '{}'", PostgresEventStorageImpl.this.name);
					}
					readyLatch.countDown();

					PGConnection pgConn = monitorConnection.unwrap(PGConnection.class);
					MonitorLiveness liveness = new MonitorLiveness("bookmark_placed");

					retryDelayMs = INITIAL_RETRY_DELAY_MS;

					while ( !stopped.get() ) { // reuse single connection without returing in tot the pool

						LOGGER.debug("checking for notifications...");

						PGNotification[] notifications = pgConn.getNotifications(WAIT_FOR_NOTIFICATIONS_TIMEOUT); // returns as soon as a notification arrives, otherwise empty-handed after the poll slice
					    if (notifications != null && notifications.length > 0) {
					    	liveness.proven();   // whatever it says, it came from the server
					        for (PGNotification notification : notifications) {
					            LOGGER.debug("Received: {}", notification.getParameter());
					            parse(notification.getParameter()).ifPresent(this::deliver);
					        }
					    } else {
					    	liveness.probeIfSilent(monitorConnection);
					    }
					}

					// drop the registration so the connection is hygienic when returned to the pool
					try {
						stmt.execute(unlistenStatement);
					} catch (SQLException ue) {
						LOGGER.debug("UNLISTEN failed: {}", ue.getMessage());
					}

				} catch (SQLException | RuntimeException e) {
					// notifications stop the moment this connection does, whether that is at startup or an
					// hour in; say so before anything else, so the gauge never claims a channel is up while
					// this monitor is sitting in the backoff below. A RuntimeException here is a DataSource or
					// driver misbehaving, which is the same outage from where this monitor stands
					boolean wasListening = listening.getAndSet(false);
					if ( stopped.get() || Thread.currentThread().isInterrupted() ) {
						// shutting down: the connection was closed underneath us on purpose, nothing to report
						return;
					}
					if ( wasListening ) {
						LOGGER.warn("lost the notification connection of event storage '{}'; retrying with backoff. "
							+ "Until it is back, subscribers are not woken and projections only advance when run explicitly.",
							PostgresEventStorageImpl.this.name);
					}
					LOGGER.error(e.getMessage(), e);
					try {
						Thread.sleep(retryDelayMs);
						retryDelayMs = Math.min(retryDelayMs * 2, MAX_RETRY_DELAY_MS);
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
						return;
					}
				} finally {
					// however the try was left -- a stop, a caught failure, or something nothing above catches --
					// the connection is closed by now and the LISTEN gone with it, so the gauge has to say so.
					// Set here rather than only on the paths above, so that no exit can leave it reading 1 over
					// a monitor that is no longer there
					listening.set(false);
					LOGGER.debug("loop done.");
				}
			}
		}

		/**
		 * Turns one payload from the channel into a notification, or nothing; see
		 * {@link NewEventsAppendedMonitor#parse(String)} for why the catch is as wide as it is.
		 */
		Optional<BookmarkPlacedNotification> parse ( String payload ) {
			try {
				return Optional.of(jsonMapper.readValue(payload, BookmarkPlacedPostgresNotification.class).toNotification());
			} catch ( RuntimeException e ) {
				LOGGER.error("ignoring a notification on channel '{}bookmark_placed' that is not a valid bookmark notification: {} (payload: {})", prefix, e.getMessage(), payload);
				return Optional.empty();
			}
		}

		/** hands a notification to every listener; see {@link #notifyEach} */
		void deliver ( BookmarkPlacedNotification notification ) {
			LOGGER.debug("notification: {}", notification);
			notifyEach(listeners, listener -> listener.notify(notification), LOGGER);
		}
	}

	/**
	 * Hands one notification to every listener, containing whatever each throws.
	 * <p>
	 * The monitor calling this is the only one the storage has for its channel, so a listener ending it
	 * would silently stop notifications for every store, listener and projection attached to the
	 * storage. The catch is {@code Throwable}, not {@code Exception}: what a listener realistically
	 * throws besides an exception is an {@code AssertionError} from a test double, a
	 * {@code NoClassDefFoundError} after a hot reload, or a {@code StackOverflowError} in a projection,
	 * and none of those is the monitor's to die of. Each is logged at ERROR and the next listener still
	 * gets the notification.
	 */
	private static void notifyEach ( List<EventStoreListener> listeners, Consumer<EventStoreListener> notification, Logger logger ) {
		for ( EventStoreListener listener : listeners ) {
			try {
				notification.accept(listener);
			} catch ( Throwable t ) {
				logger.error("event store listener failed handling a notification: {}", t.getMessage(), t);
			}
		}
	}
	
	record EventAppendedPostgresNotification ( String streamContext, String streamPurpose, long eventPosition, long eventTx, String eventId ) { 
		public AppendsToEventStoreNotification toNotification ( ) {
			return new AppendsToEventStoreNotification ( 
					EventStreamId.forContext(streamContext).withPurpose(streamPurpose),
					EventReference.of(EventId.of(eventId), eventPosition, eventTx));
		}
	}

	/**
	 * The bookmark trigger's payload. The {@code readUpTo*} fields are null for a bookmark placed without a
	 * read position, and absent altogether from the payload of a trigger function older than the read
	 * position, which a {@code VALIDATE} or {@code NONE} deployment may still run: both read as a
	 * notification without one. The {@code event*} fields are null for the bookmark of a reader that has
	 * recorded a read position without handling anything yet, and read as a notification without a handled
	 * reference. The transactions arrive as JSON strings ({@code xid8} has no JSON type) and are parsed as
	 * unsigned.
	 */
	record BookmarkPlacedPostgresNotification ( String reader, Long eventPosition, String eventTx, String eventId,
			Long readUpToEventPosition, String readUpToEventTx, String readUpToEventId ) {
		public BookmarkPlacedNotification toNotification ( ) {
			return new BookmarkPlacedNotification (
					reader,
					reference(eventId, eventPosition, eventTx),
					reference(readUpToEventId, readUpToEventPosition, readUpToEventTx));
		}

		private static Optional<EventReference> reference ( String id, Long position, String tx ) {
			return id == null || position == null || tx == null
					? Optional.empty()
					: Optional.of(EventReference.of(EventId.of(id), position, Long.parseUnsignedLong(tx)));
		}
	}

	@Override
	public void subscribe(EventStoreListener listener) {
		checkNotClosed();
		// addIfAbsent, so re-registering the same listener does not double its notifications
		listeners.addIfAbsent(listener);
	}

	@Override
	public void unsubscribe(EventStoreListener listener) {
		// deliberately no checkNotClosed: unsubscribing from a closed storage is what an orderly
		// teardown looks like when the storage happened to be closed first, and it must not throw
		listeners.remove(listener);
	}

	/**
	 * The statement behind {@link #getBookmark} and {@link #getBookmarks}: the bookmark row joined to the
	 * event it names, so the reference read back carries the <em>store's</em> coordinates of that event.
	 * <p>
	 * A bookmark names a stored event by id and stores nothing else about it. The {@code (tx, position)}
	 * that cursor comparisons order by are a property of the event, answered here by one probe on the
	 * unique {@code event_id} index, which is what makes it impossible for a bookmark to carry coordinates
	 * that disagree with the event it names — and what lets a bookmarks table copied from another store
	 * (an import preserves ids and reassigns both ordering columns) stay valid as it stands. The
	 * alternative — storing the caller's {@code (tx, position)} beside the id — costs the join but
	 * stores a copy the foreign key never checks, so a bookmark could pass validation with a stored id
	 * and a wrong cursor.
	 * <p>
	 * Both joins are LEFT joins: either position may be absent. A bookmark without a read position has a
	 * {@code NULL} {@code read_up_to_event_id}, and the bookmark of a reader that has read the stream without
	 * handling anything a {@code NULL} {@code event_id}; an inner join on either would drop that row, and
	 * the reader with it. Where an id is present, the foreign key guarantees the event row is there.
	 * <p>
	 * Deliberately <em>not</em> behind the {@code pg_snapshot_xmin} barrier: the bookmark names an event
	 * the reader has already handled, and a reader is entitled to its own position whatever else is in
	 * flight. Package-private so the module's tests can pin its shape.
	 */
	static String bookmarkSql ( String prefix ) {
		return """
			SELECT b.reader, e.event_position, b.event_id, e.event_tx::text, b.updated_at, b.updated_tags,
			       b.read_up_to_event_id, r.event_position AS read_up_to_position, r.event_tx::text AS read_up_to_tx
			FROM %1$sbookmarks b
			LEFT JOIN %1$sevents e ON e.event_id = b.event_id
			LEFT JOIN %1$sevents r ON r.event_id = b.read_up_to_event_id
			""".formatted(prefix);
	}

	@Override
	public Optional<EventReference> getBookmark(String reader) {
		// the resume point: empty for a reader that has recorded a read position without handling anything
		return findBookmark(reader).flatMap(Bookmark::reference);
	}

	@Override
	public Optional<Bookmark> findBookmark(String reader) {
		checkNotClosed();
		String sql = bookmarkSql(prefix) + " WHERE b.reader = ?";

		try ( Connection readConnection = dataSource.getConnection() ) {
			readConnection.setAutoCommit(true);
			try (PreparedStatement stmt = readConnection.prepareStatement(sql)) {
				stmt.setString(1, reader);

				try (ResultSet rs = stmt.executeQuery()) {
					if (rs.next()) {
						return Optional.of(bookmarkFrom(rs));
					}
				}
			} catch (SQLException e) {
				throw bookmarkReadFailure("Failed to retrieve bookmark for reader: " + reader, e);
			}
		} catch (SQLException e) {
			throw new EventStorageException("Failed to close connection", e);
		}

		return Optional.empty();
	}

	@Override
	public List<Bookmark> getBookmarks() {
		checkNotClosed();
		String sql = bookmarkSql(prefix);

		List<Bookmark> bookmarks = new ArrayList<>();
		try ( Connection readConnection = dataSource.getConnection() ) {
			readConnection.setAutoCommit(true);
			try ( PreparedStatement stmt = readConnection.prepareStatement(sql);
			      ResultSet rs = stmt.executeQuery() ) {
				while ( rs.next() ) {
					bookmarks.add(bookmarkFrom(rs));
				}
			} catch ( SQLException e ) {
				throw bookmarkReadFailure("Failed to list bookmarks", e);
			}
		} catch ( SQLException e ) {
			throw new EventStorageException("Failed to close connection", e);
		}
		return bookmarks;
	}

	/** One row of {@link #bookmarkSql(String)}, both positions resolved to the store's own coordinates. */
	private static Bookmark bookmarkFrom ( ResultSet rs ) throws SQLException {
		String reader = rs.getString("reader");

		// each LEFT JOIN answers null coordinates for a position the bookmark does not hold -- the handled
		// event for a reader that has read without handling anything, the read position for one placed
		// without it; the foreign keys keep a present id from naming an event that is not there
		Optional<EventReference> reference = Optional.empty();
		String eventId = rs.getString("event_id");
		String eventTx = rs.getString("event_tx");
		if ( eventId != null && eventTx != null ) {
			reference = Optional.of(EventReference.of(new EventId(eventId), rs.getLong("event_position"), Long.parseUnsignedLong(eventTx)));
		}

		Optional<EventReference> readUpTo = Optional.empty();
		String readUpToId = rs.getString("read_up_to_event_id");
		String readUpToTx = rs.getString("read_up_to_tx");
		if ( readUpToId != null && readUpToTx != null ) {
			readUpTo = Optional.of(EventReference.of(new EventId(readUpToId), rs.getLong("read_up_to_position"), Long.parseUnsignedLong(readUpToTx)));
		}

		String[] tagsArray = new String[0];
		if ( rs.getArray("updated_tags") != null ) {
			tagsArray = (String[]) rs.getArray("updated_tags").getArray();
		}
		Tags tags = Tags.parse(tagsArray);

		OffsetDateTime updatedAtColumn = rs.getObject("updated_at", OffsetDateTime.class);
		Instant updatedAt = updatedAtColumn != null ? updatedAtColumn.toInstant() : Instant.EPOCH;

		return new Bookmark(reader, reference, readUpTo, tags, updatedAt);
	}

	/**
	 * A failed bookmark read, naming the migration when the table lacks the read position column: under
	 * {@code NONE} nothing validated the schema, and a bare "column does not exist" says neither why nor
	 * what to do.
	 */
	private EventStorageException bookmarkReadFailure ( String message, SQLException e ) {
		if ( isUndefinedColumn(e) ) {
			return new EventStorageException(missingReadUpToMessage(), e);
		}
		return new EventStorageException(message, e);
	}

	private String readPositionOnlyMigrationMessage ( ) {
		return ("Table %sbookmarks requires every bookmark to name a handled event: event_id is NOT NULL, or the check "
				+ BOOKMARKS_HANDLED_OR_READ_POSITION_CHECK + " is missing, so a reader that has read the stream without "
				+ "handling anything cannot record its read position. ENSURE relaxes it on the next start; otherwise migrate "
				+ "the table with: " + BOOKMARKS_READ_POSITION_ONLY_MIGRATION
				+ " and replace the notify_bookmark_placed function with the current body from ensure-schema.sql")
					.formatted(prefix, prefix, prefix);
	}

	private String missingReadUpToMessage ( ) {
		return ("Table %sbookmarks has no read_up_to_event_id column: a bookmark records the event up to which its "
				+ "reader has read the stream beside the last event it handled. ENSURE adds it on the next start; "
				+ "otherwise migrate the table with: " + BOOKMARKS_READ_UP_TO_MIGRATION).formatted(prefix, prefix, prefix, prefix, prefix, prefix);
	}

	
	@Override
	public void bookmark(String reader, EventReference eventReference, Tags tags ) {
		bookmark(reader, eventReference, null, tags);
	}

	@Override
	public void bookmark(String reader, EventReference eventReference, EventReference readUpTo, Tags tags ) {
		checkNotClosed();
		if ( eventReference == null ) {
			removeBookmark(reader);
		} else {
			place(reader, eventReference, readUpTo, tags);
		}
	}

	@Override
	public void bookmarkReadPosition(String reader, EventReference readUpTo, Tags tags ) {
		checkNotClosed();
		Objects.requireNonNull(readUpTo, "readUpTo must not be null");
		place(reader, null, readUpTo, tags);
	}

	/**
	 * The bookmark upsert. A {@code null} {@code eventReference} records the read position alone: the
	 * {@code COALESCE} keeps the handled event a row already names, in the same statement, so a read
	 * position placed alone never clears one — not even one a concurrent placement has just written — and a
	 * later placement naming a handled event fills it in.
	 */
	private void place(String reader, EventReference eventReference, EventReference readUpTo, Tags tags ) {
		// only the ids are stored: the position and transaction carried by either reference are the
		// caller's copy of what the event already says, and a read answers them from the event
		String sql = """
			INSERT INTO %1$sbookmarks AS b (reader, event_id, updated_at, updated_tags, read_up_to_event_id)
			VALUES (?, ?::uuid, CURRENT_TIMESTAMP, ?, ?::uuid )
			ON CONFLICT (reader)
			DO UPDATE SET
				event_id = COALESCE(EXCLUDED.event_id, b.event_id),
				updated_at = CURRENT_TIMESTAMP,
				updated_tags = EXCLUDED.updated_tags,
				read_up_to_event_id = EXCLUDED.read_up_to_event_id
		""".formatted(prefix);

		try (Connection writeConnection = dataSource.getConnection() ) {
			try {
				writeConnection.setAutoCommit(false);

				if ( tags == null ) {
					tags = Tags.none();
				}

				try ( PreparedStatement stmt = writeConnection.prepareStatement(sql) ) {
					stmt.setString(1, reader);
					stmt.setString(2, eventReference == null ? null : eventReference.id().value());

					// Convert tags to array
					String[] tagsArray = tags.toStrings().toArray(new String[0]);
					stmt.setArray(3, writeConnection.createArrayOf("text", (String[]) tagsArray));
					stmt.setString(4, readUpTo == null ? null : readUpTo.id().value());

					int rowsAffected = stmt.executeUpdate();
					if (rowsAffected == 0) {
						writeConnection.rollback();
						throw new EventStorageException("Failed to update bookmark for reader: " + reader);
					}
					writeConnection.commit();
				}
			} catch (SQLException e) {
				try {
					writeConnection.rollback();
				} catch (SQLException rollbackEx) {
					e.addSuppressed(rollbackEx);
				}
				if ( isBookmarkEventFkViolation(e) ) {
					// a bookmark is a position in this store's log, so a reference the store never
					// stored -- typically one from a different store or prefix -- is a caller error,
					// named as such rather than surfacing as an opaque SQL failure
					throw new EventStorageException(
						"Cannot place bookmark for reader '%s': %s does not reference an event stored in this event storage"
							.formatted(reader, eventReference), e);
				}
				if ( isBookmarkReadUpToFkViolation(e) ) {
					throw new EventStorageException(
						"Cannot place bookmark for reader '%s': read position %s does not reference an event stored in this event storage"
							.formatted(reader, readUpTo), e);
				}
				if ( isUndefinedColumn(e) ) {
					throw new EventStorageException(missingReadUpToMessage(), e);
				}
				if ( isHandledEventNotNullViolation(e) ) {
					// a read position placed alone, into a table from before a bookmark could name no handled
					// event. checkDatabase() reports it under VALIDATE; under NONE this is the first place it
					// shows, so name the migration rather than the column
					throw new EventStorageException(readPositionOnlyMigrationMessage(), e);
				}
				if ( isNotNullViolation(e) ) {
					// the other way this insert violates a NOT NULL: a bookmarks table from before bookmarks
					// were id-only still carries event_position / event_tx, which nothing binds any more.
					// checkDatabase() reports it under VALIDATE and ENSURE; under NONE this is the first
					// place it shows, so name the migration rather than the column
					throw new EventStorageException(
						("Failed to bookmark event for reader '%s': table %sbookmarks still carries the "
						+ "event_position/event_tx columns of a database created before bookmarks stored the "
						+ "event id only. Migrate it with: " + BOOKMARKS_ID_ONLY_MIGRATION)
							.formatted(reader, prefix, prefix), e);
				}
				throw new EventStorageException("Failed to bookmark event for reader: " + reader, e);
			}
		} catch (SQLException e) {
			throw new EventStorageException("Failed to close connection", e);
		}
	}

	@Override
	public void removeBookmark(String reader ) {
		checkNotClosed();
		String sql = """
			DELETE FROM %sbookmarks  
			WHERE reader = ?
		""".formatted(prefix); 
		
		try (Connection writeConnection = dataSource.getConnection() ) {
			try {
				writeConnection.setAutoCommit(false);
				
				try ( PreparedStatement stmt = writeConnection.prepareStatement(sql) ) {
					stmt.setString(1, reader);

					stmt.executeUpdate();
					writeConnection.commit();
				}
			} catch (SQLException e) {
				try {
					writeConnection.rollback();
				} catch (SQLException rollbackEx) {
					e.addSuppressed(rollbackEx);
				}
				throw new EventStorageException("Failed to remove bookmark for reader: " + reader, e);
			}
		} catch (SQLException e) {
			throw new EventStorageException("Failed to close connection", e);
		}
	}

	/*
	 * One short transaction on the ordinary pool: advisory lock (per lease, holds no transaction id),
	 * contender upsert, acquire-or-renew upsert, contender check, commit. Every temporal comparison is
	 * now() on the database server — no contender clock ever enters the SQL — and nothing here touches
	 * the events table or takes any lock an event query or append takes, so election traffic can
	 * neither delay event reads nor be stalled by the pg_snapshot_xmin visibility barrier.
	 */
	@Override
	public LeaseResponse requestLease ( LeaseRequest request ) {
		checkNotClosed();
		if ( request == null ) {
			throw new IllegalArgumentException("lease request must not be null");
		}
		try ( Connection connection = dataSource.getConnection() ) {
			try {
				connection.setAutoCommit(false);
				LeaseResponse response = requestLeaseIn(connection, request);
				connection.commit();
				return response;

			} catch (SQLException e) {
				try {
					connection.rollback();
				} catch (SQLException rollbackEx) {
					e.addSuppressed(rollbackEx);
				}
				if ( isLockTimeout(e) ) {
					throw new EventStorageException(lockTimedOut(
							"lease request for '%s' by '%s'".formatted(request.leaseName(), request.owner()), "the lease's lock"), e);
				}
				throw new EventStorageException("Failed to request lease '%s' for owner '%s'".formatted(request.leaseName(), request.owner()), e);
			}
		} catch (SQLException e) {
			throw new EventStorageException("Failed to close connection", e);
		}
	}

	/*
	 * Every request of the batch in one transaction on one connection: a contender renewing N leases
	 * takes one pooled connection for one commit, where N calls at once would take N connections from a
	 * pool the application's commands share. Each lease still takes its own advisory lock, and they are
	 * taken in the order of their keys whatever the order of the batch, so two contenders batching an
	 * overlapping set of leases always lock them in the same order and can wait on each other, never
	 * deadlock. The locks are held to the commit, which is what one transaction costs: the per-lease
	 * statements are milliseconds, and the batch's lease writes are the whole of the transaction. The
	 * answers are put back in the order of the requests.
	 */
	@Override
	public List<LeaseResponse> requestLeases ( List<LeaseRequest> requests ) {
		checkNotClosed();
		LeaseRequest.requireDistinctLeases(requests);
		if ( requests.isEmpty() ) {
			return List.of();
		}
		List<Integer> lockOrder = new ArrayList<>(requests.size());
		for ( int i = 0; i < requests.size(); i++ ) {
			lockOrder.add(i);
		}
		lockOrder.sort(java.util.Comparator.comparingLong((Integer i) -> leaseLockKey(requests.get(i).leaseName()))
				.thenComparing(i -> requests.get(i).leaseName()));

		try ( Connection connection = dataSource.getConnection() ) {
			try {
				connection.setAutoCommit(false);
				LeaseResponse[] responses = new LeaseResponse[requests.size()];
				for ( int i : lockOrder ) {
					responses[i] = requestLeaseIn(connection, requests.get(i));
				}
				connection.commit();
				return List.of(responses);

			} catch (SQLException e) {
				try {
					connection.rollback();
				} catch (SQLException rollbackEx) {
					e.addSuppressed(rollbackEx);
				}
				if ( isLockTimeout(e) ) {
					throw new EventStorageException(lockTimedOut(
							"lease requests for %d leases".formatted(requests.size()), "a lease's lock"), e);
				}
				throw new EventStorageException("Failed to request %d leases".formatted(requests.size()), e);
			}
		} catch (SQLException e) {
			throw new EventStorageException("Failed to close connection", e);
		}
	}

	/**
	 * One lease request inside the transaction open on {@code connection}: the lease's advisory lock,
	 * the contender upsert, the acquire-or-renew upsert and the contender check. Neither commits nor
	 * rolls back; the caller owns the transaction, so one request and a batch go through the same code.
	 */
	private LeaseResponse requestLeaseIn ( Connection connection, LeaseRequest request ) throws SQLException {
		String registerContender = """
			INSERT INTO %slease_contenders (lease_name, contender, priority, ttl_millis, heartbeat_at)
			VALUES (?, ?, ?, ?, now())
			ON CONFLICT (lease_name, contender)
			DO UPDATE SET
				priority = EXCLUDED.priority,
				ttl_millis = EXCLUDED.ttl_millis,
				heartbeat_at = now()
		""".formatted(prefix);

		// prune contender rows dead for many times their own ttl; opportunistic housekeeping only,
		// liveness below never depends on it
		String pruneContenders = """
			DELETE FROM %slease_contenders
			WHERE lease_name = ?
			  AND heartbeat_at < now() - (ttl_millis * 10 * interval '1 millisecond')
		""".formatted(prefix);

		// the WHERE keeps the update away from a live lease of another owner: the row only changes for
		// a renewal by the current owner or an acquisition of an expired lease. A renewal -- the same
		// owner, and the lease still live -- keeps the fencing token and acquired_at; every other
		// admitted update is an acquisition and bumps the token, the same owner re-acquiring its own
		// expired or released lease included: the lease was acquirable in between, and a holder paused
		// beyond its ttl (or a restarted process reusing its predecessor's owner id) must not carry on
		// under the token its earlier incarnation may still be stamping work with. The liveness test
		// is the negation of the expiry test in the WHERE, so the two cannot disagree on a row.
		String acquireOrRenew = """
			INSERT INTO %sleases AS l (lease_name, lease_owner, priority, fencing_token, ttl_millis, acquired_at, heartbeat_at)
			VALUES (?, ?, ?, 1, ?, now(), now())
			ON CONFLICT (lease_name)
			DO UPDATE SET
				lease_owner = EXCLUDED.lease_owner,
				priority = EXCLUDED.priority,
				fencing_token = CASE WHEN l.lease_owner = EXCLUDED.lease_owner AND l.heartbeat_at >= now() - (l.ttl_millis * interval '1 millisecond')
				                     THEN l.fencing_token ELSE l.fencing_token + 1 END,
				ttl_millis = EXCLUDED.ttl_millis,
				acquired_at = CASE WHEN l.lease_owner = EXCLUDED.lease_owner AND l.heartbeat_at >= now() - (l.ttl_millis * interval '1 millisecond')
				                   THEN l.acquired_at ELSE now() END,
				heartbeat_at = now()
			WHERE l.lease_owner = EXCLUDED.lease_owner
			   OR l.heartbeat_at < now() - (l.ttl_millis * interval '1 millisecond')
			RETURNING fencing_token
		""".formatted(prefix);

		String readHolder = """
			SELECT lease_owner, fencing_token
			FROM %sleases
			WHERE lease_name = ?
		""".formatted(prefix);

		String liveHigherPriorityContender = """
			SELECT EXISTS (
				SELECT 1
				FROM %slease_contenders
				WHERE lease_name = ?
				  AND contender <> ?
				  AND priority > ?
				  AND heartbeat_at >= now() - (ttl_millis * interval '1 millisecond')
			) AS waiting
		""".formatted(prefix);

		acquireAdvisoryLock(connection, ACQUIRE_LEASE_LOCK, leaseLockKey(request.leaseName()));

		try ( PreparedStatement stmt = connection.prepareStatement(registerContender) ) {
			stmt.setString(1, request.leaseName());
			stmt.setString(2, request.owner());
			stmt.setLong(3, request.priority());
			stmt.setLong(4, request.ttl().toMillis());
			stmt.executeUpdate();
		}

		try ( PreparedStatement stmt = connection.prepareStatement(pruneContenders) ) {
			stmt.setString(1, request.leaseName());
			stmt.executeUpdate();
		}

		Long ownFencingToken = null;
		try ( PreparedStatement stmt = connection.prepareStatement(acquireOrRenew) ) {
			stmt.setString(1, request.leaseName());
			stmt.setString(2, request.owner());
			stmt.setLong(3, request.priority());
			stmt.setLong(4, request.ttl().toMillis());
			try ( ResultSet rs = stmt.executeQuery() ) {
				if ( rs.next() ) {
					ownFencingToken = rs.getLong("fencing_token");
				}
			}
		}

		LeaseResponse response;
		if ( ownFencingToken == null ) {
			// filtered out by the WHERE: another owner holds a live lease. Read it for the
			// response — under the advisory lock nothing about this lease can change between
			// the two statements
			try ( PreparedStatement stmt = connection.prepareStatement(readHolder) ) {
				stmt.setString(1, request.leaseName());
				try ( ResultSet rs = stmt.executeQuery() ) {
					if ( !rs.next() ) {
						throw new EventStorageException("lease '%s' vanished between check and read; this cannot happen under the per-lease advisory lock".formatted(request.leaseName()));
					}
					response = new LeaseResponse(LeaseStatus.STANDBY, rs.getLong("fencing_token"), rs.getString("lease_owner"));
				}
			}
		} else {
			boolean stepDownRequested;
			try ( PreparedStatement stmt = connection.prepareStatement(liveHigherPriorityContender) ) {
				stmt.setString(1, request.leaseName());
				stmt.setString(2, request.owner());
				stmt.setLong(3, request.priority());
				try ( ResultSet rs = stmt.executeQuery() ) {
					rs.next();
					stepDownRequested = rs.getBoolean("waiting");
				}
			}
			LeaseStatus status = stepDownRequested ? LeaseStatus.LEADER_STEP_DOWN_REQUESTED : LeaseStatus.LEADER;
			response = new LeaseResponse(status, ownFencingToken, request.owner());
		}

		return response;
	}

	@Override
	public void releaseLease ( String leaseName, String owner ) {
		checkNotClosed();

		// backdate rather than delete: the fencing token must survive a release, or the next owner
		// would mint token 1 again and a superseded leader's stamp would look current
		String release = """
			UPDATE %sleases
			SET heartbeat_at = to_timestamp(0)
			WHERE lease_name = ? AND lease_owner = ?
		""".formatted(prefix);

		String withdrawContender = """
			DELETE FROM %slease_contenders
			WHERE lease_name = ? AND contender = ?
		""".formatted(prefix);

		try ( Connection connection = dataSource.getConnection() ) {
			try {
				connection.setAutoCommit(false);

				acquireAdvisoryLock(connection, ACQUIRE_LEASE_LOCK, leaseLockKey(leaseName));

				try ( PreparedStatement stmt = connection.prepareStatement(release) ) {
					stmt.setString(1, leaseName);
					stmt.setString(2, owner);
					stmt.executeUpdate();
				}

				try ( PreparedStatement stmt = connection.prepareStatement(withdrawContender) ) {
					stmt.setString(1, leaseName);
					stmt.setString(2, owner);
					stmt.executeUpdate();
				}

				connection.commit();

			} catch (SQLException e) {
				try {
					connection.rollback();
				} catch (SQLException rollbackEx) {
					e.addSuppressed(rollbackEx);
				}
				if ( isLockTimeout(e) ) {
					throw new EventStorageException(lockTimedOut(
							"lease release of '%s' by '%s'".formatted(leaseName, owner), "the lease's lock"), e);
				}
				throw new EventStorageException("Failed to release lease '%s' for owner '%s'".formatted(leaseName, owner), e);
			}
		} catch (SQLException e) {
			throw new EventStorageException("Failed to close connection", e);
		}
	}

	@Override
	public List<Lease> getLeases ( ) {
		checkNotClosed();
		String sql = """
			SELECT lease_name, lease_owner, priority, fencing_token, ttl_millis, acquired_at, heartbeat_at
			FROM %sleases
		""".formatted(prefix);

		List<Lease> leases = new ArrayList<>();
		try ( Connection readConnection = dataSource.getConnection() ) {
			readConnection.setAutoCommit(true);
			try ( PreparedStatement stmt = readConnection.prepareStatement(sql);
			      ResultSet rs = stmt.executeQuery() ) {
				while ( rs.next() ) {
					Instant acquiredAt = rs.getObject("acquired_at", OffsetDateTime.class).toInstant();
					Instant heartbeatAt = rs.getObject("heartbeat_at", OffsetDateTime.class).toInstant();
					leases.add(new Lease(
							rs.getString("lease_name"),
							rs.getString("lease_owner"),
							rs.getLong("priority"),
							rs.getLong("fencing_token"),
							acquiredAt,
							heartbeatAt,
							Duration.ofMillis(rs.getLong("ttl_millis"))));
				}
			} catch ( SQLException e ) {
				throw new EventStorageException("Failed to list leases", e);
			}
		} catch ( SQLException e ) {
			throw new EventStorageException("Failed to close connection", e);
		}
		return leases;
	}

	Limit effectiveLimit ( Limit softLimit ) {
		Limit result;
		if ( softLimit == null || softLimit.isNotSet() ) {
			if ( absoluteLimit != null && absoluteLimit.isSet() ) {
				result = Limit.to(absoluteLimit.value()+1);
			} else {
				result = Limit.none();
			}
		} else if ( absoluteLimit == null || absoluteLimit.isNotSet() ) {
			result = softLimit;
		} else if ( softLimit.value() <= absoluteLimit.value() ){
			result = softLimit;
		} else {
			throw new EventStorageException("query limit exceeds the configured absolute limit of %d".formatted(absoluteLimit.value()));
		}
		return result;
	}
	
	@Override
	public Optional<ShreddingCodec> shreddingCodec ( ) {
		return Optional.ofNullable(shreddingCodec);
	}

	@Override
	public String name() {
		return name;
	}

}
