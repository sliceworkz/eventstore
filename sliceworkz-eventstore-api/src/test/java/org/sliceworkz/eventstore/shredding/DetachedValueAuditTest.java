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
package org.sliceworkz.eventstore.shredding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.sliceworkz.eventstore.spi.EventStorage;

class DetachedValueAuditTest {

	@Test
	void theValueTypesRefuseWhatCannotBeCounted ( ) {
		assertThrows(IllegalArgumentException.class, () -> new DetachedValueAudit.CategoryTotals(null, 0, 0));
		assertThrows(IllegalArgumentException.class, () -> new DetachedValueAudit.CategoryTotals("default", -1, 0));
		assertThrows(IllegalArgumentException.class, () -> new DetachedValueAudit.SealedUnder(null, KeyId.of("k-1")));
		assertThrows(IllegalArgumentException.class, () -> new DetachedValueAudit.SealedUnder(DataSubject.of("customer", "a"), null));
		assertEquals("k-1", new DetachedValueAudit.SealedUnder(DataSubject.of("customer", "a"), KeyId.of("k-1")).key().value());
	}

	@Test
	void aStorageThatDoesNotSayItCanReportIsNotClaimingToHoldNothing ( ) {
		EventStorage storage = (EventStorage) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
				new Class<?>[] { EventStorage.class }, ( proxy, method, args ) -> {
					if ( method.isDefault() ) {
						return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
					}
					throw new UnsupportedOperationException(method.getName());
				});
		assertTrue(storage.detachedValueAudit().isEmpty());
	}

}
