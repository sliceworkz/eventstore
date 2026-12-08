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
package org.sliceworkz.eventstore.testing;

import java.util.Optional;

import javax.sql.DataSource;

import org.sliceworkz.eventstore.infra.inmem.shredding.InMemoryShreddingKeyStore;
import org.sliceworkz.eventstore.shredding.ShreddingKeyStore;
import org.sliceworkz.eventstore.spi.EventStorage;

/**
 * A storage implementation the shared scenarios can be run against.
 * <p>
 * Implement this once for your {@link EventStorage}, register it (see {@link EventStoreBackends}),
 * and every scenario in {@code org.sliceworkz.eventstore.testing.tck} runs against it. This is the
 * whole extension point: scenarios never name a concrete storage class.
 * <p>
 * Contract for implementors:
 * <ul>
 *   <li>{@link #createEventStorage(StorageOptions)} must return a store that is <em>empty</em>. It
 *       is called before every single test method, and scenarios assert on absolute counts, so a
 *       store carrying data from a previous test fails them. A backend sharing one durable database
 *       across tests must drop and recreate its schema here.</li>
 *   <li>{@link #destroyEventStorage(EventStorage)} must release whatever the store holds (thread
 *       pools, file handles). It runs after every test method, including failing ones.</li>
 *   <li>Both are called on the same thread, in strict alternation, per test method.</li>
 * </ul>
 * Anything expensive and shareable — a container, a connection pool — belongs in the backend
 * instance rather than in the per-test store, and should be torn down in {@link #close()}.
 */
public interface EventStoreBackend {

	/**
	 * Short, stable, human-readable name. It ends up in the test display name
	 * ({@code testQueryOneEvent [postgres:18]}), so keep it terse and unambiguous.
	 *
	 * @return the backend name
	 */
	String name ( );

	/**
	 * Creates an <em>empty</em> store. Called before every test method.
	 *
	 * @param options what the scenario needs of the store
	 * @return a fresh, empty storage
	 */
	EventStorage createEventStorage ( StorageOptions options );

	/**
	 * Releases a store handed out by {@link #createEventStorage(StorageOptions)}. Called after
	 * every test method.
	 * <p>
	 * The default closes it, which is all most backends need: {@link EventStorage#close()} is
	 * contractually required to release everything the storage created and to block until it has.
	 * Override only to release something the backend itself created around the store — a pool it
	 * handed in, say, which the storage will deliberately not close.
	 *
	 * @param storage the storage to release; never {@code null}
	 */
	default void destroyEventStorage ( EventStorage storage ) {
		storage.close();
	}

	/**
	 * Releases resources shared across tests (containers, pools). Called once, when the whole run
	 * against this backend is over. The default does nothing.
	 */
	/**
	 * Closes a storage this backend created and opens another on the same data, under new options --
	 * what a process restarted with a changed configuration does. The new storage replaces the old one
	 * in this backend's bookkeeping, so {@link #destroyEventStorage} and {@link #shreddingKeyStore} work on
	 * it as on the old one. Supported where {@link Capability#REOPEN} is.
	 *
	 * @param storage a storage this backend created, closed by this call
	 * @param options the options to open the data with; the discriminator and prefix must name the same data
	 * @return a storage on the same data
	 * @throws UnsupportedOperationException if this backend cannot reopen a storage
	 */
	default EventStorage reopenEventStorage ( EventStorage storage, StorageOptions options ) {
		throw new UnsupportedOperationException("backend %s cannot reopen a storage on the data it held".formatted(name()));
	}

	default void close ( ) {
	}

	/**
	 * Whether this backend supports an optional part of the contract. Scenarios requiring an
	 * unsupported capability are skipped rather than failed — see {@link ForEachBackend#requires()}.
	 *
	 * @param capability the capability in question
	 * @return {@code true} if supported; see the default's switch for what is assumed by default
	 */
	default boolean supports ( Capability capability ) {
		// Exhaustive on purpose: a new capability added to the enum fails compilation here until a
		// deliberate default is chosen for it. The old default returned true for anything unknown,
		// which is the wrong direction for a capability whose SPI methods default to throwing —
		// every backend written before the capability existed would have claimed support it does
		// not have, and its TCK run would fail instead of skip.
		return switch ( capability ) {
			case IMPORT, TABLE_PREFIX, RESULT_LIMIT -> true;
			case RAW_STORAGE_ACCESS, LEASE, REOPEN -> false;
		};
	}

	/**
	 * A {@link DataSource} reaching the store's underlying database directly, bypassing the
	 * event store entirely.
	 * <p>
	 * This exists for exactly one kind of scenario: verifying that the store behaves correctly
	 * after its data is changed <em>behind its back</em> — an operator erasing personal data with
	 * an {@code UPDATE}. Such a scenario cannot be written against the SPI by definition, and is
	 * skipped on backends that return empty here.
	 *
	 * @param storage the storage whose database is wanted
	 * @return the underlying DataSource, or empty if the backend is not SQL-backed
	 */
	default Optional<DataSource> dataSource ( EventStorage storage ) {
		return Optional.empty();
	}

	/**
	 * Optional parts of the {@link EventStorage} contract.
	 * <p>
	 * A backend may legitimately not implement these; scenarios that need them are skipped.
	 */
	/**
	 * A key store for the shredding scenarios, appropriate to this backend.
	 * <p>
	 * The default is in-memory, which every backend can use; a backend with somewhere durable to keep
	 * keys overrides this so the TCK exercises <em>its</em> key store — the SQL table and its schema
	 * validation, or the file-backed one — rather than testing the same in-memory implementation five
	 * times over.
	 *
	 * @param storage the storage the keys will protect events in
	 * @return a key store, valid for the duration of one test
	 */
	default ShreddingKeyStore shreddingKeyStore ( EventStorage storage ) {
		return new InMemoryShreddingKeyStore();
	}

	enum Capability {

		/**
		 * {@link EventStorage#importEvents(java.util.List, EventStorage.ImportMode)} is implemented.
		 * The SPI default throws {@code UnsupportedOperationException}, so this is genuinely optional.
		 */
		IMPORT,

		/** Several independent stores can coexist in one backend, kept apart by a table/name prefix. */
		TABLE_PREFIX,

		/** A store can be built with an absolute cap on query result size. */
		RESULT_LIMIT,

		/**
		 * {@link #dataSource(EventStorage)} returns a usable handle on the underlying database, so
		 * a scenario can modify stored data out of band.
		 */
		RAW_STORAGE_ACCESS,

		/**
		 * The lease operations backing leader election —
		 * {@link EventStorage#requestLease(EventStorage.LeaseRequest)},
		 * {@link EventStorage#releaseLease(String, String)} and {@link EventStorage#getLeases()} —
		 * are implemented. The SPI defaults throw {@code UnsupportedOperationException}, so this is
		 * genuinely optional; the default here is {@code false} so a backend written before leases
		 * existed skips the lease scenarios instead of failing them.
		 */
		LEASE,

		/**
		 * {@link EventStoreBackend#reopenEventStorage(EventStorage, StorageOptions)} closes a storage and
		 * opens another on the data it held, as a process restarted with a changed configuration does.
		 * Only a backend that keeps its data beyond the storage object can: the default is {@code false},
		 * and the plain in-memory backend, whose data goes with its storage, says so.
		 */
		REOPEN

	}

}
