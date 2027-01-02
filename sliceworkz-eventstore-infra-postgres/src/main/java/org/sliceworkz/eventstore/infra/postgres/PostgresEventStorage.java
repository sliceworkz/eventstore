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

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Properties;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sliceworkz.eventstore.EventStore;
import org.sliceworkz.eventstore.observability.EventStoreObserver;
import org.sliceworkz.eventstore.query.Limit;
import org.sliceworkz.eventstore.infra.postgres.shredding.PostgresShreddingKeyStore;
import org.sliceworkz.eventstore.shredding.AesGcmShreddingCodec;
import org.sliceworkz.eventstore.shredding.ShreddingCodec;
import org.sliceworkz.eventstore.shredding.ShreddingKeyStore;
import org.sliceworkz.eventstore.spi.EventStorage;
import org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement;
import org.sliceworkz.eventstore.spi.EventStorageException;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.MetricsTrackerFactory;


/**
 * The PostgreSQL-backed {@link EventStorage}: the type {@link Builder#build()} returns, and the
 * {@link #newBuilder() builder} that creates one.
 * <p>
 * PostgresEventStorage is a production-ready {@link EventStorage} implementation that persists events
 * to a PostgreSQL database using JDBC. This implementation is fully compliant with the Dynamic Consistency
 * Boundary (DCB) specification and supports high-performance event querying, optimistic locking, and
 * real-time event notifications via PostgreSQL's LISTEN/NOTIFY mechanism.
 * <p>
 * The class behind this interface is not public. Everything a storage is configured with is a builder
 * setting, and everything it does is a method of {@link EventStorage}; the one thing this backend
 * answers beyond that contract — {@link #isNotificationsAvailable() whether its LISTEN/NOTIFY monitors
 * are up} — is declared here, so a health endpoint keeps the handle {@code build()} hands back and never
 * downcasts. The alternative — a public implementation class with public constructors, a {@code start()}
 * and the schema methods on the instance — loses because it offers a second way to build a storage that
 * skips the builder's version detection, the bounded wait for the monitors and the pool ownership rules,
 * and because every public member of it is one a consumer can come to depend on.
 * <p>
 * Key features:
 * <ul>
 *   <li><strong>Production-ready</strong>: Uses HikariCP for connection pooling and optimized prepared statements</li>
 *   <li><strong>Table prefixing</strong>: Supports table name prefixes for multi-tenancy or schema isolation</li>
 *   <li><strong>Schema initialization</strong>: Can automatically create required database tables and functions</li>
 *   <li><strong>Flexible configuration</strong>: Supports custom DataSource or automatic configuration from properties file</li>
 *   <li><strong>Monitoring support</strong>: Separate DataSource for monitoring queries to avoid connection pool contention</li>
 *   <li><strong>Result limiting</strong>: Configurable absolute limits to prevent unbounded query results</li>
 * </ul>
 * <p>
 * <strong>Database Configuration:</strong><br>
 * The builder takes its connections from, in order of precedence: a {@link Builder#dataSource(DataSource)
 * DataSource} you built; a {@link Builder#configuration(Properties) Properties} or a
 * {@link Builder#configuration(Path) file} you name; or, when neither is given, the {@code db.properties}
 * file {@link DataSourceFactory} finds at the first of these locations:
 * <ol>
 *   <li>the path in the system property {@code eventstore.db.config}</li>
 *   <li>the path in the environment variable {@code EVENTSTORE_DB_CONFIG}</li>
 *   <li>{@code ./db.properties} in the working directory</li>
 *   <li>{@code db.properties} at the root of the classpath</li>
 * </ol>
 * <p>
 * The properties file holds connection settings prefixed with {@code db.pooled.} for the main
 * connection pool and {@code db.nonpooled.} for the monitoring connections. See {@link DataSourceFactory}
 * for the format and the lookup.
 * <p>
 * <strong>Table Prefixing:</strong><br>
 * Table prefixes enable multiple isolated event stores within the same database schema. The prefix must:
 * <ul>
 *   <li>Contain only alphanumeric characters and underscores, and not start with a digit</li>
 *   <li>End with an underscore (e.g., "tenant1_", "test_")</li>
 *   <li>Be 32 characters or less</li>
 * </ul>
 * Tables created with a prefix include: {@code PREFIX_events}, {@code PREFIX_bookmarks}. The prefix is
 * an unquoted SQL identifier, so PostgreSQL folds it to lowercase, and the builder does the same: a
 * prefix of {@code "Tenant_"} names the tables {@code tenant_events} and {@code tenant_bookmarks}.
 *
 * <h2>Basic Usage Example:</h2>
 * <pre>{@code
 * // Using default configuration from db.properties file (default mode is ENSURE)
 * EventStore eventStore = PostgresEventStorage.newBuilder().buildStore();
 *
 * // Test environment: fresh schema every time, closed when the block ends
 * try ( EventStore eventStore = PostgresEventStorage.newBuilder()
 *         .recreateDatabase()
 *         .buildStore() ) {
 *     ...
 * }
 * }</pre>
 *
 * <h2>Lifecycle:</h2>
 * This storage runs two LISTEN/NOTIFY monitor threads, each holding a JDBC connection, and — unless you
 * supply a {@link DataSource} yourself — the connection pools behind them. A store that lives as long as
 * the process needs no explicit shutdown; one created per tenant, per test or per reload must be
 * {@link EventStorage#close() closed}, or its threads, connections and pools stay alive for good: the
 * running monitor threads keep the storage reachable, so garbage collection will not clean up after you.
 * <p>
 * Closing an {@link EventStore} does not close a storage you handed to it — a storage can back several
 * stores and usually outlives them. The store returned by {@link Builder#buildStore()} is the exception:
 * it created the storage and returns no other handle on it, so closing it closes both. A DataSource you
 * passed in is never closed; one this builder created is. See {@link EventStorage#close()} for the full
 * contract.
 *
 * <h2>Advanced Configuration Example:</h2>
 * <pre>{@code
 * // With custom DataSource and table prefix for multi-tenancy
 * DataSource customDataSource = // ... create your DataSource
 * DataSource monitoringDataSource = // ... create separate monitoring DataSource
 *
 * EventStorage storage = PostgresEventStorage.newBuilder()
 *     .name("tenant1-store")
 *     .dataSource(customDataSource)
 *     .monitoringDataSource(monitoringDataSource)
 *     .prefix("tenant1_")
 *     .resultLimit(10000)
 *     .databaseInitMode(DatabaseInitMode.VALIDATE)
 *     .build();
 * EventStore eventStore = EventStore.on(storage).build();
 * }</pre>
 *
 * <h2>Optional uuid-creator Dependency (PostgreSQL 16-17 only)</h2>
 * From PostgreSQL 18 onwards, event ids are generated server-side via the native
 * {@code uuidv7()} function. On older versions the library generates ids in Java using
 * {@code com.github.f4b6a3:uuid-creator}, which is therefore declared as an
 * <strong>optional</strong> Maven dependency.
 * <p>
 * Applications certain they will only ever connect to PostgreSQL 18+ may simply omit
 * this dependency from their build and the smaller dependency tree carries through.
 * Applications that may connect to PostgreSQL 16-17 must declare it explicitly:
 * <pre>{@code
 * <dependency>
 *     <groupId>com.github.f4b6a3</groupId>
 *     <artifactId>uuid-creator</artifactId>
 * </dependency>
 * }</pre>
 * If a legacy server is connected to but the dependency is missing, {@link Builder#build()}
 * fails fast with an {@link org.sliceworkz.eventstore.spi.EventStorageException} explaining
 * how to resolve it.
 *
 * @see EventStorage
 * @see EventStore
 * @see EventStore#on(EventStorage)
 * @see DataSourceFactory
 * @see HikariConfigurationUtil
 */
public interface PostgresEventStorage extends EventStorage {

	/**
	 * The {@link org.sliceworkz.eventstore.observability.HealthCheck} on the database itself: one round
	 * trip on the main {@code DataSource}, a pooled connection and {@code SELECT 1}, with the time it took
	 * as {@code roundTripMicros}. {@link org.sliceworkz.eventstore.observability.HealthStatus#DOWN DOWN}
	 * when it fails or does not answer within the timeout {@link #health(Duration)} is given. It says the
	 * database answers on a connection from the pool, not that this store's tables are intact; those are
	 * checked once, when the storage is built.
	 */
	String HEALTH_DATABASE = "database";

	/**
	 * The {@link org.sliceworkz.eventstore.observability.HealthCheck} on the append notification channel:
	 * {@link org.sliceworkz.eventstore.observability.HealthStatus#DEGRADED DEGRADED} while its monitor
	 * holds no live {@code LISTEN} — appends succeed, but no subscriber is woken.
	 */
	String HEALTH_EVENT_APPENDED_NOTIFICATIONS = "eventAppendedNotifications";

	/**
	 * The {@link org.sliceworkz.eventstore.observability.HealthCheck} on the bookmark notification channel:
	 * {@link org.sliceworkz.eventstore.observability.HealthStatus#DEGRADED DEGRADED} while its monitor
	 * holds no live {@code LISTEN} — bookmarks are placed, but no placement is announced.
	 */
	String HEALTH_BOOKMARK_PLACED_NOTIFICATIONS = "bookmarkPlacedNotifications";

	/**
	 * The {@link org.sliceworkz.eventstore.observability.HealthCheck} on the visibility barrier:
	 * {@link org.sliceworkz.eventstore.observability.HealthStatus#DEGRADED DEGRADED} once an append
	 * notification has been withheld for ten seconds, because a writing transaction older than the
	 * appended events is still open somewhere in the cluster and reads do not advance past it (see
	 * {@link org.sliceworkz.eventstore.observability.EventStoreObserver#visibilityStallChanged}).
	 * Reports {@code withheldStreams} and, while something is withheld, {@code withheldForMillis}. Only a
	 * store something is appended to can notice a stall, and while the append channel is down the age
	 * keeps growing, since what it withholds then is delivered no sooner.
	 */
	String HEALTH_VISIBILITY = "visibility";

	/**
	 * The {@link org.sliceworkz.eventstore.observability.HealthCheck} on the main connection pool, reported
	 * when it is a HikariCP pool — whoever created it. Its {@code active}, {@code idle}, {@code total},
	 * {@code max} and {@code waiting} connections, and
	 * {@link org.sliceworkz.eventstore.observability.HealthStatus#DEGRADED DEGRADED} while anyone is waiting
	 * for one: every connection is in use, so every operation of the store waits its turn.
	 */
	String HEALTH_CONNECTION_POOL = "connectionPool";

	/**
	 * The {@link org.sliceworkz.eventstore.observability.HealthCheck} on the monitoring connection pool,
	 * reported as {@link #HEALTH_CONNECTION_POOL} is, and only when the monitors have a pool of their own.
	 */
	String HEALTH_MONITORING_CONNECTION_POOL = "monitoringConnectionPool";

	/**
	 * Whether both LISTEN/NOTIFY monitors currently hold a live registration, i.e. whether appends and
	 * bookmark placements are reaching subscribers.
	 * <p>
	 * {@code false} means the storage is <em>degraded</em>, not broken: queries, appends and bookmarks all
	 * go through the main {@code DataSource} and keep working, but nothing wakes a subscriber, so
	 * projections only advance when run explicitly. The monitors retry with backoff, so this comes back to
	 * {@code true} on its own once the database is reachable again. A storage {@link Builder#build()}
	 * hands back answers {@code true}, since the build waits for the monitors and fails when they do not
	 * register in time; a {@link #close() closed} one answers {@code false} for good.
	 * <p>
	 * Intended for health endpoints, which find it, per channel and beside everything else this storage can
	 * judge, in {@link #health()} too. The same state is reported, per channel, to the storage's observer
	 * ({@link org.sliceworkz.eventstore.observability.EventStoreObserver#notificationChannelChanged}),
	 * which needs no reference to the storage at all.
	 *
	 * @return {@code true} if both monitors are listening
	 * @see Builder#notificationStartupTimeout(Duration)
	 */
	boolean isNotificationsAvailable ( );

	/**
	 * Creates a new builder for configuring a PostgreSQL event storage instance.
	 * <p>
	 * The builder provides a fluent API for configuring all aspects of the storage backend,
	 * including database connections, table prefixes, and initialization options.
	 *
	 * @return a new Builder instance with default settings
	 */
	public static Builder newBuilder ( ) {
		return PostgresEventStorage.Builder.newBuilder();
	}

	/**
	 * Builder for configuring and creating PostgreSQL event storage instances.
	 * <p>
	 * The Builder uses the following defaults:
	 * <ul>
	 *   <li><strong>name</strong>: "psql"</li>
	 *   <li><strong>prefix</strong>: "" (no prefix)</li>
	 *   <li><strong>dataSource</strong>: Auto-configured from db.properties if not provided</li>
	 *   <li><strong>monitoringDataSource</strong>: Defaults to same as dataSource, or separate non-pooled from db.properties</li>
	 *   <li><strong>databaseInitMode</strong>: {@link DatabaseInitMode#ENSURE} (create missing objects, validate)</li>
	 *   <li><strong>resultLimit</strong>: none (no absolute limit)</li>
	 * </ul>
	 * <p>
	 * Use the builder methods to customize these settings before calling {@link #build()} or {@link #buildStore()}.
	 *
	 * @see #build()
	 * @see #buildStore()
	 * @see DatabaseInitMode
	 */
	public static class Builder {

		private static final Logger LOGGER = LoggerFactory.getLogger(Builder.class);

		/**
		 * Major PostgreSQL version from which the native {@code uuidv7()} function is available.
		 * Servers reporting a lower major version use {@link PostgresLegacyEventStorageImpl}.
		 */
		static final int FIRST_NATIVE_UUIDV7_MAJOR_VERSION = 18;

		/**
		 * Oldest PostgreSQL major version this library supports.
		 * <p>
		 * The schema itself needs only 13 ({@code xid8}, {@code pg_current_xact_id()}), but nothing
		 * below 16 was ever exercised — and when it was, the conditional append turned out to have been
		 * failing outright on 15 and older for want of an alias on a {@code VALUES} subquery, which
		 * PostgreSQL made optional in 16. So 16 is both the oldest version with a support life worth
		 * committing to (13 went end-of-life in November 2025, 14 follows in November 2026, 15 in
		 * November 2027) and the oldest this library has ever actually worked on.
		 * <p>
		 * An older server is <em>warned about, not rejected</em>. Nothing is known to break on 13 or 14,
		 * and turning a library upgrade into a hard startup failure for someone running a working
		 * deployment would cost them more than the unsupported configuration does. The warning names the
		 * version so it shows up in the logs of exactly the deployments that need to plan an upgrade.
		 */
		static final int OLDEST_SUPPORTED_MAJOR_VERSION = 16;

		/**
		 * How long {@link #build()} waits for the monitors to register their {@code LISTEN} before deciding
		 * they are not going to, when {@link #notificationStartupTimeout(Duration)} has not been called.
		 * <p>
		 * Expiry fails the startup, so this errs generous: a database that is up answers in milliseconds, and
		 * the cost of being too impatient with one that is merely slow — a cold pool, a connection storm on a
		 * simultaneous restart — is an application that refuses to boot. It still has to be a deadline, since
		 * the monitors themselves have none.
		 */
		public static final Duration DEFAULT_NOTIFICATION_STARTUP_TIMEOUT = Duration.ofSeconds(10);

		/**
		 * How long an operation waits for one of the storage's advisory locks — the per-stream append lock
		 * a conditional append takes, the per-lease lock a lease request takes — before failing, when
		 * {@link #lockTimeout(Duration)} has not been called.
		 * <p>
		 * Generous on purpose, for the same reason {@link #DEFAULT_NOTIFICATION_STARTUP_TIMEOUT} is: the
		 * lock is held for the duration of one INSERT, so a healthy stream hands it over in milliseconds and
		 * even a queue of writers at one hot boundary clears in well under this. What it bounds is the other
		 * case — a holder that is not coming back — where the alternative to a deadline is every conditional
		 * append to that stream parking in a checked-out pool connection until the pool is empty.
		 */
		public static final Duration DEFAULT_LOCK_TIMEOUT = Duration.ofSeconds(10);

		/**
		 * How long a monitoring connection may go without traffic before the monitor asks the server whether
		 * it is still there, when {@link #notificationProbeInterval(Duration)} has not been called.
		 */
		public static final Duration DEFAULT_NOTIFICATION_PROBE_INTERVAL = Duration.ofSeconds(30);

		private String prefix = "";
		private String name = "psql";
		private DataSource dataSource;
		private DataSource monitoringDataSource;
		private Properties configuration;
		private DatabaseInitMode databaseInitMode = DatabaseInitMode.ENSURE;
		private Duration notificationStartupTimeout = DEFAULT_NOTIFICATION_STARTUP_TIMEOUT;
		private Duration lockTimeout = DEFAULT_LOCK_TIMEOUT;
		private Duration notificationProbeInterval = DEFAULT_NOTIFICATION_PROBE_INTERVAL;
		private ShreddableValuePlacement shreddableValuePlacement = ShreddableValuePlacement.DETACHED;
		private Limit limit = Limit.none();
		private EventStoreObserver observer = EventStoreObserver.NOOP;
		private MetricsTrackerFactory poolMetrics;
		private ShreddingCodec shreddingCodec;
		private boolean shreddingOnOwnDataSource;

		private Builder ( ) {

		}

		static Builder newBuilder ( ) {
			return new Builder ( );
		}

		/**
		 * Sets a descriptive name for this event storage instance.
		 * <p>
		 * The name is used for logging and monitoring purposes to distinguish between
		 * multiple event storage instances in the same application.
		 *
		 * @param name the name for this storage instance (e.g., "customer-events", "orders")
		 * @return this Builder for method chaining
		 */
		public Builder name ( String name ) {
			this.name = name;
			return this;
		}

		/**
		 * Sets the JDBC DataSource for database connections.
		 * <p>
		 * When a custom DataSource is provided, it will be used for both regular queries and
		 * monitoring queries. The monitoring DataSource will also be set to this DataSource
		 * unless explicitly overridden with {@link #monitoringDataSource(DataSource)}.
		 * <p>
		 * If no DataSource is provided, the builder creates one — and a separate one for monitoring —
		 * from the {@link #configuration(Properties) configuration} given to it, or from the
		 * {@code db.properties} file {@link DataSourceFactory#loadProperties()} finds.
		 * <p>
		 * The DataSource should be configured with connection pooling (e.g., HikariCP) for
		 * optimal performance.
		 *
		 * @param dataSource the JDBC DataSource to use for database connections
		 * @return this Builder for method chaining
		 * @see #monitoringDataSource(DataSource)
		 * @see DataSourceFactory
		 */
		public Builder dataSource ( DataSource dataSource ) {
			this.dataSource = dataSource;
			this.monitoringDataSource = dataSource;
			return this;
		}

		/**
		 * Sets a separate JDBC DataSource specifically for monitoring queries.
		 * <p>
		 * PostgreSQL's LISTEN/NOTIFY mechanism requires dedicated non-pooled connections.
		 * Using a separate DataSource for these monitoring operations prevents blocking
		 * of regular query operations and avoids issues with connection poolers like PgBouncer.
		 * <p>
		 * This DataSource is used for:
		 * <ul>
		 *   <li>Listening for event append notifications</li>
		 *   <li>Listening for bookmark update notifications</li>
		 * </ul>
		 * <p>
		 * If not set explicitly, defaults to the main DataSource. When the builder creates the DataSources
		 * itself from {@code db.properties}, the {@code db.nonpooled.} section becomes this one.
		 *
		 * @param monitoringDataSource the JDBC DataSource for monitoring operations
		 * @return this Builder for method chaining
		 * @see #dataSource(DataSource)
		 */
		public Builder monitoringDataSource ( DataSource monitoringDataSource ) {
			this.monitoringDataSource = monitoringDataSource;
			return this;
		}

		/**
		 * Supplies the database configuration directly, in the {@code db.properties} format, instead of
		 * having it looked up.
		 * <p>
		 * The builder creates its own pools from the {@code db.pooled.} and {@code db.nonpooled.} sections,
		 * exactly as it does from a file it finds itself, and closes them with the storage. This is the
		 * seam for configuration that lives somewhere other than a file — a framework's environment, a
		 * secrets manager — and for a process running several stores, each handed its own properties.
		 * Ignored when a {@link #dataSource(DataSource)} is set.
		 *
		 * @param configuration the connection properties, holding a {@code db.pooled.} section and a
		 *        {@code db.nonpooled.} section
		 * @return this Builder for method chaining
		 * @see DataSourceFactory
		 */
		public Builder configuration ( Properties configuration ) {
			this.configuration = Objects.requireNonNull(configuration, "configuration");
			return this;
		}

		/**
		 * Names the {@code db.properties} file to read, consulting none of the default locations.
		 * <p>
		 * Where {@code -Deventstore.db.config} points the whole JVM at one file, this points one
		 * builder at one file, so two stores in one process can be configured from two files. Ignored
		 * when a {@link #dataSource(DataSource)} is set.
		 *
		 * @param configurationFile the properties file
		 * @return this Builder for method chaining
		 * @throws EventStorageException if the file does not exist or cannot be read
		 * @see DataSourceFactory#loadProperties(Path)
		 */
		public Builder configuration ( Path configurationFile ) {
			return configuration(DataSourceFactory.loadProperties(configurationFile));
		}

		/**
		 * Sets the table name prefix for database schema isolation.
		 * <p>
		 * Table prefixes enable multiple independent event stores to coexist in the same
		 * PostgreSQL database schema. All tables created by this storage instance will be
		 * prefixed with the specified value.
		 * <p>
		 * <strong>Prefix requirements:</strong>
		 * <ul>
		 *   <li>Must contain only alphanumeric characters and underscores</li>
		 *   <li>Must not start with a digit</li>
		 *   <li>Must end with an underscore (e.g., "tenant1_", "test_")</li>
		 *   <li>Must be 32 characters or less</li>
		 *   <li>Can be empty string for no prefix</li>
		 * </ul>
		 * <p>
		 * Example table names with prefix "tenant1_": {@code tenant1_events}, {@code tenant1_bookmarks}
		 * <p>
		 * The prefix is used as an unquoted identifier, which PostgreSQL folds to lowercase, so the
		 * prefix is folded too: {@code "Tenant_"} and {@code "tenant_"} are the same store, on the
		 * tables {@code tenant_events} and {@code tenant_bookmarks}, and the log lines, the lock keys and
		 * the notification channels all carry the folded name. Nothing about the database is
		 * case-sensitive here, and nothing in this builder is either.
		 *
		 * @param prefix the table name prefix, or empty string for no prefix
		 * @return this Builder for method chaining
		 * @throws IllegalArgumentException if prefix does not meet requirements; raised by {@link #build()}
		 */
		public Builder prefix ( String prefix ) {
			this.prefix = prefix;
			return this;
		}

		/**
		 * Sets an absolute limit on the number of results that can be returned from a query.
		 * <p>
		 * This is a safety mechanism to prevent unbounded query results that could cause
		 * out-of-memory errors or performance issues. If a query would return more than
		 * this limit, an {@link org.sliceworkz.eventstore.spi.EventStorageException} is thrown.
		 * <p>
		 * The limit applies to all queries executed through this storage instance, including
		 * event stream queries and projections. Individual queries can specify lower limits,
		 * but cannot exceed this absolute limit.
		 * <p>
		 * When it is set, a query that carries no limit of its own is given {@code absoluteLimit + 1} as
		 * its {@code LIMIT}, so the read stays bounded and the extra row is what reveals the violation.
		 * <p>
		 * <b>Leaving it unset means queries are unbounded, not streamed.</b> A query is read in full
		 * before its {@link java.util.stream.Stream} is returned (see
		 * {@link org.sliceworkz.eventstore.stream.EventSource}), so a query with no limit of its own,
		 * against a storage with no absolute limit, issues a {@code SELECT} with no {@code LIMIT} and
		 * materialises every matching row in heap. Not setting this is the right choice when callers
		 * bound their own queries — as {@link org.sliceworkz.eventstore.projection.Projector} does, and
		 * as a paging loop does — and a way to run out of memory when they do not.
		 *
		 * @param absoluteLimit the maximum number of events that can be returned from any query
		 * @return this Builder for method chaining
		 * @see org.sliceworkz.eventstore.query.Limit
		 */
		public Builder resultLimit ( int absoluteLimit ) {
			this.limit = Limit.to(absoluteLimit);
			return this;
		}

		/**
		 * Sets the database initialization mode.
		 * <p>
		 * Controls how the database schema is handled during startup. See {@link DatabaseInitMode}
		 * for a description of each mode. The default is {@link DatabaseInitMode#ENSURE}.
		 * <p>
		 * <strong>Example usage:</strong>
		 * <pre>{@code
		 * // Default: create missing objects, validate
		 * EventStorage storage = PostgresEventStorage.newBuilder().build();
		 *
		 * // Production: trust the DBA, skip all checks
		 * EventStorage storage = PostgresEventStorage.newBuilder()
		 *     .databaseInitMode(DatabaseInitMode.NONE)
		 *     .build();
		 *
		 * // Startup validation only
		 * EventStorage storage = PostgresEventStorage.newBuilder()
		 *     .databaseInitMode(DatabaseInitMode.VALIDATE)
		 *     .build();
		 *
		 * // Test environment: fresh schema every time
		 * EventStorage storage = PostgresEventStorage.newBuilder()
		 *     .databaseInitMode(DatabaseInitMode.RECREATE)
		 *     .build();
		 * }</pre>
		 *
		 * @param mode the database initialization mode
		 * @return this Builder for method chaining
		 * @throws IllegalArgumentException if the mode is null
		 * @see DatabaseInitMode
		 */
		public Builder databaseInitMode ( DatabaseInitMode mode ) {
			if ( mode == null ) {
				throw new IllegalArgumentException("databaseInitMode must not be null");
			}
			this.databaseInitMode = mode;
			return this;
		}

		/**
		 * How long {@link #build()} waits for LISTEN/NOTIFY to be established before failing.
		 * <p>
		 * The monitors never fail by themselves — they retry with backoff, forever — so this wait needs a
		 * deadline, or an unreachable database hangs application startup silently. On expiry {@code build()}
		 * closes the storage and throws {@link EventStorageException}: an event-sourced application that is
		 * not told when events are appended does not have a working store, it has one whose read models
		 * quietly stop advancing, so there is deliberately no option to start anyway.
		 * <p>
		 * The default,
		 * {@link #DEFAULT_NOTIFICATION_STARTUP_TIMEOUT} (10 seconds), suits a
		 * database that is up. Raise it where startup legitimately races the database coming up — several
		 * services restarting at once, a cold pool — since the penalty for being too impatient is a refused
		 * boot.
		 * <p>
		 * This is most often hit where the monitoring DataSource is configured separately from the main one,
		 * which is the normal arrangement: LISTEN/NOTIFY does not survive a transaction pooler, so a
		 * deployment whose pooled DataSource works and whose direct one is firewalled reaches exactly this
		 * code path — and used to hang there.
		 * <pre>{@code
		 * EventStorage storage = PostgresEventStorage.newBuilder()
		 *     .notificationStartupTimeout(Duration.ofSeconds(30))
		 *     .build();
		 * }</pre>
		 *
		 * @param timeout how long to wait in total for both monitors; {@code null} restores the default
		 * @return this Builder for method chaining
		 * @see PostgresEventStorage#isNotificationsAvailable()
		 */
		public Builder notificationStartupTimeout ( Duration timeout ) {
			this.notificationStartupTimeout = timeout == null ? DEFAULT_NOTIFICATION_STARTUP_TIMEOUT : timeout;
			return this;
		}

		/**
		 * How long an operation waits for one of the storage's advisory locks — the per-stream lock a
		 * conditional append takes, the per-lease lock a lease request takes — before failing with
		 * {@link EventStorageException}, nothing written.
		 * <p>
		 * A healthy holder releases the lock within one INSERT, so this is never hit by contention; it is
		 * hit by a holder that has stalled, and without it every conditional append to that stream parks
		 * behind the holder inside a checked-out pool connection until the pool is empty and the whole
		 * store fails on the pool's connection timeout. With it the parked appends fail one at a time,
		 * naming the stream, and the store stays up for everything else. The default,
		 * {@link #DEFAULT_LOCK_TIMEOUT} (10 seconds), is generous on purpose;
		 * {@link Duration#ZERO} removes the bound. Set with {@code SET LOCAL}, so it never leaks to another
		 * statement on the pooled connection, and it does not cover the schema scripts' own lock.
		 * <pre>{@code
		 * EventStorage storage = PostgresEventStorage.newBuilder()
		 *     .lockTimeout(Duration.ofSeconds(3))
		 *     .build();
		 * }</pre>
		 *
		 * @param timeout the bound; {@code null} restores the default, zero waits without bound
		 * @return this Builder for method chaining
		 * @throws IllegalArgumentException for a negative timeout, or one PostgreSQL cannot represent
		 */
		public Builder lockTimeout ( Duration timeout ) {
			this.lockTimeout = PostgresEventStorageImpl.validateLockTimeout(timeout);
			return this;
		}

		/**
		 * How long a LISTEN/NOTIFY monitoring connection may stay silent before its monitor asks the
		 * server whether it is still there.
		 * <p>
		 * A monitor waits for notifications by reading its socket and sends nothing while it waits, so a
		 * socket whose peer has vanished without closing it — a dropped NAT or firewall state, a network
		 * partition, a crashed host — looks exactly like a quiet channel, indefinitely, with the
		 * {@code notifications.up} gauge reading 1. After this long without traffic the monitor sends one
		 * round trip, bounded by the 5-second network timeout every monitoring connection runs under, and
		 * drops a connection that does not answer for a new one. Traffic resets the interval, so a busy
		 * channel is never probed. The default, {@link #DEFAULT_NOTIFICATION_PROBE_INTERVAL} (30 seconds),
		 * notices a dead connection within about half a minute for two round trips a minute on an idle
		 * channel. TCP keepalive on the driver ({@code tcpKeepAlive=true}) is complementary rather than an
		 * alternative: it detects the same condition, but only after the operating system's keepalive
		 * time, which defaults to two hours on Linux and cannot be set through the driver.
		 *
		 * @param interval the interval; {@code null} restores the default
		 * @return this Builder for method chaining
		 * @throws IllegalArgumentException for a zero or negative interval
		 */
		public Builder notificationProbeInterval ( Duration interval ) {
			this.notificationProbeInterval = PostgresEventStorageImpl.validateNotificationProbeInterval(interval);
			return this;
		}

		/**
		 * Where the ciphertext of a protected value appended or imported from now on is written: beside the
		 * event in {@code <prefix>detached_values}, inserted by the same statement as the event
		 * ({@link ShreddableValuePlacement#DETACHED}, the default), or in the event's payload
		 * ({@link ShreddableValuePlacement#EMBEDDED}). An erasure deletes a detached value after destroying
		 * its key, so its ciphertext is gone from the database too, not only unreadable; a read of a page
		 * holding detached values costs one lookup on that table.
		 * <p>
		 * The storage reads both forms whatever it is set to, so switching needs no migration and a store
		 * holding both is normal. {@code ENSURE} creates the table whatever the setting. A
		 * {@code VALIDATE} or {@code NONE} deployment needs it created first, and its role needs a
		 * privilege on it: a storage set to detach, by default or not, refuses to start when the table is
		 * missing or hidden from its role, and naming {@code EMBEDDED} here is how a deployment does
		 * without it.
		 * <pre>{@code
		 * EventStorage storage = PostgresEventStorage.newBuilder()
		 *     .shredding()
		 *     .shreddableValuePlacement(ShreddableValuePlacement.EMBEDDED)
		 *     .build();
		 * }</pre>
		 *
		 * @param placement where new values are written
		 * @return this Builder for method chaining
		 * @throws IllegalArgumentException if placement is null
		 */
		public Builder shreddableValuePlacement ( ShreddableValuePlacement placement ) {
			if ( placement == null ) {
				throw new IllegalArgumentException("placement cannot be null.  Leave it unset for ShreddableValuePlacement.DETACHED");
			}
			this.shreddableValuePlacement = placement;
			return this;
		}

		/**
		 * Sets the database initialization mode to {@link DatabaseInitMode#VALIDATE}.
		 * <p>
		 * Validates that all required database objects exist and are correctly defined.
		 * No objects are created or modified.
		 * <p>
		 * This is a convenience method equivalent to
		 * {@code databaseInitMode(DatabaseInitMode.VALIDATE)}.
		 *
		 * @return this Builder for method chaining
		 * @see DatabaseInitMode#VALIDATE
		 * @see #databaseInitMode(DatabaseInitMode)
		 */
		public Builder validateDatabase ( ) {
			this.databaseInitMode = DatabaseInitMode.VALIDATE;
			return this;
		}

		/**
		 * Sets the database initialization mode to {@link DatabaseInitMode#ENSURE}.
		 * <p>
		 * Creates missing database objects if they do not exist, leaving existing objects
		 * untouched, then validates the schema. This is the default mode.
		 * <p>
		 * This is a convenience method equivalent to
		 * {@code databaseInitMode(DatabaseInitMode.ENSURE)}.
		 *
		 * @return this Builder for method chaining
		 * @see DatabaseInitMode#ENSURE
		 * @see #databaseInitMode(DatabaseInitMode)
		 */
		public Builder ensureDatabase ( ) {
			this.databaseInitMode = DatabaseInitMode.ENSURE;
			return this;
		}

		/**
		 * Sets the database initialization mode to {@link DatabaseInitMode#RECREATE}.
		 * <p>
		 * Drops all event store objects and recreates them from scratch.
		 * <strong>Warning:</strong> This is destructive — all existing event data will be lost.
		 * <p>
		 * This is a convenience method equivalent to
		 * {@code databaseInitMode(DatabaseInitMode.RECREATE)}.
		 *
		 * @return this Builder for method chaining
		 * @see DatabaseInitMode#RECREATE
		 * @see #databaseInitMode(DatabaseInitMode)
		 */
		public Builder recreateDatabase ( ) {
			this.databaseInitMode = DatabaseInitMode.RECREATE;
			return this;
		}

		/**
		 * Configures the observer this storage, and a store built on it, report to.
		 * <p>
		 * The storage reports its own lifecycle and the health of its two LISTEN/NOTIFY channels
		 * ({@link EventStoreObserver#notificationChannelChanged}: down from construction, up once listening,
		 * down again whenever a monitor loses its connection); the store built on it reports every operation.
		 * Honoured by {@link #build()} as much as by {@link #buildStore()}: the observer travels with the
		 * storage ({@link EventStorage#observer()}). Defaults to {@link EventStoreObserver#NOOP}: observation
		 * is opt-in.
		 *
		 * @param observer the observer; must not be null
		 * @return this Builder instance for method chaining
		 * @throws IllegalArgumentException if the observer is null
		 * @see EventStoreObserver
		 */
		public Builder observer ( EventStoreObserver observer ) {
			if ( observer == null ) {
				throw new IllegalArgumentException("observer cannot be null.  Leave it unset for EventStoreObserver.NOOP");
			}
			this.observer = observer;
			return this;
		}

		/**
		 * Publishes the connection-pool metrics of the HikariCP pools this storage uses through the given
		 * tracker factory — HikariCP's own seam, so the pools can report to whatever the application measures
		 * with (HikariCP ships one for Micrometer, {@code MicrometerMetricsTrackerFactory}, and one for the
		 * Prometheus client) without this library naming any of them.
		 * <p>
		 * Applied to both the main and the monitoring pool, when each is a {@link HikariDataSource}, whether
		 * the builder created it or it was supplied; a pool that already has a tracker keeps it. Not set by
		 * default: the pools then report nothing.
		 *
		 * @param poolMetrics the tracker factory; must not be null
		 * @return this Builder instance for method chaining
		 * @throws IllegalArgumentException if the factory is null
		 */
		public Builder poolMetrics ( MetricsTrackerFactory poolMetrics ) {
			if ( poolMetrics == null ) {
				throw new IllegalArgumentException("poolMetrics cannot be null.  Leave it unset for pools that report nothing");
			}
			this.poolMetrics = poolMetrics;
			return this;
		}

		/**
		 * Protects the {@link org.sliceworkz.eventstore.shredding.Shreddable} values in this store's
		 * events, keeping the keys in this store's own database.
		 * <p>
		 * The recommended setup for PostgreSQL. Keys go into {@code <prefix>shredding_keys} on the same
		 * {@code DataSource} as the events, so the schema machinery creates and validates the table along
		 * with the others and a physical backup carries both. A key is committed on a connection of its
		 * own before the append that seals under it begins, never in the append's transaction; the key
		 * store's javadoc has the ordering and what it guarantees.
		 * <pre>{@code
		 * try ( EventStore store = PostgresEventStorage.newBuilder()
		 *         .prefix("acme_")
		 *         .shredding()
		 *         .buildStore() ) {
		 *     …
		 *     // the person, under every category: art.17
		 *     store.erase("customer", "alice-42", ErasureReason.of("art.17 request #4711"));
		 *     // or one category only -- a DataSubject always names one, "default" unless set
		 *     store.eraseCategory(DataSubject.of("customer", "alice-42").withCategory("marketing"), ErasureReason.of("consent withdrawn"));
		 * }
		 * }</pre>
		 * Without shredding configured, registering an event type that declares a {@code Shreddable}
		 * component fails at stream creation rather than storing personal data in the clear.
		 * <p>
		 * Honoured by {@link #build()} as much as by {@link #buildStore()}: the codec travels with the
		 * storage ({@link EventStorage#shreddingCodec()}), so a store built on {@code build()}'s result
		 * through {@link EventStore#on(EventStorage)} protects and erases personal data
		 * too. That matters most for this overload, since the key store it stands for needs the
		 * {@code DataSource} the builder resolves — one loaded from {@code db.properties} is never handed
		 * out, so a caller could not construct it.
		 * <p>
		 * Note what colocation means for your threat model: an attacker with the database has both the
		 * ciphertext and the keys. What crypto-shredding still buys, and buys unconditionally, is that a
		 * <em>completed erasure</em> holds everywhere the ciphertext has already spread — old backups,
		 * write-ahead logs, replicas — which nulling a column never did. Where the keys must also be out
		 * of reach of whoever holds the database, pass a key store backed by a KMS or an HSM instead.
		 *
		 * @return this builder for method chaining
		 * @see org.sliceworkz.eventstore.infra.postgres.shredding.PostgresShreddingKeyStore
		 */
		public Builder shredding ( ) {
			this.shreddingOnOwnDataSource = true;
			return this;
		}

		/**
		 * Protects personal data with the shipped AES-256-GCM codec, holding keys in the given key store.
		 * <p>
		 * Use this to keep the encryption but put the keys somewhere else — Vault, a cloud KMS, an HSM,
		 * another database. The key store is the caller's to close, following the same rule this builder
		 * applies to a {@code DataSource}: what you pass in, you own. Honoured by {@link #build()} as much
		 * as by {@link #buildStore()} — see {@link #shredding()}.
		 *
		 * @param shreddingKeyStore where keys are minted, resolved and destroyed
		 * @return this builder for method chaining
		 */
		public Builder shredding ( ShreddingKeyStore shreddingKeyStore ) {
			this.shreddingCodec = AesGcmShreddingCodec.over(shreddingKeyStore);
			this.shreddingOnOwnDataSource = false;
			return this;
		}

		/**
		 * Protects personal data with a codec of your own, taking over encryption as well as key storage.
		 * <p>
		 * The seam for a codec that keeps key material inside an HSM and never lets it reach this JVM.
		 * Honoured by {@link #build()} as much as by {@link #buildStore()} — see {@link #shredding()}.
		 *
		 * @param shreddingCodec seals and unseals protected values
		 * @return this builder for method chaining
		 */
		public Builder shredding ( ShreddingCodec shreddingCodec ) {
			this.shreddingCodec = shreddingCodec;
			this.shreddingOnOwnDataSource = false;
			return this;
		}

		/**
		 * Builds and returns the configured storage.
		 * <p>
		 * The storage is created with all configured settings, against the implementation the connected
		 * server's version calls for. If no custom DataSource was provided, the pools are created from the
		 * {@link #configuration(Properties) configuration} given, or else from the {@code db.properties}
		 * file {@link DataSourceFactory#loadProperties()} finds.
		 * <p>
		 * The configured {@link DatabaseInitMode} determines how the database schema is handled:
		 * <ul>
		 *   <li>{@link DatabaseInitMode#NONE}: No schema operations</li>
		 *   <li>{@link DatabaseInitMode#VALIDATE}: Schema validation only</li>
		 *   <li>{@link DatabaseInitMode#ENSURE}: Create missing objects, then validate (default)</li>
		 *   <li>{@link DatabaseInitMode#RECREATE}: Drop and recreate all objects, then validate</li>
		 * </ul>
		 * <p>
		 * The returned storage can be passed to {@link EventStore#on(EventStorage)} to create an EventStore
		 * instance. It is returned as a {@link PostgresEventStorage} rather than as the {@link EventStorage}
		 * it also is, so that {@link PostgresEventStorage#isNotificationsAvailable()} is reachable on the
		 * handle a caller keeps, without a cast. Shredding configured on this builder travels with the storage
		 * ({@link EventStorage#shreddingCodec()}), and so does the observer ({@link EventStorage#observer()}),
		 * so a store built that way protects, erases and reports exactly as one from {@link #buildStore()} does.
		 * <p>
		 * The returned storage is already started: its LISTEN/NOTIFY monitor threads are running and
		 * holding connections. Close it with {@link EventStorage#close()} when done — and note that if no
		 * {@link #dataSource(DataSource)} was supplied, this method also creates the connection pools, and
		 * closing the storage is then the only thing that will ever close them.
		 *
		 * @return a configured, started storage backed by PostgreSQL
		 * @throws EventStorageException if no database configuration can be found, or schema operations fail
		 * @see #buildStore()
		 * @see EventStore#on(EventStorage)
		 */
		public PostgresEventStorage build ( ) {
			return build(resolveDataSources());
		}

		/**
		 * The pools one {@code build()} runs on, and whether it made them.
		 * <p>
		 * Resolved per call and never written back to the builder, which is what keeps the builder
		 * reusable: a second {@code build()} after a failed one must not find the pool the first one
		 * created and then closed, mistake it for a caller-supplied one, and start on it; and two
		 * successful builds must not share pools that only the first storage would ever close.
		 */
		private record ResolvedDataSources ( DataSource main, DataSource monitoring, boolean created ) { }

		private ResolvedDataSources resolveDataSources ( ) {
			// a DataSource we create here belongs to the storage, and is closed by EventStorage.close();
			// one the caller passed in stays the caller's, and is never touched
			if ( dataSource != null ) {
				return new ResolvedDataSources(dataSource, monitoringDataSource, false);
			}
			Properties dbProperties = configuration != null ? configuration : DataSourceFactory.loadProperties();
			DataSource main = DataSourceFactory.fromConfiguration(dbProperties, "pooled");
			if ( main == null ) {
				throw new EventStorageException("database configuration holds no 'db.pooled.' section");
			}
			DataSource monitoring = DataSourceFactory.fromConfiguration(dbProperties, "nonpooled");
			return new ResolvedDataSources(main, monitoring != null ? monitoring : main, true);
		}

		private PostgresEventStorage build ( ResolvedDataSources dataSources ) {
			DataSource dataSource = dataSources.main();
			DataSource monitoringDataSource = dataSources.monitoring();
			boolean createdDataSources = dataSources.created();

			if ( poolMetrics != null ) {
				trackPoolMetrics(dataSource);
				if ( monitoringDataSource != dataSource ) {
					trackPoolMetrics(monitoringDataSource);
				}
			}

			try {
				// validated and folded once, here, so the key store and the storage name the same table:
				// the storage folds it again in its constructor, but the key store takes it as given
				String prefix = PostgresEventStorageImpl.validatePrefix(this.prefix);

				boolean nativeUuidv7 = detectsNativeUuidv7Support(dataSource);

				// a key store on "this store's own database" can only be created once the DataSource is
				// resolved, which is why it is created here and not in shredding(). It shares that DataSource
				// and never closes it -- the storage does. The codec travels with the storage
				// (EventStorage.shreddingCodec()), so a store built on it through the factory finds it,
				// exactly as the one from buildStore() does
				ShreddingCodec codec = shreddingOnOwnDataSource
						? AesGcmShreddingCodec.over(PostgresShreddingKeyStore.on(dataSource, prefix))
						: shreddingCodec;

				PostgresEventStorageImpl result = nativeUuidv7
					? new PostgresEventStorageImpl(name, dataSource, monitoringDataSource, limit, prefix, createdDataSources, observer, codec)
					: new PostgresLegacyEventStorageImpl(name, dataSource, monitoringDataSource, limit, prefix, createdDataSources, observer, codec);


				result.lockTimeout(lockTimeout).notificationProbeInterval(notificationProbeInterval).shreddableValuePlacement(shreddableValuePlacement);

				// the setter folds the deprecated spelling into RECREATE, so this is every mode there is
				switch ( databaseInitMode ) {
					case NONE     -> { }
					case VALIDATE -> result.validateDatabase();
					case ENSURE   -> result.ensureDatabase();
					case RECREATE -> result.recreateDatabase();
				}
				// if we didn't fail until here, then we can start the executor threads. The wait for their
				// LISTEN is bounded: they retry forever rather than failing, so an unbounded wait here is
				// how an unreachable database used to hang startup with nothing logged
				result.start(notificationStartupTimeout);
				return result;
			} catch (RuntimeException e) {
				// version detection or schema handling failed: don't strand the pools we just created
				if ( createdDataSources ) {
					closeQuietly(dataSource);
					if ( monitoringDataSource != dataSource ) {
						closeQuietly(monitoringDataSource);
					}
				}
				throw e;
			}

		}

		private void trackPoolMetrics ( DataSource pool ) {
			if ( pool instanceof HikariDataSource hds ) {
				try {
					hds.setMetricsTrackerFactory(poolMetrics);
				} catch (IllegalStateException e) {
					// the pool already has a tracker, or is sealed: it keeps what it has
				}
			}
		}

		private static void closeQuietly ( DataSource dataSource ) {
			if ( dataSource instanceof AutoCloseable closeable ) {
				try {
					closeable.close();
				} catch (Exception e) {
					LOGGER.warn("failed to close a DataSource after a failed build(): {}", e.getMessage(), e);
				}
			}
		}

		/**
		 * Builds and returns a fully configured {@link EventStore} instance.
		 * <p>
		 * This is a convenience method that combines {@link #build()} with
		 * {@link EventStore#on(EventStorage)} to create a ready-to-use
		 * EventStore in a single call.
		 * <p>
		 * Equivalent to:
		 * <pre>{@code
		 * EventStorage storage = builder.build();
		 * EventStore eventStore = EventStore.on(storage).build();
		 * }</pre>
		 * <p>
		 * The returned EventStore is the only handle on the storage this creates, so it is also the only
		 * way to shut it down: {@link EventStore#close()} stops the monitor threads and closes the
		 * connection pools created here. Use try-with-resources unless the store is meant to live as long
		 * as the process.
		 *
		 * @return a fully configured EventStore backed by PostgreSQL
		 * @throws RuntimeException if database configuration cannot be loaded or schema initialization fails
		 * @see #build()
		 * @see EventStore#on(EventStorage)
		 */
		public EventStore buildStore ( ) {
			// the storage is created here and never handed to the caller, so the returned store owns it:
			// closing that store is the only way this storage will ever be closed
			EventStorage eventStorage = build();
			// the codec and the observer travel with the storage (EventStorage.shreddingCodec(), observer()),
			// so the store picks them up here exactly as a store built by the caller on build()'s result would
			return EventStore.owning(EventStore.on(eventStorage).build(), eventStorage);
		}

		/**
		 * Borrows a connection to read the server major version and decides whether the
		 * native {@code uuidv7()} function is available. Falls back to legacy on any error.
		 * Logs the chosen implementation explicitly in every branch — search the logs for
		 * {@code uuidv7} to find which impl was selected.
		 * <p>
		 * When the legacy path is selected, this also verifies that the optional
		 * {@code com.github.f4b6a3:uuid-creator} dependency is on the classpath; if not
		 * the build fails fast with an {@link EventStorageException} explaining how to add it.
		 */
		private static boolean detectsNativeUuidv7Support ( DataSource dataSource ) {
			try ( Connection connection = dataSource.getConnection() ) {
				int majorVersion = connection.getMetaData().getDatabaseMajorVersion();
				warnIfUnsupportedVersion(majorVersion);
				if ( majorVersion >= FIRST_NATIVE_UUIDV7_MAJOR_VERSION ) {
					LOGGER.info("PostgreSQL major version {} detected — using native server-side uuidv7() via {}",
						majorVersion, PostgresEventStorageImpl.class.getSimpleName());
					return true;
				}
				ensureLegacyUuidv7DependencyAvailable("PostgreSQL major version " + majorVersion);
				LOGGER.info("PostgreSQL major version {} detected — using Java-side uuidv7 generation via {}",
					majorVersion, PostgresLegacyEventStorageImpl.class.getSimpleName());
				return false;
			} catch (SQLException e) {
				ensureLegacyUuidv7DependencyAvailable("PostgreSQL version detection failed");
				LOGGER.warn("PostgreSQL version detection failed — falling back to Java-side uuidv7 generation via {}",
					PostgresLegacyEventStorageImpl.class.getSimpleName(), e);
				return false;
			}
		}

		/**
		 * Logs a warning when the server is older than {@link #OLDEST_SUPPORTED_MAJOR_VERSION}.
		 * <p>
		 * Deliberately not an exception: see the constant's javadoc for why an unsupported version is
		 * reported rather than refused.
		 *
		 * @param majorVersion the server's major version, as reported by the driver
		 */
		private static void warnIfUnsupportedVersion ( int majorVersion ) {
			if ( majorVersion < OLDEST_SUPPORTED_MAJOR_VERSION ) {
				LOGGER.warn("PostgreSQL major version {} is older than the oldest supported version {} — "
					+ "this configuration is untested and unsupported; plan an upgrade",
					majorVersion, OLDEST_SUPPORTED_MAJOR_VERSION);
			}
		}

		/**
		 * Verifies that the optional uuid-creator dependency required by the legacy
		 * implementation is available, throwing {@link EventStorageException} with a
		 * clear remediation message otherwise.
		 */
		private static void ensureLegacyUuidv7DependencyAvailable ( String reason ) {
			try {
				Class.forName("com.github.f4b6a3.uuid.UuidCreator");
			} catch (ClassNotFoundException e) {
				throw new EventStorageException(
					"%s — Java-side uuidv7 generation is required, but the optional 'com.github.f4b6a3:uuid-creator' dependency is missing from the classpath. "
					.formatted(reason)
					+ "Either add it to your application's build (see PostgresEventStorage Javadoc for the dependency snippet), "
					+ "or upgrade the PostgreSQL server to version " + FIRST_NATIVE_UUIDV7_MAJOR_VERSION + "+ for native uuidv7() support."
				);
			}
		}

	}

}
