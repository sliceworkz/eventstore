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
package org.sliceworkz.eventstore.testing.tck.stream;

import org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement;
import org.sliceworkz.eventstore.testing.StorageOptions;

/**
 * Every scenario of {@link ShreddableEventDataTest}, which runs against storages as they are by default,
 * against storages that keep the ciphertext in the payload ({@link ShreddableValuePlacement#EMBEDDED}). Nothing above the storage may see the
 * difference, so every one of them must hold unchanged: the round trip, the two-subject erasure, the
 * collections, the audit, the access limits. What is particular to detached values is in
 * {@link DetachedPersonalDataTest}.
 */
public class EmbeddedShreddableEventDataTest extends ShreddableEventDataTest {

	@Override
	protected StorageOptions storageOptions ( ) {
		return StorageOptions.defaults().withShreddableValuePlacement(ShreddableValuePlacement.EMBEDDED);
	}

}
