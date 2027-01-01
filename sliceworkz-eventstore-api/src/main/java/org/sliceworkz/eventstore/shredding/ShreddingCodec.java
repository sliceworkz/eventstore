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

import java.util.Optional;
import java.util.Set;

/**
 * Turns a {@link Shreddable} value into a sealed envelope and back, and destroys the keys that make
 * that possible.
 * <p>
 * This is the outer of the two shredding seams. Implement it to take over encryption and key handling
 * together — the library then never sees key material at all, which is what lets keys stay inside an
 * HSM and never enter this JVM's heap. To keep the shipped AES-256-GCM implementation and only move
 * where keys are stored, implement {@link ShreddingKeyStore} instead and let the default codec use it.
 *
 * <h2>Erased means erased; unavailable means throw</h2>
 * {@link #open} answers {@link Unsealed.Erased} <em>only</em> when the key has been destroyed. A
 * key store that cannot be reached, an expired credential, a timeout, a corrupt envelope or an
 * unsupported algorithm must throw {@link ShreddingException}. See {@link ShreddingKeyStore} for why
 * conflating the two turns a transient outage into permanent, silent loss in every read model.
 * <h2>Withheld is a third answer, for a reader that is not entitled</h2>
 * Not every reader of a log may read everything in it. {@link #open} has one more answer for that,
 * {@link Unsealed.Withheld}: the value exists and this codec will not unseal it for this reader.
 * The read path turns that answer into {@link Shreddable.Withheld} — never into
 * {@link Shreddable.Shredded}, which would render a projection's "erased" for data that is not, and
 * never into an exception, which would stop a projector that is merely not entitled from advancing over
 * what it is entitled to.
 * <p>
 * Two things produce it. {@link #restrictedTo(Set)} wraps any codec in an in-process policy on the
 * {@link DataSubject#category() category} an envelope carries in the clear, deciding before any key is
 * looked up: cheap, explicit in configuration, and the data-minimisation boundary most services need.
 * It is not a security boundary — the process still holds the codec. That boundary is the key store's
 * refusal, {@link ShreddingKeyStore.KeyResolution.Withheld}, which the shipped codec also reports as
 * withheld; the two compose. {@link #withholdingAll()} is the degenerate case: a codec with no keys at
 * all, for a reader that must see the typed events and none of the personal data in them.
 *
 * <h2>Algorithm agility is a requirement, not a nicety</h2>
 * The algorithm is recorded on every envelope rather than assumed globally, so one store can hold
 * values sealed under several algorithms at once. That is what makes it possible to change algorithm
 * later without rewriting history: new appends use the new algorithm, old events keep decrypting under
 * the one they were written with, and the log stays byte-identical. A codec must therefore dispatch on
 * {@link Sealed#alg()} rather than assume its own current choice, and must throw rather than guess when
 * it meets an algorithm it does not implement.
 * <p>
 * Post-quantum is worth being precise about here, because it mostly does not apply. Shor's algorithm
 * breaks asymmetric cryptography, and the shipped codec uses none; Grover's algorithm is only a
 * quadratic speedup against symmetric ciphers, leaving AES-256 with roughly 128 bits of effective
 * security, which NIST treats as quantum-resistant. Shredding is in fact a stronger position than
 * encryption at rest generally is: the threat model is an attacker holding ciphertext recovered from a
 * backup and <em>not</em> holding the key, because it was destroyed, and no amount of computation
 * recovers a key that does not exist. Post-quantum becomes a real question only one layer out, in an
 * implementation that wraps data keys under a key-encrypting key with RSA-OAEP or ECIES — which is what
 * several KMS products do, and which is exactly the decision this seam leaves to the implementer.
 *
 * <h2>Caching, and what it costs</h2>
 * A codec that resolves a key per value will want to cache. That is expected, and it means shredding is
 * immediate in storage but eventually consistent in memory: a running projector can hold a key that has
 * just been destroyed. Bound the cache with a TTL, or invalidate on erasure, and document which. A codec
 * that keeps keys inside an HSM has no such window, and pays for it in latency per value instead.
 *
 * @see ShreddingKeyStore
 * @see Shreddable
 * @see org.sliceworkz.eventstore.EventStore#eraseCategory(DataSubject, ErasureReason)
 */
public interface ShreddingCodec extends AutoCloseable {

	/**
	 * Encrypts one value's serialized form under the subject's current key.
	 * <p>
	 * Called on the append path, once per {@link Shreddable} in the payload. Two values for the same
	 * subject in one event resolve to the same key, and each gets its own initialisation vector.
	 *
	 * @param plaintext the value's JSON form
	 * @param subject   whose data it is; determines which key is used, and is carried on the envelope
	 * @return the sealed envelope, to be written into the event
	 * @throws ShreddingException if the key cannot be obtained or the value cannot be encrypted
	 */
	Sealed seal ( String plaintext, DataSubject subject );

	/**
	 * Decrypts a sealed envelope, reports that its key is gone, or declines to unseal it for this reader.
	 * <p>
	 * Called on the read path, once per sealed value. A codec with no notion of entitlement answers
	 * {@link Unsealed.Plaintext} or {@link Unsealed.Erased} and nothing else; the shipped codec passes a
	 * key store's {@link ShreddingKeyStore.KeyResolution.Withheld} on as {@link Unsealed.Withheld}. There
	 * is deliberately no two-answer {@code Optional<String>} method beside this one for a default to
	 * derive it from: such a method cannot say withheld, and a codec written against it would implement
	 * what nothing calls.
	 *
	 * @param sealed the envelope read from the event
	 * @return the value's JSON form, or why it is not available: erased, or withheld from this reader
	 * @throws ShreddingException if the key store cannot be reached, the algorithm is not supported, or
	 *                            the envelope is malformed — never for a destroyed or withheld value
	 */
	Unsealed open ( Sealed sealed );

	/**
	 * Judges a value stored {@linkplain org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement#DETACHED
	 * detached} whose ciphertext the storage no longer holds.
	 * <p>
	 * A detached value's ciphertext lives beside the event, and erasure deletes it after destroying the
	 * key. What is left in the event is the envelope's label — algorithm, key, subject — and this method
	 * says what that label means for this reader, using the key alone: erased when the key is destroyed,
	 * withheld when this reader may not have it. A key that still exists, with no ciphertext beside the
	 * event, is not an erasure: the storage is not the one the value was written to, or a copy left the
	 * values behind, and that throws, as a key the key store never held does in {@link #open}. "Still
	 * exists" is the key store's answer now, never a cached one, since the erasure may be another
	 * instance's ({@link ShreddingKeyStore#resolveKeyUncached}).
	 * <p>
	 * The default throws, so a codec written before detached values existed reports such a value as a
	 * failure rather than as erased.
	 *
	 * @param alg     the algorithm the value was sealed with
	 * @param key     the key the value was sealed under
	 * @param subject whose data it was
	 * @return {@link Unsealed.Erased} or {@link Unsealed.Withheld}; never {@link Unsealed.Plaintext}
	 * @throws ShreddingException if the key still exists, cannot be resolved, or was never held
	 */
	default Unsealed openWithoutCiphertext ( String alg, KeyId key, DataSubject subject ) {
		throw new ShreddingException(
				"%s cannot judge a detached value of subject %s under key %s whose ciphertext the storage no longer holds: it does not implement ShreddingCodec.openWithoutCiphertext"
						.formatted(getClass().getName(), subject, key));
	}

	/**
	 * This codec, unsealing and sealing only the given {@link DataSubject#category() categories}.
	 * <p>
	 * A value in any other category reads as {@link Shreddable.Withheld}, decided on the category the
	 * envelope carries in the clear and before any key is resolved — so a denied category costs no key
	 * store traffic, and against a KMS no refused call per value. Sealing is restricted the same way, so
	 * "the categories this process handles" is one statement: an append carrying a value outside them
	 * fails with {@link ShreddingException}, which the append path reports as an
	 * {@code EventSerializationException}, before anything is stored.
	 * <pre>{@code
	 * // a service entitled to names, never to addresses
	 * PostgresEventStorage.newBuilder()
	 *         .shredding(AesGcmShreddingCodec.over(keyStore).restrictedTo(Set.of("identity")))
	 *         .buildStore();
	 * }</pre>
	 * The granularity is the {@link Shreddable} value: the writer decides what is one value under which
	 * category, and that is what a reader can be given or refused. "Name but not address" means two
	 * wrapped values under two categories, decided when the event is modelled.
	 * <p>
	 * Erasure and audit pass through unchanged. Erasing a subject is not a read, and a process entitled to
	 * erase is entitled to erase every category — a restricted codec that silently erased only its own
	 * categories would report success for an erasure it had not performed.
	 *
	 * @param categories the categories this codec seals and unseals; must not be null or empty
	 * @return a codec over this one, withholding everything outside those categories
	 * @throws IllegalArgumentException if the set is null, empty, or holds a null or blank category
	 */
	default ShreddingCodec restrictedTo ( Set<String> categories ) {
		return new CategoryRestrictedShreddingCodec(this, categories);
	}

	/**
	 * A codec that holds no keys and unseals nothing: every protected value reads as
	 * {@link Shreddable.Withheld}, and nothing can be sealed.
	 * <p>
	 * For a reader that needs the typed events and none of the personal data in them — a reporting or
	 * analytics service projecting amounts and pseudonymous ids. Without a codec such a reader cannot open
	 * a typed stream at all, since registering an event type that declares a {@code Shreddable} fails on
	 * a store with none; with this one it opens the same streams and gets withheld values. Raw mode reads
	 * without keys too, but hands back JSON, without types or upcasting.
	 * <pre>{@code
	 * PostgresEventStorage.newBuilder().shredding(ShreddingCodec.withholdingAll()).buildStore();
	 * }</pre>
	 * It is an explicit opt-in, on purpose: a store with no codec keeps failing registration, so personal
	 * data is never quietly unreadable through a missing configuration. Appending a value that needs
	 * sealing fails with {@link ShreddingException}; erasure throws {@link UnsupportedOperationException},
	 * since there are no keys here to destroy; the audit is empty.
	 *
	 * @return a codec that withholds every protected value
	 */
	static ShreddingCodec withholdingAll ( ) {
		return WithholdingShreddingCodec.INSTANCE;
	}

	/**
	 * Destroys every key held for a subject, making all values sealed under them permanently unreadable.
	 * <p>
	 * Idempotent: erasing a subject twice reports an empty second run rather than failing.
	 *
	 * @param subject whose keys to destroy
	 * @param reason  the authority for the erasure, recorded for audit
	 * @return what was destroyed
	 * @throws ShreddingException if the key store cannot be reached
	 */
	ErasureReport shred ( DataSubject subject, ErasureReason reason );

	/**
	 * Destroys every key held for a subject under <em>every</em> category, recording why.
	 * <p>
	 * {@link #shred} takes a {@link DataSubject}, which always names one category, and erases that
	 * category only. This is the whole-person erasure an art.17 request asks for: the caller names the
	 * person and need not know which categories their data was ever written under.
	 * <p>
	 * The default throws {@link UnsupportedOperationException}, so a codec written before this method
	 * existed is told rather than made to erase one category and report success. The shipped codec
	 * delegates to {@link ShreddingKeyStore#shredAllCategories}; a category-restricted codec passes it
	 * through whole, for the same reason it passes {@link #shred} through.
	 *
	 * @param subjectType what kind of subject, e.g. {@code "customer"}
	 * @param subjectId   the pseudonymous identifier of the subject within that type
	 * @param reason      the authority for the erasure, persisted alongside every shredded key
	 * @return what was destroyed, per category
	 * @throws ShreddingException            if the key store cannot be reached
	 * @throws UnsupportedOperationException if this codec or its key store cannot erase across categories
	 * @throws IllegalArgumentException      if any argument is null or blank
	 */
	default SubjectErasureReport shredAllCategories ( String subjectType, String subjectId, ErasureReason reason ) {
		throw new UnsupportedOperationException(
				"%s cannot erase subject %s/%s across categories: it does not implement ShreddingCodec.shredAllCategories; erase each category through shred(DataSubject, ErasureReason)"
						.formatted(getClass().getName(), subjectType, subjectId));
	}

	/**
	 * Reading which subjects hold protected data and which erasures have happened, without the means to
	 * decrypt any of it.
	 *
	 * @return the audit view, or empty if the underlying key store cannot provide one
	 * @see ShreddingAudit
	 */
	default Optional<ShreddingAudit> audit ( ) {
		return Optional.empty();
	}

	/**
	 * Releases whatever this codec holds — a key cache, connections, a key store it owns.
	 * <p>
	 * Idempotent, and never throws. A codec handed to a storage builder is closed with the storage.
	 */
	@Override
	default void close ( ) {
		// nothing to release by default
	}

	/**
	 * The three answers {@link #open} can give.
	 * <p>
	 * A sealed type so that a caller handles all three, and an implementation names which it means. The
	 * fourth outcome — the key store is down, the envelope is corrupt, the algorithm is unknown, the key
	 * is one the store never held — is not an answer but a {@link ShreddingException}.
	 */
	sealed interface Unsealed permits Unsealed.Plaintext, Unsealed.Erased, Unsealed.Withheld {

		/**
		 * The value, decrypted.
		 *
		 * @param json the value's JSON form
		 */
		record Plaintext ( String json ) implements Unsealed {

			/**
			 * @throws IllegalArgumentException if the json is null
			 */
			public Plaintext {
				if ( json == null ) {
					throw new IllegalArgumentException("Plaintext json must not be null; use Erased for a destroyed key");
				}
			}

		}

		/**
		 * The key has been destroyed. The value is gone for everyone.
		 */
		record Erased ( ) implements Unsealed {

			/**
			 * The one instance; a record with no components has nothing to distinguish two.
			 */
			public static final Erased INSTANCE = new Erased();

		}

		/**
		 * This reader is not entitled to the value. Whether it still exists is not said.
		 *
		 * @param reason what withheld it, for a log line; never key material, and never personal data
		 */
		record Withheld ( String reason ) implements Unsealed {

			/**
			 * Normalises a null reason to an empty string.
			 */
			public Withheld {
				reason = reason == null ? "" : reason;
			}

		}

	}

	/**
	 * One encrypted value, as it is stored inside the event's JSON payload.
	 * <p>
	 * The envelope carries everything needed to decrypt it later except the key itself, and everything
	 * needed to describe it honestly once the key is gone. It is written as a JSON object in place of
	 * the protected value:
	 * <pre>{@code
	 * "from": { "alg": "A256GCM",
	 *           "dek": "k-7f2a91c4",
	 *           "sub": { "type": "customer", "id": "alice-42", "category": "default" },
	 *           "iv":  "yQ3mR1…",
	 *           "ct":  "8Kd2vRhT…" }
	 * }</pre>
	 * The subject is stored in the clear alongside the ciphertext, which is safe only because a subject
	 * id is required to be pseudonymous — see {@link DataSubject}. It is what lets a shredded value
	 * still say whose data it was without a key-store lookup.
	 *
	 * @param alg        names the algorithm, so a store can hold several at once and change without a rewrite
	 * @param key        which key sealed this value
	 * @param subject    whose data it is
	 * @param iv         the initialisation vector, base64; must be unique per value under a given key,
	 *                   and must never be derived from the event's position, since one key protects many events
	 * @param ciphertext the encrypted JSON, base64
	 */
	record Sealed ( String alg, KeyId key, DataSubject subject, String iv, String ciphertext ) {

		/**
		 * @throws IllegalArgumentException if any component is null or blank
		 */
		public Sealed {
			if ( alg == null || alg.isBlank() ) {
				throw new IllegalArgumentException("Sealed alg must not be null or blank: without it the envelope cannot be decrypted after an algorithm change");
			}
			if ( key == null ) {
				throw new IllegalArgumentException("Sealed key must not be null");
			}
			if ( subject == null ) {
				throw new IllegalArgumentException("Sealed subject must not be null");
			}
			if ( iv == null || iv.isBlank() ) {
				throw new IllegalArgumentException("Sealed iv must not be null or blank");
			}
			if ( ciphertext == null ) {
				throw new IllegalArgumentException("Sealed ciphertext must not be null");
			}
		}

	}

}
