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

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * What a storage holds beside its events, for a report: the values it keeps detached
 * ({@link org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement#DETACHED}), counted, and never
 * handed out.
 * <p>
 * The counterpart of {@link ShreddingAudit} on the other side of the erasure. A key store says which keys
 * exist and which were destroyed; this says how much ciphertext is still kept beside the events, which is
 * what tells an erasure that finished from one that destroyed the keys and stopped before it deleted the
 * values. Like the key audit it hands out no ciphertext and no key material, so it is safe to expose to
 * an operator who may see <em>that</em> personal data is held and must not see what it is.
 * <p>
 * It reports what the storage <em>holds</em>, not how it is set: a storage set to embed may hold values
 * detached before it was, and one set to detach holds none for the events it wrote embedded before. A
 * storage that has never detached a value reports nothing, which is the truth about it.
 * <p>
 * Obtained from {@link org.sliceworkz.eventstore.spi.EventStorage#detachedValueAudit()}, which is empty for
 * a storage that cannot report.
 */
public interface DetachedValueAudit {

	/**
	 * The values held, per category, every subject type together.
	 *
	 * @return one entry per category holding at least one value, ordered by category; empty when the
	 *         storage holds no detached value
	 * @throws org.sliceworkz.eventstore.spi.EventStorageException if the storage cannot be read
	 */
	List<CategoryTotals> categories ( );

	/**
	 * How many values are still held, sealed under each of the given keys.
	 * <p>
	 * Asked per key rather than per subject, because a subject erased and then provided again holds
	 * values under its new key: counted by subject, a finished erasure would look unfinished. The subject
	 * travels with the key so a storage can find the values through its subject index.
	 *
	 * @param keys the keys to count for, each with the subject it belongs to
	 * @return the count per key; every key asked for is present, with 0 when nothing is held under it
	 * @throws org.sliceworkz.eventstore.spi.EventStorageException if the storage cannot be read
	 * @throws IllegalArgumentException if {@code keys} is null or holds a null
	 */
	Map<KeyId, Long> valuesSealedUnder ( Collection<SealedUnder> keys );

	/**
	 * The values held in one category.
	 *
	 * @param category the {@link DataSubject#category() category}
	 * @param subjects distinct {@code (type, id)} subjects holding at least one value in it
	 * @param values   values held in it
	 */
	record CategoryTotals ( String category, long subjects, long values ) {

		public CategoryTotals {
			if ( category == null ) {
				throw new IllegalArgumentException("category cannot be null");
			}
			if ( subjects < 0 || values < 0 ) {
				throw new IllegalArgumentException("counts cannot be negative");
			}
		}

	}

	/**
	 * A key, and the subject it was minted for.
	 *
	 * @param subject the subject the key belongs to
	 * @param key     the key
	 */
	record SealedUnder ( DataSubject subject, KeyId key ) {

		public SealedUnder {
			if ( subject == null || key == null ) {
				throw new IllegalArgumentException("a key needs its subject and its id");
			}
		}

	}

}
