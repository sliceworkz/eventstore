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
package org.sliceworkz.eventstore.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.sliceworkz.eventstore.infra.inmem.InMemoryEventStorage;
import org.sliceworkz.eventstore.spi.EventStorage.LeaseRequest;
import org.sliceworkz.eventstore.spi.EventStorage.LeaseResponse;
import org.sliceworkz.eventstore.spi.EventStorage.LeaseStatus;

/**
 * The default {@code EventStorage.requestLeases}: what a backend written before the batch existed
 * answers. It asks {@code requestLease} once per request, in the order of the batch, and refuses a
 * batch naming a lease twice before asking anything. Pinned through a storage that implements
 * {@code requestLease} and nothing of the batch, built as a proxy that runs the interface's default
 * for {@code requestLeases} and hands everything else to an in-memory storage.
 */
class RequestLeasesDefaultTest {

	private static final Duration TTL = Duration.ofSeconds(60);

	@Test
	void theDefaultAsksEachRequestInTheOrderOfTheBatch ( ) {
		List<String> asked = new ArrayList<>();
		try ( EventStorage delegate = InMemoryEventStorage.newBuilder().build() ) {
			EventStorage storage = leasesOneAtATime(delegate, asked);
			delegate.requestLease(new LeaseRequest("held", "owner-a", 0, TTL));

			List<LeaseResponse> responses = storage.requestLeases(List.of(
					new LeaseRequest("free", "owner-b", 0, TTL),
					new LeaseRequest("held", "owner-b", 0, TTL)));

			assertEquals(List.of("free", "held"), asked);
			assertEquals(new LeaseResponse(LeaseStatus.LEADER, 1, "owner-b"), responses.get(0));
			assertEquals(new LeaseResponse(LeaseStatus.STANDBY, 1, "owner-a"), responses.get(1));
		}
	}

	@Test
	void theDefaultRefusesALeaseNamedTwiceBeforeAskingAnything ( ) {
		List<String> asked = new ArrayList<>();
		try ( EventStorage delegate = InMemoryEventStorage.newBuilder().build() ) {
			EventStorage storage = leasesOneAtATime(delegate, asked);

			assertThrows(IllegalArgumentException.class, () -> storage.requestLeases(List.of(
					new LeaseRequest("one", "owner-a", 0, TTL),
					new LeaseRequest("one", "owner-a", 0, TTL))));

			assertTrue(asked.isEmpty());
			assertTrue(delegate.getLeases().isEmpty());
		}
	}

	@Test
	void theDefaultOnAStorageWithoutLeasesThrowsUnsupported ( ) {
		try ( EventStorage delegate = InMemoryEventStorage.newBuilder().build() ) {
			EventStorage storage = (EventStorage) Proxy.newProxyInstance(EventStorage.class.getClassLoader(), new Class<?>[] { EventStorage.class },
					(proxy, method, args) -> {
						if ( method.isDefault() && ( method.getName().equals("requestLeases") || method.getName().equals("requestLease") ) ) {
							return InvocationHandler.invokeDefault(proxy, method, args);
						}
						return invoke(delegate, method, args);
					});

			assertThrows(UnsupportedOperationException.class, () -> storage.requestLeases(List.of(new LeaseRequest("one", "owner-a", 0, TTL))));
		}
	}

	private static EventStorage leasesOneAtATime ( EventStorage delegate, List<String> asked ) {
		return (EventStorage) Proxy.newProxyInstance(EventStorage.class.getClassLoader(), new Class<?>[] { EventStorage.class },
				(proxy, method, args) -> {
					if ( method.getName().equals("requestLeases") ) {
						return InvocationHandler.invokeDefault(proxy, method, args);
					}
					if ( method.getName().equals("requestLease") ) {
						asked.add(((LeaseRequest) args[0]).leaseName());
					}
					return invoke(delegate, method, args);
				});
	}

	private static Object invoke ( EventStorage delegate, java.lang.reflect.Method method, Object[] args ) throws Throwable {
		try {
			return method.invoke(delegate, args);
		} catch ( InvocationTargetException e ) {
			throw e.getCause();
		}
	}

}
