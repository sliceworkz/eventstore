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
package org.sliceworkz.eventstore.infra.inmem.fs;

import java.nio.file.Path;

import org.sliceworkz.eventstore.EventStore;
import org.sliceworkz.eventstore.observability.EventStoreObserver;
import org.sliceworkz.eventstore.query.Limit;
import org.sliceworkz.eventstore.shredding.AesGcmShreddingCodec;
import org.sliceworkz.eventstore.shredding.ShreddingCodec;
import org.sliceworkz.eventstore.shredding.ShreddingKeyStore;
import org.sliceworkz.eventstore.spi.EventStorage;
import org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement;

/**
 * Factory interface for creating in-memory event storage instances with filesystem persistence.
 * <p>
 * This is an add-on to the standard in-memory event storage that persists events and bookmarks
 * as JSON files on the filesystem. Events are stored in memory for fast access and simultaneously
 * written to disk so they survive application restarts. On startup, previously persisted events
 * and bookmarks are reloaded into memory.
 * <p>
 * This implementation is ideal for local development where you want persistence across restarts
 * without needing a PostgreSQL database. Events are stored as human-readable JSON files that can
 * be inspected, edited, or deleted manually.
 *
 * <h2>Example Usage:</h2>
 * <pre>{@code
 * // Simple creation with default settings (stores in ./eventstore-data)
 * EventStore eventStore = InMemoryFsEventStorage.newBuilder().buildStore();
 *
 * // With custom directory
 * EventStore eventStore = InMemoryFsEventStorage.newBuilder()
 *     .directory("my-events")
 *     .buildStore();
 *
 * // With all options
 * EventStore eventStore = InMemoryFsEventStorage.newBuilder()
 *     .directory(Path.of("/tmp/my-eventstore"))
 *     .name("dev-store")
 *     .resultLimit(1000)
 *     .buildStore();
 * }</pre>
 *
 * <h2>File Layout:</h2>
 * <pre>
 * eventstore-data/
 *   events/
 *     0000000001-000001-0-2026-04-02-10-30-00-0000.json
 *     0000000002-000002-0-2026-04-02-10-30-01-0000.json
 *     ...
 *   bookmarks/
 *     my-projection.json
 *     ...
 * </pre>
 *
 * @see EventStorage
 * @see EventStore
 * @see org.sliceworkz.eventstore.infra.inmem.InMemoryEventStorage
 */
public interface InMemoryFsEventStorage {

	/**
	 * The name of the {@link org.sliceworkz.eventstore.observability.HealthCheck} this storage reports
	 * beside {@link org.sliceworkz.eventstore.observability.HealthCheck#OPEN OPEN}: whether the events and
	 * bookmarks directories are still writable, since every append and bookmark is written to a file as it
	 * happens. {@link org.sliceworkz.eventstore.observability.HealthStatus#DOWN DOWN} when either is not.
	 */
	String HEALTH_DIRECTORIES = "directories";

	static Builder newBuilder ( ) {
		return InMemoryFsEventStorage.Builder.newBuilder();
	}

	class Builder {

		private Path directory = Path.of("eventstore-data");
		private Limit limit = Limit.none();
		private EventStoreObserver observer = EventStoreObserver.NOOP;
		private ShreddingCodec shreddingCodec;
		private String name = "inmem-fs-%s".formatted(System.identityHashCode(this));
		private ShreddableValuePlacement shreddableValuePlacement = ShreddableValuePlacement.EMBEDDED;

		private Builder ( ) {

		}

		/**
		 * Sets the base directory for persisting events and bookmarks.
		 * <p>
		 * Events are stored under {@code <directory>/events/} and bookmarks under
		 * {@code <directory>/bookmarks/}. Directories are created automatically if they
		 * don't exist.
		 *
		 * @param directory the base directory path
		 * @return this Builder instance for method chaining
		 */
		public Builder directory ( Path directory ) {
			this.directory = directory;
			return this;
		}

		/**
		 * Sets the base directory for persisting events and bookmarks.
		 *
		 * @param directory the base directory path as a string
		 * @return this Builder instance for method chaining
		 * @see #directory(Path)
		 */
		public Builder directory ( String directory ) {
			this.directory = Path.of(directory);
			return this;
		}

		/**
		 * Configures an absolute limit on the number of results that can be returned by any query.
		 *
		 * @param absoluteLimit the maximum number of events any query can return (must be positive)
		 * @return this Builder instance for method chaining
		 */
		public Builder resultLimit ( int absoluteLimit ) {
			this.limit = Limit.to(absoluteLimit);
			return this;
		}

		/**
		 * Configures a custom name for this event storage instance.
		 *
		 * @param name the name to assign to this storage instance; must not be null or blank
		 * @return this Builder instance for method chaining
		 */
		public Builder name ( String name ) {
			this.name = name;
			return this;
		}

		/**
		 * Configures the observer this storage, and a store built on it, report to.
		 * <p>
		 * Honoured by {@link #build()} as much as by {@link #buildStore()}: the observer travels with the
		 * storage ({@link EventStorage#observer()}). Defaults to {@link EventStoreObserver#NOOP}.
		 *
		 * @param observer the observer; must not be null
		 * @return this Builder instance for method chaining
		 * @throws IllegalArgumentException if the observer is null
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
		 * Pair a file-backed store with a file-backed key store, or the events outlive the keys and every
		 * protected value reads as erased after a restart:
		 * <pre>{@code
		 * Path directory = Path.of("eventstore-data");
		 * EventStore store = InMemoryFsEventStorage.newBuilder()
		 *         .directory(directory)
		 *         .shredding(new InMemoryFsShreddingKeyStore(directory))
		 *         .buildStore();
		 * }</pre>
		 * Note what that colocation costs: the keys sit beside the ciphertext they protect, so anyone with
		 * the directory has both. That is acceptable for development and tests, which is what this storage
		 * is for; it is not a deployment posture.
		 * <p>
		 * The key store is the caller's to close.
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
		 * Where the ciphertext of a protected value appended or imported from now on is written: in the
		 * event's payload ({@link ShreddableValuePlacement#EMBEDDED}, the default), or beside the event, one
		 * file per value under {@code detached-values} in the storage's directory
		 * ({@link ShreddableValuePlacement#DETACHED}), where an erasure deletes it.
		 * <p>
		 * The storage reads both forms whatever it is set to, so a directory written under one setting is
		 * opened under the other with nothing to migrate.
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

		static Builder newBuilder ( ) {
			return new Builder();
		}

		/**
		 * Builds and returns the configured {@link EventStorage} implementation.
		 *
		 * @return a new InMemoryFsEventStorageImpl instance with the configured settings
		 */
		public EventStorage build ( ) {
			return new InMemoryFsEventStorageImpl(directory, name, limit, shreddingCodec, observer, shreddableValuePlacement);
		}

		/**
		 * Builds the storage and returns a fully configured {@link EventStore} instance.
		 *
		 * @return a new EventStore instance backed by file-persisted in-memory storage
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
