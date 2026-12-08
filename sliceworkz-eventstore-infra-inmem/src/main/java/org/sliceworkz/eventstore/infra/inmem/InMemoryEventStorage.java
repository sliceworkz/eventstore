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
package org.sliceworkz.eventstore.infra.inmem;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.sliceworkz.eventstore.EventStore;
import org.sliceworkz.eventstore.events.Bookmark;
import org.sliceworkz.eventstore.observability.EventStoreObserver;
import org.sliceworkz.eventstore.query.Limit;
import org.sliceworkz.eventstore.shredding.AesGcmShreddingCodec;
import org.sliceworkz.eventstore.shredding.ShreddingCodec;
import org.sliceworkz.eventstore.shredding.ShreddingKeyStore;
import org.sliceworkz.eventstore.spi.EventStorage;
import org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement;
import org.sliceworkz.eventstore.spi.EventStorage.StoredEvent;

/**
 * Factory interface for creating in-memory event storage instances for development and testing purposes.
 * <p>
 * InMemoryEventStorage provides a non-persistent, thread-safe implementation of the {@link EventStorage} interface
 * that stores all events in memory. This implementation is ideal for development, testing, and prototyping but
 * should NOT be used in production environments as all data is lost when the application restarts.
 * <p>
 * This storage implementation supports all features of the EventStore API including:
 * <ul>
 *   <li>Event querying with filters and limits</li>
 *   <li>Optimistic locking via {@link org.sliceworkz.eventstore.stream.AppendCriteria}</li>
 *   <li>Event subscriptions and listeners</li>
 *   <li>Bookmarking for event processing</li>
 *   <li>Tag-based event retrieval for Dynamic Consistency Boundaries (DCB)</li>
 * </ul>
 * <p>
 * The in-memory storage uses a simple list-based structure with synchronization to ensure thread safety.
 * All events are stored in append-only order with immutable references, making it a faithful implementation
 * of event sourcing principles.
 *
 * <h2>Example Usage:</h2>
 * <pre>{@code
 * // Simple creation with default settings
 * EventStorage storage = InMemoryEventStorage.newBuilder().build();
 * EventStore eventStore = EventStore.on(storage).build();
 *
 * // Convenience method to get EventStore directly
 * EventStore eventStore = InMemoryEventStorage.newBuilder().buildStore();
 *
 * // With result limit for query protection
 * EventStore eventStore = InMemoryEventStorage.newBuilder()
 *     .resultLimit(1000)
 *     .buildStore();
 *
 * // Using the event store
 * EventStreamId streamId = EventStreamId.forContext("customer").withPurpose("123");
 * EventStream<CustomerEvent> stream = eventStore.getEventStream(streamId, CustomerEvent.class);
 *
 * stream.append(
 *     AppendCriteria.none(),
 *     Event.of(new CustomerRegistered("John"), Tags.of("region", "EU"))
 * );
 *
 * List<Event<CustomerEvent>> events = stream.query(EventFilter.matchAll());
 * }</pre>
 *
 * <h2>Thread Safety:</h2>
 * The in-memory storage implementation is fully thread-safe. All append and query operations are synchronized
 * to ensure consistency, especially for optimistic locking scenarios where queries and appends must be atomic.
 *
 * <h2>Limitations:</h2>
 * <ul>
 *   <li>Data is not persisted - all events are lost on application restart</li>
 *   <li>Not suitable for production use</li>
 *   <li>Memory consumption grows with event count (no cleanup mechanism)</li>
 *   <li>Performance may degrade with very large event logs (millions of events)</li>
 * </ul>
 *
 * @see EventStorage
 * @see EventStore
 * @see EventStore#on(EventStorage)
 */
public interface InMemoryEventStorage {

	/**
	 * Creates a new builder instance for configuring and creating an in-memory event storage.
	 * <p>
	 * This is the entry point for creating InMemoryEventStorage instances. The builder allows
	 * configuring various options before building the storage implementation.
	 *
	 * @return a new Builder instance with default settings
	 * @see Builder
	 */
	public static Builder newBuilder ( ) {
		return InMemoryEventStorage.Builder.newBuilder();
	}

	/**
	 * Builder for creating and configuring InMemoryEventStorage instances.
	 * <p>
	 * The Builder provides a fluent API for configuring the in-memory storage before instantiation.
	 * Currently supported configuration options include:
	 * <ul>
	 *   <li>Result limits for query protection</li>
	 * </ul>
	 * <p>
	 * The builder offers two methods for obtaining the final product:
	 * <ul>
	 *   <li>{@link #build()} - Returns the raw {@link EventStorage} implementation</li>
	 *   <li>{@link #buildStore()} - Convenience method that returns a fully configured {@link EventStore}</li>
	 * </ul>
	 *
	 * <h2>Example Usage:</h2>
	 * <pre>{@code
	 * // Build with default settings
	 * EventStore store = InMemoryEventStorage.newBuilder().buildStore();
	 *
	 * // Build with query result limit
	 * EventStore store = InMemoryEventStorage.newBuilder()
	 *     .resultLimit(1000)
	 *     .buildStore();
	 *
	 * // Build EventStorage directly (advanced usage)
	 * EventStorage storage = InMemoryEventStorage.newBuilder()
	 *     .resultLimit(500)
	 *     .build();
	 * EventStore store = EventStore.on(storage).build();
	 * }</pre>
	 *
	 * @see InMemoryEventStorage
	 * @see EventStorage
	 * @see EventStore
	 */
	public static class Builder {
		
		private Limit limit = Limit.none();
		private EventStoreObserver observer = EventStoreObserver.NOOP;
		private ShreddingCodec shreddingCodec;
		private String name = "inmem-%s".formatted(System.identityHashCode(this)); // default unique name in case different objects are used
		private List<StoredEvent> initialEvents = List.of();
		private Map<String, Bookmark> initialBookmarks = Map.of();
		private ShreddableValuePlacement shreddableValuePlacement = ShreddableValuePlacement.EMBEDDED;
		private DetachedValueStore detachedValueStore;
		private Consumer<List<StoredEvent>> storedEvents;

		
		private Builder ( ) {

		}

		/**
		 * Configures an absolute limit on the number of results that can be returned by any query.
		 * <p>
		 * This setting provides protection against unbounded queries that could consume excessive memory.
		 * When set, any query that would return more than this number of events will throw an
		 * {@link org.sliceworkz.eventstore.spi.EventStorageException}.
		 * <p>
		 * The absolute limit acts as a hard ceiling - even if a query specifies a higher limit via
		 * {@link Limit}, the absolute limit will take precedence.
		 * <p>
		 * <b>Leaving it unset means queries are unbounded, not streamed.</b> A query is read in full
		 * before its {@link java.util.stream.Stream} is returned (see
		 * {@link org.sliceworkz.eventstore.stream.EventSource}), so a query that carries no limit of its
		 * own against a storage with no absolute limit reads every matching event into heap. Not setting
		 * this is the right choice when callers bound their own queries — as
		 * {@link org.sliceworkz.eventstore.projection.Projector} does — and a way to run out of memory
		 * when they do not.
		 *
		 * @param absoluteLimit the maximum number of events any query can return (must be positive)
		 * @return this Builder instance for method chaining
		 * @throws IllegalArgumentException if absoluteLimit is negative or zero
		 * @see Limit
		 */
		public Builder resultLimit ( int absoluteLimit ) {
			this.limit = Limit.to(absoluteLimit);
			return this;
		}

		/**
		 * Configures a custom name for this in-memory event storage instance.
		 * <p>
		 * The name is used for identification in logging, observations, and debugging purposes.
		 * If not specified, a default unique name is generated based on the builder's identity hash code
		 * in the format "inmem-{hashcode}".
		 *
		 * @param name the name to assign to this storage instance; must not be null or blank
		 * @return this Builder instance for method chaining
		 * @throws IllegalArgumentException if name is null or blank (validated at build time)
		 */
		public Builder name ( String name ) {
			this.name = name;
			return this;
		}

		/**
		 * Configures the observer this storage, and a store built on it, report to.
		 * <p>
		 * The storage reports its own lifecycle; the store built on it reports every operation. Honoured by
		 * {@link #build()} as much as by {@link #buildStore()}: the observer travels with the storage
		 * ({@link EventStorage#observer()}), so a store built on {@code build()}'s result with
		 * {@code EventStore.on(storage)} reports to it too. Defaults to {@link EventStoreObserver#NOOP}:
		 * observation is opt-in.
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
		 * Protects the {@link org.sliceworkz.eventstore.shredding.Shreddable} values in this store's
		 * events with the shipped AES-256-GCM codec, holding keys in the given key store.
		 * <p>
		 * Without this, registering an event type that declares a {@code Shreddable} component fails at
		 * stream creation rather than storing personal data in the clear.
		 * <pre>{@code
		 * EventStore store = InMemoryEventStorage.newBuilder()
		 *         .shredding(new InMemoryShreddingKeyStore())
		 *         .buildStore();
		 * }</pre>
		 * The key store is the caller's to close, following the same rule the library applies to a
		 * {@code DataSource}: what you pass in, you own.
		 *
		 * Honoured by {@link #build()} as much as by {@link #buildStore()}: the codec travels with the
		 * storage ({@link EventStorage#shreddingCodec()}), so a store built on {@code build()}'s result
		 * through {@link EventStore#on(EventStorage)} protects and erases personal data too.
		 *
		 * @param shreddingKeyStore where keys are minted, resolved and destroyed
		 * @return this builder for method chaining
		 */
		public Builder shredding ( ShreddingKeyStore shreddingKeyStore ) {
			this.shreddingCodec = AesGcmShreddingCodec.over(shreddingKeyStore);
			return this;
		}

		/**
		 * Protects personal data with a codec of your own, taking over encryption as well as key storage.
		 *
		 * Honoured by {@link #build()} as much as by {@link #buildStore()} — see
		 * {@link #shredding(ShreddingKeyStore)}.
		 *
		 * @param shreddingCodec seals and unseals protected values
		 * @return this builder for method chaining
		 */
		public Builder shredding ( ShreddingCodec shreddingCodec ) {
			this.shreddingCodec = shreddingCodec;
			return this;
		}

		/**
		 * Configures initial events to preload into the in-memory event storage at construction time.
		 * <p>
		 * This is useful for restoring previously persisted events, for example when wrapping the
		 * in-memory storage with a file-persistence layer.
		 *
		 * @param initialEvents the list of stored events to preload (must not be null)
		 * @return this Builder instance for method chaining
		 */
		public Builder initialEvents ( List<StoredEvent> initialEvents ) {
			this.initialEvents = initialEvents;
			return this;
		}

		/**
		 * Where the ciphertext of a protected value appended or imported from now on is written: in the
		 * event's payload ({@link ShreddableValuePlacement#EMBEDDED}, the default), or beside the event
		 * ({@link ShreddableValuePlacement#DETACHED}), where an erasure deletes it.
		 * <p>
		 * The storage reads both forms whatever it is set to, as the PostgreSQL storage does, so the
		 * setting can change between two runs of a storage that keeps its events (the file-backed one)
		 * with nothing to migrate.
		 *
		 * @param placement where new values are written
		 * @return this Builder instance for method chaining
		 * @throws IllegalArgumentException if placement is null
		 */
		public Builder shreddableValuePlacement ( ShreddableValuePlacement placement ) {
			if ( placement == null ) {
				throw new IllegalArgumentException("placement cannot be null.  Leave it unset for ShreddableValuePlacement.EMBEDDED");
			}
			this.shreddableValuePlacement = placement;
			return this;
		}

		/**
		 * Where the values held beside the events are kept, in place of a map in memory. For a storage
		 * that persists what it holds, such as the file-backed one; its values are loaded into it
		 * before the storage is built.
		 *
		 * @param detachedValueStore the store, called under the storage's monitor
		 * @return this Builder instance for method chaining
		 */
		public Builder detachedValueStore ( DetachedValueStore detachedValueStore ) {
			this.detachedValueStore = detachedValueStore;
			return this;
		}

		/**
		 * Is told of the events of every append and import as they are stored -- a detached value's
		 * envelope holding its reference, not its ciphertext -- under the storage's monitor, once their
		 * values have been {@linkplain DetachedValueStore#store stored} and before anyone is notified.
		 * For a storage that persists what it holds, such as the file-backed one.
		 *
		 * @param storedEvents told of each batch stored
		 * @return this Builder instance for method chaining
		 */
		public Builder onEventsStored ( Consumer<List<StoredEvent>> storedEvents ) {
			this.storedEvents = storedEvents;
			return this;
		}

		/**
		 * Configures initial bookmarks to preload into the in-memory event storage at construction time.
		 * <p>
		 * This is useful for restoring previously persisted bookmarks, for example when wrapping the
		 * in-memory storage with a file-persistence layer.
		 *
		 * @param initialBookmarks a map of reader name to bookmark (must not be null)
		 * @return this Builder instance for method chaining
		 */
		public Builder initialBookmarks ( Map<String, Bookmark> initialBookmarks ) {
			this.initialBookmarks = initialBookmarks;
			return this;
		}
		
		/**
		 * Creates a new builder instance for configuring an in-memory event storage.
		 * <p>
		 * This factory method is the entry point for the builder pattern. It creates a new
		 * Builder with default settings that can be further configured before calling
		 * {@link #build()} or {@link #buildStore()}.
		 *
		 * @return a new Builder instance with default settings
		 */
		public static Builder newBuilder ( ) {
			return new Builder();
		}

		/**
		 * Builds and returns the configured {@link EventStorage} implementation.
		 * <p>
		 * The storage is created with all the configured settings; the class behind it is not public,
		 * since nothing it does is beyond the {@link EventStorage} contract. The returned EventStorage can
		 * then be passed to {@link EventStore#on(EventStorage)} to obtain an EventStore.
		 * <p>
		 * For convenience, consider using {@link #buildStore()} instead, which performs
		 * both steps in one call.
		 *
		 * @return a new in-memory storage with the configured settings
		 * @see #buildStore()
		 * @see EventStorage
		 */
		public EventStorage build ( ) {
			return new InMemoryEventStorageImpl(name, limit, initialEvents, initialBookmarks, shreddingCodec, observer,
					shreddableValuePlacement,
					detachedValueStore == null ? DetachedValueStore.inMemory() : detachedValueStore,
					storedEvents == null ? events -> { } : storedEvents);
		}

		/**
		 * Builds the storage and returns a fully configured {@link EventStore} instance.
		 * <p>
		 * This convenience method combines {@link #build()} and {@link EventStore#on(EventStorage)}
		 * in a single call, providing a streamlined way to create a ready-to-use EventStore.
		 * <p>
		 * This is the recommended method for most use cases where you want to quickly set up
		 * an in-memory event store for development or testing.
		 * <p>
		 * Example:
		 * <pre>{@code
		 * // Create event store with defaults
		 * EventStore store = InMemoryEventStorage.newBuilder().buildStore();
		 *
		 * // Create event store with result limit
		 * EventStore store = InMemoryEventStorage.newBuilder()
		 *     .resultLimit(1000)
		 *     .buildStore();
		 * }</pre>
		 *
		 * @return a new EventStore instance backed by in-memory storage
		 * @see #build()
		 * @see EventStore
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
	}
	
}
