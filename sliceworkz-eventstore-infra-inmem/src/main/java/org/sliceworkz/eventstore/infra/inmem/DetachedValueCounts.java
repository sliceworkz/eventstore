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

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.sliceworkz.eventstore.serialization.json.DetachedValue;
import org.sliceworkz.eventstore.shredding.DataSubject;
import org.sliceworkz.eventstore.shredding.DetachedValueAudit.CategoryTotals;
import org.sliceworkz.eventstore.shredding.DetachedValueAudit.SealedUnder;
import org.sliceworkz.eventstore.shredding.KeyId;

/**
 * The counting an in-memory storage's {@link org.sliceworkz.eventstore.shredding.DetachedValueAudit} does
 * over the values it holds, beside its events and inside them, the same answers the PostgreSQL storage gives with SQL.
 */
final class DetachedValueCounts {

	private DetachedValueCounts ( ) { }

	static List<CategoryTotals> categories ( Collection<DataSubject> subjectPerValue ) {
		Map<String, Set<List<String>>> subjects = new TreeMap<>();
		Map<String, Long> counts = new TreeMap<>();
		for ( DataSubject subject : subjectPerValue ) {
			String category = subject.category();
			subjects.computeIfAbsent(category, c -> new HashSet<>()).add(List.of(subject.type(), subject.id()));
			counts.merge(category, 1L, Long::sum);
		}
		return counts.entrySet().stream()
				.map(entry -> new CategoryTotals(entry.getKey(), subjects.get(entry.getKey()).size(), entry.getValue()))
				.toList();
	}

	static Map<KeyId, Long> sealedUnder ( Collection<DetachedValue> values, Collection<SealedUnder> keys ) {
		if ( keys == null || keys.stream().anyMatch(java.util.Objects::isNull) ) {
			throw new IllegalArgumentException("keys cannot be null or hold a null");
		}
		Map<KeyId, Long> counts = new LinkedHashMap<>();
		for ( SealedUnder key : keys ) {
			counts.put(key.key(), 0L);
		}
		for ( DetachedValue value : values ) {
			for ( SealedUnder key : keys ) {
				if ( key.key().equals(value.key()) && key.subject().equals(value.subject()) ) {
					counts.merge(key.key(), 1L, Long::sum);
				}
			}
		}
		return counts;
	}

}
