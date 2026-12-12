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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.sliceworkz.eventstore.spi.EventStorage.LeaseRequest;

class LeaseRequestBatchTest {

	private static LeaseRequest request ( String name ) {
		return new LeaseRequest(name, "owner", 0, Duration.ofSeconds(30));
	}

	@Test
	void distinctLeasesAreAccepted ( ) {
		assertDoesNotThrow(() -> LeaseRequest.requireDistinctLeases(List.of(request("a"), request("b"))));
		assertDoesNotThrow(() -> LeaseRequest.requireDistinctLeases(List.of()));
	}

	@Test
	void aLeaseNamedTwiceIsRefusedNamingIt ( ) {
		IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
				() -> LeaseRequest.requireDistinctLeases(List.of(request("a"), request("b"), request("a"))));
		assertTrue(e.getMessage().contains("'a'"), e.getMessage());
	}

	@Test
	void aNullBatchOrRequestIsRefused ( ) {
		assertThrows(IllegalArgumentException.class, () -> LeaseRequest.requireDistinctLeases(null));
		assertThrows(IllegalArgumentException.class, () -> LeaseRequest.requireDistinctLeases(Arrays.asList(request("a"), null)));
	}

}
