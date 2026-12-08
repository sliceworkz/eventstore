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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.sliceworkz.eventstore.serialization.json.DetachedValue;

/**
 * Where an in-memory storage keeps the ciphertext it holds beside its events
 * ({@link org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement#DETACHED}).
 * <p>
 * Every method is called under the storage's monitor, in the order the storage needs them: the values of
 * an append are {@link #store stored} before the events are added to the log, so a value whose event
 * never landed is the only kind of leftover there can be, never an event whose value is missing. The
 * default, {@link #inMemory()}, holds them in a map; the file-backed storage supplies one writing a file
 * per value, which is the reason this is a seam at all.
 */
public interface DetachedValueStore {

	/**
	 * Keeps the values of one append or import, before its events are added.
	 *
	 * @param values the values, each under its own reference
	 */
	void store ( List<DetachedValue> values );

	/**
	 * @param refs references read from events
	 * @return the values held for them, by reference; a reference whose value is not held is absent
	 */
	Map<String, DetachedValue> find ( Set<String> refs );

	/**
	 * Deletes the values of one subject.
	 *
	 * @param subjectType the subject's type
	 * @param subjectId   the subject's id
	 * @param category    the category, or {@code null} for every category
	 * @return how many values were deleted
	 */
	long erase ( String subjectType, String subjectId, String category );

	/**
	 * Every value held, for the storage's {@link org.sliceworkz.eventstore.shredding.DetachedValueAudit audit},
	 * which counts them and hands none of them out.
	 *
	 * @return the values, as a copy the caller may keep
	 */
	java.util.Collection<DetachedValue> values ( );

	/**
	 * @return a store holding its values in memory, as the in-memory storage does by default
	 */
	static DetachedValueStore inMemory ( ) {
		return new InMemory();
	}

	/**
	 * Values in a map, gone with the process like the events beside them.
	 */
	final class InMemory implements DetachedValueStore {

		private final Map<String, DetachedValue> values = new HashMap<>();

		@Override
		public void store ( List<DetachedValue> toStore ) {
			for ( DetachedValue value : toStore ) {
				values.put(value.ref(), value);
			}
		}

		@Override
		public Map<String, DetachedValue> find ( Set<String> refs ) {
			Map<String, DetachedValue> found = new HashMap<>();
			for ( String ref : refs ) {
				DetachedValue value = values.get(ref);
				if ( value != null ) {
					found.put(ref, value);
				}
			}
			return found;
		}

		@Override
		public long erase ( String subjectType, String subjectId, String category ) {
			long before = values.size();
			values.values().removeIf(value -> value.belongsTo(subjectType, subjectId, category));
			return before - values.size();
		}

		@Override
		public java.util.Collection<DetachedValue> values ( ) {
			return List.copyOf(values.values());
		}

	}

}
