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
package org.sliceworkz.eventstore;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.sliceworkz.eventstore.events.Event;
import org.sliceworkz.eventstore.events.Tags;
import org.sliceworkz.eventstore.infra.inmem.InMemoryEventStorage;
import org.sliceworkz.eventstore.projection.Projection;
import org.sliceworkz.eventstore.projection.Projector;
import org.sliceworkz.eventstore.query.EventFilter;
import org.sliceworkz.eventstore.stream.EventStream;
import org.sliceworkz.eventstore.stream.EventStreamId;

/**
 * A virtual thread parked inside a projector's run lets its carrier go.
 * <p>
 * A run does I/O and parks — waiting for a pooled connection, for the database to answer — while it holds the
 * projector's lock. Held as an object monitor, on Java 21 that parked virtual thread keeps its carrier: a few such
 * projectors can hold every carrier while the threads that would let them go on (the one returning a connection)
 * never get to run, and the process stops answering for good. Here as many projectors as there are carriers several
 * times over park inside a run at once, each on its own projector, so only pinning could keep one from getting there.
 */
class ProjectorPinsNoCarrierTest {

	private static final int PROJECTORS = Math.max(64, Runtime.getRuntime().availableProcessors() * 8);

	sealed interface TestEvent {
		record Ping ( String id ) implements TestEvent { }
	}

	@Test
	void everyProjectorParkedInsideARunLetsItsCarrierGo ( ) throws InterruptedException {
		try ( EventStore store = InMemoryEventStorage.newBuilder().buildStore() ) {
			EventStream<TestEvent> stream = store.getEventStream(EventStreamId.forContext("pinning"), TestEvent.class);
			stream.append(Event.of(new TestEvent.Ping("1"), Tags.none()));

			CountDownLatch insideARun = new CountDownLatch(PROJECTORS);
			CountDownLatch release = new CountDownLatch(1);
			List<Thread> threads = new ArrayList<>();
			for ( int i = 0; i < PROJECTORS; i++ ) {
				Projector<TestEvent> projector = Projector.from(stream).into(new Projection<TestEvent>() {
					@Override
					public EventFilter eventFilter ( ) {
						return EventFilter.matchAll();
					}

					@Override
					public void when ( Event<TestEvent> event ) {
						insideARun.countDown();
						try {
							release.await();
						} catch ( InterruptedException e ) {
							Thread.currentThread().interrupt();
						}
					}
				}).build();
				threads.add(Thread.ofVirtual().start(projector::run));
			}

			boolean allInside = insideARun.await(20, TimeUnit.SECONDS);
			long inside = PROJECTORS - insideARun.getCount();
			release.countDown();
			for ( Thread thread : threads ) {
				thread.join(TimeUnit.SECONDS.toMillis(20));
			}

			assertTrue(allInside, inside + " of " + PROJECTORS
				+ " projectors got inside a run: the others found no carrier, held by projectors parked under a monitor");
		}
	}
}
