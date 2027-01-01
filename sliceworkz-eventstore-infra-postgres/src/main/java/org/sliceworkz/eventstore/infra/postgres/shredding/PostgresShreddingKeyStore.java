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
package org.sliceworkz.eventstore.infra.postgres.shredding;

import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;

import org.sliceworkz.eventstore.shredding.DataSubject;
import org.sliceworkz.eventstore.shredding.ErasureReason;
import org.sliceworkz.eventstore.shredding.ErasureReport;
import org.sliceworkz.eventstore.shredding.KeyAuditQuery;
import org.sliceworkz.eventstore.shredding.KeyId;
import org.sliceworkz.eventstore.shredding.ShreddingAudit;
import org.sliceworkz.eventstore.shredding.ShreddingException;
import org.sliceworkz.eventstore.shredding.ShreddingKeyStore;
import org.sliceworkz.eventstore.shredding.ShreddingKeyStore.KeyResolution;

/**
 * A {@link ShreddingKeyStore} keeping data encryption keys in a SQL table beside the events.
 * <p>
 * This is the production key store for the PostgreSQL backend. Keys live in
 * {@code <prefix>shredding_keys}, created and validated by the same schema machinery as the events,
 * bookmarks and lease tables — so {@code ENSURE} creates it, {@code VALIDATE} checks it, and a
 * deployment whose DBA applies DDL by hand is told when it is missing rather than discovering it at the
 * first erasure request.
 *
 * <h2>A key commits before its event, never with it</h2>
 * {@link #keyFor} runs while the payload is being sealed, before the storage is handed anything to
 * append, and takes a connection of its own from the pool: the key row is committed by the time the
 * append's transaction begins. Sharing the storage's {@code DataSource} therefore does not put the key
 * and the event in one transaction, and what carries the guarantee is the order, the same order every
 * key store relies on (see {@link ShreddingKeyStore}): <b>mint first, append second</b>. A crash or a
 * rolled-back append between the two leaves a key row with no event sealed under it, which decrypts
 * nothing, costs one row, and is the key the subject's next append seals under; the other order — an
 * event whose key was never made durable — cannot happen. The alternative, minting the key inside the
 * append's own transaction, loses twice over: the sealed payload is what the storage is given, so the
 * key has to exist before there is anything to append; and a key row held uncommitted for the length of
 * the append would park every concurrent writer for the same subject on the unique index until it
 * settled. What the shared {@code DataSource} buys is the schema machinery, one set of credentials, and
 * a physical backup that carries the keys with the events.
 *
 * <h2>Erasure keeps the row</h2>
 * Shredding sets {@code key_material} to NULL and stamps {@code shredded_at} and
 * {@code shredded_reason}. The events are not touched at all: their ciphertext stays byte-identical in
 * the table, in the write-ahead log, on every replica and in every backup, and all of it becomes
 * unreadable at the moment the material goes. Keeping the row is what gives the erasure an audit trail —
 * nothing else records that it happened — and what lets a key id keep resolving to "erased" instead of
 * to "unknown": a key id with no row at all is one this store never minted, and resolving it throws
 * {@link ShreddingException} rather than reporting an erasure. That is the store being pointed at the
 * wrong prefix or database, or events imported without their keys, and reported as erased it would
 * have every protected value read as destroyed, permanently, in every bookmarked read model.
 * <p>
 * Every key a subject has ever held is destroyed, not just the active one: a subject appended for after
 * an earlier erasure holds a second key, and missing it would leave that data readable while the
 * erasure reported success.
 *
 * <h2>Caching, and what it costs</h2>
 * Resolved keys are cached in memory, keyed on key id, so replaying a stream does not issue a query per
 * protected value. The cache is <b>invalidated on erasure within this instance</b>, so a shred is
 * immediate here. Across a cluster it is not: another instance that has already cached the key keeps
 * decrypting with it until its entry lapses. That is the usual crypto-shredding trade — instant in
 * storage, eventually consistent in memory — and it is why entries expire rather than living forever:
 * {@link #DEFAULT_CACHE_TTL} is the outer bound on how long an erasure performed elsewhere can go
 * unnoticed here, and it is a number worth stating in a data protection notice rather than discovering.
 * <p>
 * A value kept beside its event is the exception, because the erasure deletes it: a reader that finds it
 * gone asks the database through {@link #resolveKeyUncached} whatever is cached, so it reads as erased on
 * every instance as soon as it is deleted.
 * <p>
 * A key that was never seen is not cached as absent, so a shredded key still costs one query per read.
 * That is deliberate: caching absence would make an erasure that happened elsewhere invisible for the
 * cache's lifetime, in the direction that matters least — a few queries against reporting stale data as
 * readable.
 * <p>
 * The cache is bounded in size as well as in time: at most {@link #DEFAULT_MAX_CACHED_KEYS} entries
 * unless the constructor is told otherwise, the least recently used evicted first. The ttl alone does
 * not bound the heap, because a lapsed entry is dropped only when it is asked for again: a process that
 * resolves a key per subject over its lifetime — a projection replaying a stream of a million subjects,
 * a service that has served every customer once — would otherwise hold every one of them for good, at
 * a few hundred bytes each, growing like a leak for as long as it runs. Below the bound nothing changes;
 * above it a key outside the working set costs one query when it comes round again.
 *
 * <h2>Privileges</h2>
 * Needs {@code SELECT}, {@code INSERT} and {@code UPDATE} on the table. It does not need {@code DELETE}:
 * erasure updates a row rather than removing it.
 * <h2>A role without the privilege reads withheld, not erased</h2>
 * A reader that must never decrypt anything can be given a role with {@code SELECT} on every column of
 * the key table except {@code key_material}. Resolving a key then fails with
 * {@code insufficient_privilege} (SQLSTATE 42501), which {@link #resolveKey} reports as
 * {@link KeyResolution.Withheld}, so the reader sees {@link org.sliceworkz.eventstore.shredding.Shreddable.Withheld}
 * and its projections advance — rather than an outage to retry forever, which is what any other
 * {@code SQLException} is. The audit statements never touch that column, so the same role can still
 * report on erasures. This is the hard boundary the database enforces; it is all-or-nothing per role,
 * because column privileges are. Per-category entitlement is the codec's
 * {@link org.sliceworkz.eventstore.shredding.ShreddingCodec#restrictedTo(java.util.Set)}, which
 * decides on the category in the envelope and never reaches this store for a denied one.
 * <p>
 * Row-level security on the key table does <em>not</em> give a denial: a row the policy hides is
 * indistinguishable from a row that never existed, and fails to resolve as a key this store never held.
 * Use column privileges for the hard boundary and the codec restriction for the per-category one.
 * <p>
 * A denial is cached for the same ttl as a key, since a role's privileges do not change per value; a
 * grant made while a process runs is seen once the entry lapses.
 *
 * <h2>Ownership</h2>
 * The {@code DataSource} is never closed by this key store — it belongs to the storage, which closes
 * it. {@link #close()} only drops the cache.
 *
 * @see ShreddingKeyStore
 * @see org.sliceworkz.eventstore.shredding.AesGcmShreddingCodec
 */
public class PostgresShreddingKeyStore implements ShreddingKeyStore {

	/**
	 * How long a resolved key stays usable before this store looks it up again — one hour.
	 * <p>
	 * The cache is what keeps replaying a stream from issuing a query per protected value, and an
	 * erasure performed <em>by this instance</em> drops the entry immediately, so the ttl is not what
	 * bounds that. What it bounds is an erasure performed somewhere else: another instance that has
	 * already cached the key keeps decrypting with it until its entry lapses. An hour is the outer edge
	 * of "erased" for a deployment of several instances, and worth stating in a data protection notice
	 * rather than discovering.
	 * <p>
	 * {@link Duration#ZERO} disables the cache and resolves every value from the database, which makes
	 * an erasure effective everywhere at once at the cost of a query per protected value.
	 */
	public static final Duration DEFAULT_CACHE_TTL = Duration.ofHours(1);

	/**
	 * The most resolved keys the cache holds at once — ten thousand.
	 * <p>
	 * The ttl bounds how stale an entry can be, not how many there are: a lapsed entry is dropped when
	 * it is next asked for, and one that is never asked for again is dropped by nothing else. So without
	 * this bound the cache grows by one entry per distinct key the process ever resolves, for as long as
	 * it runs. Ten thousand entries is a working set of ten thousand subjects held at a few hundred bytes
	 * each, a few megabytes; when the cache is full the least recently used entry goes, so a subject
	 * whose events are read together keeps its key for the duration.
	 */
	public static final int DEFAULT_MAX_CACHED_KEYS = 10_000;

	private static final String KEY_ALGORITHM = "AES";
	private static final int KEY_BITS = 256;

	private final DataSource dataSource;
	private final String tableName;

	/**
	 * What a key id resolved to, for the ttl and up to the bound. Erasure by this instance and
	 * {@link #close()} drop entries; a lapsed entry is dropped when it is next asked for; and the bound
	 * evicts the least recently used.
	 */
	private final KeyCache cache;

	/**
	 * PostgreSQL's SQLSTATE for {@code insufficient_privilege}: the one failure that is a reader's
	 * entitlement rather than an outage.
	 */
	private static final String SQLSTATE_INSUFFICIENT_PRIVILEGE = "42501";

	/**
	 * @param dataSource the storage's data source; never closed by this key store
	 * @param prefix     the table prefix the storage was built with, so the key table sits beside the
	 *                   events of the same store; may be empty but not null
	 * @throws IllegalArgumentException if either argument is null
	 */
	public PostgresShreddingKeyStore ( DataSource dataSource, String prefix ) {
		this(dataSource, prefix, DEFAULT_CACHE_TTL);
	}

	/**
	 * @param dataSource the storage's data source; never closed by this key store
	 * @param prefix     the table prefix the storage was built with
	 * @param cacheTtl   how long a resolved key stays usable before it is looked up again; see
	 *                   {@link #DEFAULT_CACHE_TTL} for what this bounds
	 * @throws IllegalArgumentException if any argument is null, or the ttl is negative
	 */
	public PostgresShreddingKeyStore ( DataSource dataSource, String prefix, Duration cacheTtl ) {
		this(dataSource, prefix, cacheTtl, DEFAULT_MAX_CACHED_KEYS);
	}

	/**
	 * @param dataSource    the storage's data source; never closed by this key store
	 * @param prefix        the table prefix the storage was built with
	 * @param cacheTtl      how long a resolved key stays usable before it is looked up again; see
	 *                      {@link #DEFAULT_CACHE_TTL} for what this bounds
	 * @param maxCachedKeys the most resolved keys held at once, the least recently used evicted beyond
	 *                      it; see {@link #DEFAULT_MAX_CACHED_KEYS} for what this bounds
	 * @throws IllegalArgumentException if any argument is null, the ttl is negative, or the bound is not
	 *                                  positive
	 */
	public PostgresShreddingKeyStore ( DataSource dataSource, String prefix, Duration cacheTtl, int maxCachedKeys ) {
		if ( dataSource == null ) {
			throw new IllegalArgumentException("dataSource cannot be null");
		}
		if ( prefix == null ) {
			throw new IllegalArgumentException("prefix cannot be null; use an empty string for no prefix");
		}
		this.dataSource = dataSource;
		this.tableName = prefix + "shredding_keys";
		this.cache = new KeyCache(cacheTtl, maxCachedKeys, Clock.systemUTC());
	}

	/**
	 * @return how long a resolved key stays usable before it is looked up again; zero when nothing is
	 *         cached
	 */
	public Duration cacheTtl ( ) {
		return cache.ttl();
	}

	/**
	 * @return the most resolved keys held at once
	 */
	public int maxCachedKeys ( ) {
		return cache.maxEntries();
	}

	/**
	 * A key store on a data source, with no table prefix.
	 *
	 * @param dataSource the storage's data source
	 * @return the key store
	 */
	public static PostgresShreddingKeyStore on ( DataSource dataSource ) {
		return new PostgresShreddingKeyStore(dataSource, "");
	}

	/**
	 * A key store on a data source, using the same table prefix as the storage it serves.
	 *
	 * @param dataSource the storage's data source
	 * @param prefix     the storage's table prefix
	 * @return the key store
	 */
	public static PostgresShreddingKeyStore on ( DataSource dataSource, String prefix ) {
		return new PostgresShreddingKeyStore(dataSource, prefix);
	}

	@Override
	public ActiveKey keyFor ( DataSubject subject ) {
		if ( subject == null ) {
			throw new IllegalArgumentException("subject cannot be null");
		}

		try ( Connection connection = dataSource.getConnection() ) {

			Optional<ActiveKey> existing = selectActiveKey(connection, subject);
			if ( existing.isPresent() ) {
				cacheKey(existing.get().id(), existing.get().key());
				return existing.get();
			}

			KeyId keyId = KeyId.of("k-" + UUID.randomUUID());
			SecretKey material = generateKey();

			// ON CONFLICT DO NOTHING against the partial unique index on the un-shredded rows: two
			// threads or two instances appending for the same subject at the same moment must end up
			// sharing one key. The loser inserts nothing and re-reads the winner's key below.
			String sql = """
					INSERT INTO %s (key_id, subject_type, subject_id, subject_category, key_material)
					VALUES (?, ?, ?, ?, ?)
					ON CONFLICT DO NOTHING
					""".formatted(tableName);

			int inserted;
			try ( PreparedStatement statement = connection.prepareStatement(sql) ) {
				statement.setString(1, keyId.value());
				statement.setString(2, subject.type());
				statement.setString(3, subject.id());
				statement.setString(4, subject.category());
				statement.setBytes(5, material.getEncoded());
				inserted = statement.executeUpdate();
			}

			if ( inserted == 0 ) {
				ActiveKey winner = selectActiveKey(connection, subject).orElseThrow(() -> new ShreddingException(
						"could not obtain a key for subject %s: the insert conflicted but no active key is present".formatted(subject)));
				cacheKey(winner.id(), winner.key());
				return winner;
			}

			cacheKey(keyId, material);
			return new ActiveKey(keyId, material);

		} catch (SQLException e) {
			throw new ShreddingException("failed to obtain a shredding key for subject %s from %s".formatted(subject, tableName), e);
		}
	}

	@Override
	public KeyResolution resolveKey ( KeyId key ) {
		if ( key == null ) {
			throw new IllegalArgumentException("key cannot be null");
		}

		// a lapsed entry is dropped by the lookup rather than returned: lapsed is not wrong, but the
		// database is where an erasure by another instance will have been recorded
		Optional<KeyResolution> cached = cache.get(key);
		if ( cached.isPresent() ) {
			return cached.get();
		}
		return resolveKeyUncached(key);
	}

	/**
	 * Asks the database whatever the cache holds, and brings the cache in line with the answer: a key
	 * another instance destroyed is dropped from it.
	 */
	@Override
	public KeyResolution resolveKeyUncached ( KeyId key ) {
		if ( key == null ) {
			throw new IllegalArgumentException("key cannot be null");
		}

		String sql = "SELECT key_material FROM %s WHERE key_id = ?".formatted(tableName);

		try ( Connection connection = dataSource.getConnection();
				PreparedStatement statement = connection.prepareStatement(sql) ) {

			statement.setString(1, key.value());
			try ( ResultSet resultSet = statement.executeQuery() ) {
				if ( !resultSet.next() ) {
					// No such key, which is not "erased": a shredded key keeps its row. An id with no row
					// was minted by some other store -- this one is pointed at the wrong prefix or
					// database, or the events were imported without their keys -- and reported as erased
					// every protected value would read as destroyed, and bookmarked projections would
					// write that into read models and never revisit it. Thrown, the read fails and the
					// bookmark stays until the store is pointed at its keys.
					throw new ShreddingException(
							"key %s is not held in %s and never was: the value was sealed against another key store. Point this store at the keys the events were sealed with, or import the keys alongside the events."
									.formatted(key, tableName));
				}
				byte[] material = resultSet.getBytes("key_material");
				if ( material == null ) {
					// Shredded. This is the mechanism working, and must never be confused with the
					// database being unreachable -- which throws, from the catch below. Another
					// instance may have erased it while this one still had the key cached.
					cache.remove(key);
					return KeyResolution.Erased.INSTANCE;
				}
				KeyResolution resolved = new KeyResolution.Resolved(new SecretKeySpec(material, KEY_ALGORITHM));
				cacheResolution(key, resolved);
				return resolved;
			}

		} catch (SQLException e) {
			if ( SQLSTATE_INSUFFICIENT_PRIVILEGE.equals(e.getSQLState()) ) {
				// This role may not read key_material: the database's own entitlement boundary, passed on
				// as what it is. Recognised by SQLSTATE, never by message text, like every other
				// server-reported condition in this backend.
				KeyResolution withheld = new KeyResolution.Withheld(
						"role is not granted SELECT on %s.key_material (SQLSTATE %s)".formatted(tableName, e.getSQLState()));
				cacheResolution(key, withheld);
				return withheld;
			}
			// Loudly, and never as erased: reported as erased, a database blip would make every
			// protected value read as destroyed, and bookmarked projections would write those gaps into
			// read models and never revisit them.
			throw new ShreddingException("failed to resolve shredding key %s from %s".formatted(key, tableName), e);
		}
	}

	@Override
	public List<KeyId> shred ( DataSubject subject, ErasureReason reason ) {
		if ( subject == null ) {
			throw new IllegalArgumentException("subject cannot be null");
		}
		if ( reason == null ) {
			throw new IllegalArgumentException("reason cannot be null");
		}

		// Every key the subject has ever held that still has material, not just the active one.
		String sql = """
				UPDATE %s
				   SET key_material = NULL,
				       shredded_at = CURRENT_TIMESTAMP,
				       shredded_reason = ?
				 WHERE subject_type = ? AND subject_id = ? AND subject_category = ?
				   AND key_material IS NOT NULL
				RETURNING key_id
				""".formatted(tableName);

		List<KeyId> shredded = new ArrayList<>();

		try ( Connection connection = dataSource.getConnection();
				PreparedStatement statement = connection.prepareStatement(sql) ) {

			statement.setString(1, reason.value());
			statement.setString(2, subject.type());
			statement.setString(3, subject.id());
			statement.setString(4, subject.category());

			try ( ResultSet resultSet = statement.executeQuery() ) {
				while ( resultSet.next() ) {
					shredded.add(KeyId.of(resultSet.getString("key_id")));
				}
			}

		} catch (SQLException e) {
			throw new ShreddingException("failed to shred the keys of subject %s in %s".formatted(subject, tableName), e);
		}

		// Only after the database has committed the erasure: dropping the cache first would leave a
		// window in which a failed UPDATE had already cost this instance its keys.
		shredded.forEach(cache::remove);

		return List.copyOf(shredded);
	}

	@Override
	public List<ErasureReport> shredAllCategories ( String subjectType, String subjectId, ErasureReason reason ) {
		if ( subjectType == null || subjectType.isBlank() ) {
			throw new IllegalArgumentException("subjectType cannot be null or blank");
		}
		if ( subjectId == null || subjectId.isBlank() ) {
			throw new IllegalArgumentException("subjectId cannot be null or blank");
		}
		if ( reason == null ) {
			throw new IllegalArgumentException("reason cannot be null");
		}

		// The same statement as shred without the category predicate: one UPDATE, so every category
		// goes in one transaction and no append can mint a fresh key for one of them between two
		// erasures. The category comes back per row to be reported.
		String sql = """
				UPDATE %s
				   SET key_material = NULL,
				       shredded_at = CURRENT_TIMESTAMP,
				       shredded_reason = ?
				 WHERE subject_type = ? AND subject_id = ?
				   AND key_material IS NOT NULL
				RETURNING key_id, subject_category, shredded_at
				""".formatted(tableName);

		// insertion-ordered, so the report lists categories in the order the rows came back
		Map<String, List<KeyId>> shreddedByCategory = new LinkedHashMap<>();
		Instant shreddedAt = null;

		try ( Connection connection = dataSource.getConnection();
				PreparedStatement statement = connection.prepareStatement(sql) ) {

			statement.setString(1, reason.value());
			statement.setString(2, subjectType);
			statement.setString(3, subjectId);

			try ( ResultSet resultSet = statement.executeQuery() ) {
				while ( resultSet.next() ) {
					shreddedByCategory.computeIfAbsent(resultSet.getString("subject_category"), category -> new ArrayList<>())
							.add(KeyId.of(resultSet.getString("key_id")));
					OffsetDateTime stamped = resultSet.getObject("shredded_at", OffsetDateTime.class);
					shreddedAt = stamped == null ? Instant.now() : stamped.toInstant();
				}
			}

		} catch (SQLException e) {
			throw new ShreddingException("failed to shred the keys of subject %s/%s across categories in %s".formatted(subjectType, subjectId, tableName), e);
		}

		List<ErasureReport> reports = new ArrayList<>();
		for ( Map.Entry<String, List<KeyId>> category : shreddedByCategory.entrySet() ) {
			reports.add(new ErasureReport(new DataSubject(subjectType, subjectId, category.getKey()), reason, category.getValue(), shreddedAt));
		}

		// Only after the database has committed the erasure, as in shred.
		shreddedByCategory.values().forEach(keys -> keys.forEach(cache::remove));

		return List.copyOf(reports);
	}

	@Override
	public Optional<ShreddingAudit> audit ( ) {
		return Optional.of(new PostgresAudit());
	}

	/**
	 * Reports on the key table without ever selecting the key material.
	 * <p>
	 * The {@code key_material} column is absent from every statement here, not merely unread: a report
	 * that never puts key bytes on the wire cannot leak them through a log, a heap dump or a stray
	 * {@code toString}. It reads through the same {@code DataSource}, so a credential granted only
	 * {@code SELECT} on the table serves the whole of this interface.
	 */
	private final class PostgresAudit implements ShreddingAudit {

		@Override
		public List<KeyRecord> keys ( KeyAuditQuery query ) {
			if ( query == null ) {
				throw new IllegalArgumentException("query cannot be null");
			}

			StringBuilder sql = new StringBuilder("""
					SELECT key_id, subject_type, subject_id, subject_category, created_at, shredded_at, shredded_reason
					  FROM %s
					 WHERE 1 = 1
					""".formatted(tableName));

			// Every predicate here is on a column the reporting role is granted. "Shredded" is judged on
			// shredded_at, never on key_material IS NULL: PostgreSQL checks SELECT privilege on every
			// column a statement references, a WHERE or FILTER clause included, so a predicate on
			// key_material would fail the whole audit for the role the README recommends -- the one
			// granted every column but that one. The two are always stamped together by shred().
			List<String> parameters = new ArrayList<>();
			if ( query.shreddedOnly() ) {
				sql.append(" AND shredded_at IS NOT NULL");
			}
			if ( query.subjectType() != null ) {
				sql.append(" AND subject_type = ?");
				parameters.add(query.subjectType());
			}
			if ( query.subjectId() != null ) {
				sql.append(" AND subject_id = ?");
				parameters.add(query.subjectId());
			}
			if ( query.category() != null ) {
				sql.append(" AND subject_category = ?");
				parameters.add(query.category());
			}
			if ( query.keys() != null ) {
				// a primary-key lookup, however many keys a page of events carries
				sql.append(" AND key_id = ANY(?)");
			}
			// key_id breaks the tie so that paging is stable when several keys share a creation instant,
			// which two subjects minted inside one append genuinely do.
			sql.append(" ORDER BY created_at DESC, key_id DESC LIMIT ?");

			try ( Connection connection = dataSource.getConnection();
					PreparedStatement statement = connection.prepareStatement(sql.toString()) ) {

				int index = 1;
				for ( String parameter : parameters ) {
					statement.setString(index++, parameter);
				}
				if ( query.keys() != null ) {
					String[] keyIds = query.keys().stream().map(KeyId::value).toArray(String[]::new);
					statement.setArray(index++, connection.createArrayOf("text", keyIds));
				}
				statement.setInt(index, query.limit());

				List<KeyRecord> records = new ArrayList<>();
				try ( ResultSet resultSet = statement.executeQuery() ) {
					while ( resultSet.next() ) {
						records.add(recordOf(resultSet));
					}
				}
				return List.copyOf(records);

			} catch (SQLException e) {
				throw new ShreddingException("failed to read shredding keys from %s".formatted(tableName), e);
			}
		}

		@Override
		public ShreddingTotals totals ( ) {
			// One pass over the table rather than three: the counts are always reported together, and the
			// live-subject count has to see the same snapshot as the key counts or the summary contradicts
			// itself while an erasure is running.
			// Live is judged on shredded_at, not on key_material: see keys() for why the audit must not
			// reference that column at all.
			String sql = """
					SELECT count(*) FILTER (WHERE shredded_at IS NULL) AS live_keys,
					       count(*) FILTER (WHERE shredded_at IS NOT NULL) AS shredded_keys,
					       count(DISTINCT (subject_type, subject_id, subject_category))
					           FILTER (WHERE shredded_at IS NULL) AS live_subjects
					  FROM %s
					""".formatted(tableName);

			try ( Connection connection = dataSource.getConnection();
					PreparedStatement statement = connection.prepareStatement(sql);
					ResultSet resultSet = statement.executeQuery() ) {

				if ( !resultSet.next() ) {
					return new ShreddingTotals(0, 0, 0);
				}
				return new ShreddingTotals(
						resultSet.getLong("live_subjects"),
						resultSet.getLong("live_keys"),
						resultSet.getLong("shredded_keys"));

			} catch (SQLException e) {
				throw new ShreddingException("failed to summarise the shredding keys in %s".formatted(tableName), e);
			}
		}

		@Override
		public List<CategoryTotals> categories ( ) {
			// The same pass as totals(), grouped. One row per subject per category makes this a scan of
			// the key table, which totals() already is; a store for which that is too slow has more
			// categories than anyone can read off a screen anyway.
			String sql = """
					SELECT subject_category,
					       count(*) FILTER (WHERE shredded_at IS NULL) AS live_keys,
					       count(*) FILTER (WHERE shredded_at IS NOT NULL) AS shredded_keys,
					       count(DISTINCT (subject_type, subject_id)) FILTER (WHERE shredded_at IS NULL) AS live_subjects
					  FROM %s
					 GROUP BY subject_category
					 ORDER BY live_subjects DESC, subject_category ASC
					""".formatted(tableName);

			try ( Connection connection = dataSource.getConnection();
					PreparedStatement statement = connection.prepareStatement(sql);
					ResultSet resultSet = statement.executeQuery() ) {

				List<CategoryTotals> categories = new ArrayList<>();
				while ( resultSet.next() ) {
					categories.add(new CategoryTotals(
							resultSet.getString("subject_category"),
							resultSet.getLong("live_subjects"),
							resultSet.getLong("live_keys"),
							resultSet.getLong("shredded_keys")));
				}
				return List.copyOf(categories);

			} catch (SQLException e) {
				throw new ShreddingException("failed to summarise the shredding keys in %s by category".formatted(tableName), e);
			}
		}

		private KeyRecord recordOf ( ResultSet resultSet ) throws SQLException {
			DataSubject subject = DataSubject.of(resultSet.getString("subject_type"), resultSet.getString("subject_id"))
					.withCategory(resultSet.getString("subject_category"));

			OffsetDateTime shreddedAt = resultSet.getObject("shredded_at", OffsetDateTime.class);
			String reason = resultSet.getString("shredded_reason");

			return new KeyRecord(
					KeyId.of(resultSet.getString("key_id")),
					subject,
					resultSet.getObject("created_at", OffsetDateTime.class).toInstant(),
					Optional.ofNullable(shreddedAt).map(OffsetDateTime::toInstant),
					Optional.ofNullable(reason).map(ErasureReason::of));
		}

	}

	private void cacheKey ( KeyId keyId, SecretKey material ) {
		cacheResolution(keyId, new KeyResolution.Resolved(material));
	}

	private void cacheResolution ( KeyId keyId, KeyResolution resolution ) {
		cache.put(keyId, resolution);
	}

	private Optional<ActiveKey> selectActiveKey ( Connection connection, DataSubject subject ) throws SQLException {
		String sql = """
				SELECT key_id, key_material
				  FROM %s
				 WHERE subject_type = ? AND subject_id = ? AND subject_category = ?
				   AND key_material IS NOT NULL
				""".formatted(tableName);

		try ( PreparedStatement statement = connection.prepareStatement(sql) ) {
			statement.setString(1, subject.type());
			statement.setString(2, subject.id());
			statement.setString(3, subject.category());

			try ( ResultSet resultSet = statement.executeQuery() ) {
				if ( !resultSet.next() ) {
					return Optional.empty();
				}
				return Optional.of(new ActiveKey(
						KeyId.of(resultSet.getString("key_id")),
						new SecretKeySpec(resultSet.getBytes("key_material"), KEY_ALGORITHM)));
			}
		}
	}

	private static SecretKey generateKey ( ) {
		try {
			KeyGenerator keyGenerator = KeyGenerator.getInstance(KEY_ALGORITHM);
			keyGenerator.init(KEY_BITS);
			return keyGenerator.generateKey();
		} catch (NoSuchAlgorithmException e) {
			throw new ShreddingException("this JVM has no %s key generator, so personal data cannot be protected".formatted(KEY_ALGORITHM), e);
		}
	}

	/**
	 * Drops the key cache. The data source belongs to the storage and is left alone.
	 */
	@Override
	public void close ( ) {
		cache.clear();
	}

	@Override
	public String toString ( ) {
		return "PostgresShreddingKeyStore[%s]".formatted(tableName);
	}

}
