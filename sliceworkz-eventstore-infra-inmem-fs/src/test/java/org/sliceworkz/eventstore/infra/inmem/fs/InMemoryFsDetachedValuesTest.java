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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sliceworkz.eventstore.EventStore;
import org.sliceworkz.eventstore.events.Event;
import org.sliceworkz.eventstore.events.Tags;
import org.sliceworkz.eventstore.infra.inmem.fs.shredding.InMemoryFsShreddingKeyStore;
import org.sliceworkz.eventstore.query.EventFilter;
import org.sliceworkz.eventstore.shredding.DataSubject;
import org.sliceworkz.eventstore.shredding.ErasureReason;
import org.sliceworkz.eventstore.shredding.Shreddable;
import org.sliceworkz.eventstore.shredding.SubjectErasureReport;
import org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement;
import org.sliceworkz.eventstore.stream.EventStreamId;

/**
 * What the file-backed storage adds to detached values: the files beside the events, kept across a
 * restart, cleaned of what a stopped process left behind, and deleted by an erasure.
 */
class InMemoryFsDetachedValuesTest {

	sealed interface CustomerEvent {
		record CustomerRegistered ( String id, Shreddable<String> name ) implements CustomerEvent { }
	}

	private static final EventStreamId STREAM = EventStreamId.forContext("customer").withPurpose("default");

	private static EventStore open ( Path dir ) {
		return InMemoryFsEventStorage.newBuilder()
				.directory(dir.resolve("store"))
				.shredding(new InMemoryFsShreddingKeyStore(dir.resolve("keys")))
				.shreddableValuePlacement(ShreddableValuePlacement.DETACHED)
				.buildStore();
	}

	private static void register ( EventStore store, String id, String name ) {
		store.getEventStream(STREAM, CustomerEvent.class).append(Event.of(
				new CustomerEvent.CustomerRegistered(id, Shreddable.of(name, DataSubject.of("customer", id))),
				Tags.of("customer", id)));
	}

	private static List<String> valueFiles ( Path dir ) throws IOException {
		try ( Stream<Path> files = Files.list(dir.resolve("store").resolve(InMemoryFsEventStorageImpl.DETACHED_VALUES_DIRECTORY)) ) {
			return files.map(p -> p.getFileName().toString()).sorted().toList();
		}
	}

	private static List<Shreddable<String>> names ( EventStore store ) {
		return store.getEventStream(STREAM, CustomerEvent.class).query(EventFilter.matchAll()).stream()
				.map(e -> ((CustomerEvent.CustomerRegistered) e.data()).name())
				.toList();
	}

	@Test
	void aDetachedValueIsWrittenBesideItsEventAndReadAfterARestart ( @TempDir Path dir ) throws IOException {
		try ( EventStore store = open(dir) ) {
			register(store, "alice", "Alice");
		}
		assertEquals(1, valueFiles(dir).size());
		for ( String file : eventFiles(dir) ) {
			assertFalse(Files.readString(dir.resolve("store").resolve("events").resolve(file)).contains("\"ct\""),
					"the event file holds no ciphertext");
		}

		try ( EventStore store = open(dir) ) {
			assertEquals("Alice", assertInstanceOf(Shreddable.Present.class, names(store).get(0)).value());
		}
	}

	@Test
	void aValueNoEventRefersToIsRemovedWhenTheStorageStarts ( @TempDir Path dir ) throws IOException {
		try ( EventStore store = open(dir) ) {
			register(store, "alice", "Alice");
		}
		Path values = dir.resolve("store").resolve(InMemoryFsEventStorageImpl.DETACHED_VALUES_DIRECTORY);
		String kept = valueFiles(dir).get(0);
		// what a process stopped between writing a value and writing its event leaves behind
		String orphan = "0f0f0f0f-0000-0000-0000-000000000000.json";
		Files.writeString(values.resolve(orphan), Files.readString(values.resolve(kept))
				.replace(kept.substring(0, kept.length() - ".json".length()), "0f0f0f0f-0000-0000-0000-000000000000"));
		assertEquals(2, valueFiles(dir).size());

		try ( EventStore store = open(dir) ) {
			assertEquals(List.of(kept), valueFiles(dir));
			assertInstanceOf(Shreddable.Present.class, names(store).get(0));
		}
	}

	@Test
	void erasingASubjectDeletesItsValueFilesAndOnlyThose ( @TempDir Path dir ) throws IOException {
		try ( EventStore store = open(dir) ) {
			register(store, "alice", "Alice");
			register(store, "bob", "Bob");
			SubjectErasureReport report = store.erase("customer", "alice", ErasureReason.of("art.17"));
			assertEquals(1, report.detachedValuesErased());
			assertEquals(1, valueFiles(dir).size());
		}

		try ( EventStore store = open(dir) ) {
			List<Shreddable<String>> names = names(store);
			assertTrue(names.get(0).isShredded(), names.toString());
			assertEquals("Bob", assertInstanceOf(Shreddable.Present.class, names.get(1)).value());
		}
	}

	private static List<String> eventFiles ( Path dir ) throws IOException {
		try ( Stream<Path> files = Files.list(dir.resolve("store").resolve("events")) ) {
			return files.map(p -> p.getFileName().toString()).toList();
		}
	}
}
