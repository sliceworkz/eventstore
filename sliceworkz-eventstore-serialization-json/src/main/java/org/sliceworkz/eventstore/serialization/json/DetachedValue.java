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
package org.sliceworkz.eventstore.serialization.json;

import org.sliceworkz.eventstore.shredding.DataSubject;
import org.sliceworkz.eventstore.shredding.KeyId;

/**
 * The ciphertext of one protected value, held by a storage beside the event it belongs to.
 * <p>
 * A storage set to {@link org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement#DETACHED}
 * writes one of these per sealed value of an event it stores, and leaves the envelope's label and
 * {@link #ref()} in the payload. The key and the subject are repeated here so that an erasure finds the
 * values of a subject without reading an event, and so that what a storage holds can be told apart per
 * subject and category without any key.
 *
 * @param ref        the reference the event's envelope carries; unique within a storage
 * @param key        the key the value was sealed under
 * @param subject    whose data it is
 * @param iv         the initialisation vector, as the envelope carried it
 * @param ciphertext the ciphertext, as the envelope carried it
 */
public record DetachedValue ( String ref, KeyId key, DataSubject subject, String iv, String ciphertext ) {

	/**
	 * @throws IllegalArgumentException if any component is null or blank
	 */
	public DetachedValue {
		if ( ref == null || ref.isBlank() ) {
			throw new IllegalArgumentException("DetachedValue ref must not be null or blank");
		}
		if ( key == null ) {
			throw new IllegalArgumentException("DetachedValue key must not be null");
		}
		if ( subject == null ) {
			throw new IllegalArgumentException("DetachedValue subject must not be null");
		}
		if ( iv == null || iv.isBlank() ) {
			throw new IllegalArgumentException("DetachedValue iv must not be null or blank");
		}
		if ( ciphertext == null ) {
			throw new IllegalArgumentException("DetachedValue ciphertext must not be null");
		}
	}

	/**
	 * @param subjectType a subject type
	 * @param subjectId   an identifier within that type
	 * @param category    a category, or {@code null} for every category
	 * @return whether this value belongs to that subject, in that category
	 */
	public boolean belongsTo ( String subjectType, String subjectId, String category ) {
		return subject.type().equals(subjectType) && subject.id().equals(subjectId)
				&& ( category == null || subject.category().equals(category) );
	}

	@Override
	public String toString ( ) {
		// never the ciphertext: there is nothing to learn from it, and it does not belong in a log
		return "DetachedValue[%s, %s, %s]".formatted(ref, key, subject);
	}

}
