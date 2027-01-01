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

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import org.sliceworkz.eventstore.shredding.ShreddingKeyStore.ActiveKey;
import org.sliceworkz.eventstore.shredding.ShreddingKeyStore.KeyResolution;

/**
 * The shipped {@link ShreddingCodec}: AES-256-GCM over a pluggable {@link ShreddingKeyStore}.
 * <p>
 * Everything cryptographic lives here, so an implementation that only wants its keys held somewhere
 * else — Vault, a cloud KMS, a table in another database — implements {@link ShreddingKeyStore} and
 * keeps this codec. Taking over encryption as well means implementing {@link ShreddingCodec} directly.
 *
 * <h2>What is used, and why it needs no post-quantum work</h2>
 * AES-256 in GCM, with a fresh random 96-bit initialisation vector per sealed value and a 128-bit
 * authentication tag. This is symmetric cryptography only — there is no key exchange, no key wrapping
 * and no public key anywhere in the design — so Shor's algorithm has nothing to attack, and Grover's
 * quadratic speedup leaves AES-256 with roughly 128 bits of effective security, which NIST treats as
 * quantum-resistant.
 * <p>
 * Post-quantum becomes a question only for a key store that protects its keys with asymmetric
 * cryptography, which is a decision on the far side of the {@link ShreddingKeyStore} seam.
 *
 * <h2>The IV is random per value, never derived</h2>
 * One key protects every value ever sealed for a subject, so an IV derived from anything the events
 * provide — a position, a counter restarted per event, a hash of the payload — risks reusing an IV
 * under the same key, which in GCM is catastrophic rather than merely weak: it leaks the XOR of two
 * plaintexts and, worse, the authentication subkey. A 96-bit random IV per value has a birthday bound
 * far beyond any realistic number of events for one subject.
 *
 * <h2>The envelope is authenticated against its own metadata</h2>
 * The algorithm, key id and subject are passed to GCM as additional authenticated data. They are stored
 * in the clear next to the ciphertext, so binding them means a sealed value cannot be moved to another
 * subject, relabelled with another key id, or have its recorded algorithm altered without decryption
 * failing outright. Tampering surfaces as a {@link ShreddingException}, never as a silently wrong value
 * and never as a spurious "erased".
 * <p>
 * What GCM authenticates is the five fields joined with {@value #AAD_SEPARATOR}, and nothing in them is
 * escaped, so a field holding that character would let two different labels authenticate as one — a
 * subject {@code ("a|b", "c")} and a subject {@code ("a", "b|c")} join to the same bytes, and a value
 * sealed for the one could be relabelled to the other with decryption still succeeding. {@link #seal}
 * therefore refuses a subject whose type, id or category contains the separator, and a key id that
 * does, with a {@link ShreddingException} and nothing sealed. {@link #open} refuses nothing: a value
 * already sealed under such a label stays readable, ambiguous as it was written. The alternative —
 * escaping the fields — loses because the authenticated string is recomputed on both sides and stored
 * nowhere, so an escaped form stops authenticating every value already sealed whose fields hold the
 * escape character, with nothing on the envelope to say which form it was sealed under.
 *
 * <h2>The key is measured before it is used</h2>
 * The JCE accepts AES keys of 128, 192 and 256 bits alike, so a key store minting the wrong length would
 * otherwise seal without complaint, under an envelope that records {@value #ALGORITHM} for a value not
 * sealed that way. {@link #seal} refuses a key that is not {@value #KEY_BITS}-bit AES material — a
 * {@link ShreddingException} naming the key and its length, nothing sealed — and refuses a key whose
 * material it cannot see ({@link SecretKey#getEncoded()} answering null, an HSM-resident key), because
 * a key it cannot measure is a key it cannot vouch for: the {@link ShreddingKeyStore} seam hands
 * material into the JVM, and a key that never leaves its hardware belongs behind a
 * {@link ShreddingCodec} of its own. {@link #open} deliberately does not measure: what is sealed is
 * sealed, and refusing to read it would strand the data while protecting nothing.
 *
 * <h2>A key store's refusal is passed on as withheld</h2>
 * {@link #open} asks the key store through {@link ShreddingKeyStore#resolveKey}, and a
 * {@link KeyResolution.Withheld} becomes {@link Unsealed.Withheld} — the reader sees whose data it is not
 * shown and carries on, rather than seeing an erasure that did not happen or an exception that would
 * stop its projections. An in-process policy on categories is a decorator over this codec,
 * {@link ShreddingCodec#restrictedTo(java.util.Set)}, and needs no support here.
 * <h2>Caching is the key store's business</h2>
 * This codec resolves a key per sealed value and holds nothing between calls, so erasure takes effect
 * here the instant the key store stops returning the key. Where resolving is expensive — a network call
 * per value would be — the caching belongs in the {@link ShreddingKeyStore} implementation, which knows
 * what its own lookups cost and can bound the resulting window in which a destroyed key is still
 * usable. The shipped key stores document what they do.
 *
 * <h2>Ownership</h2>
 * {@link #close()} does not close the key store: a key store handed in was created by the caller and
 * may back several codecs, following the same rule the library applies to a {@code DataSource}. The
 * storage builders close the key stores <em>they</em> create.
 *
 * @see ShreddingKeyStore
 * @see ShreddingCodec
 */
public class AesGcmShreddingCodec implements ShreddingCodec {

	/**
	 * The algorithm name written into every envelope this codec seals, and the only one it will unseal.
	 * <p>
	 * Recorded per value rather than assumed globally, so a later codec can add an algorithm and leave
	 * everything already written decrypting under this one — no migration, no rewrite of history.
	 */
	public static final String ALGORITHM = "A256GCM";

	/**
	 * The AES key length this codec seals under, in bits. Key stores minting material for it must use
	 * the same: a key of another length, of another algorithm, or whose material is not extractable is
	 * refused at {@link #seal} with a {@link ShreddingException}, rather than silently sealing an
	 * envelope that claims {@link #ALGORITHM} for a value not sealed that way.
	 */
	public static final int KEY_BITS = 256;

	/**
	 * What joins the fields of the additional authenticated data. Nothing is escaped, so {@link #seal}
	 * refuses a subject or key id containing it; see the class documentation for why.
	 */
	public static final char AAD_SEPARATOR = '|';

	private static final String TRANSFORMATION = "AES/GCM/NoPadding";
	private static final String KEY_ALGORITHM = "AES";
	private static final int IV_BYTES = 12;
	private static final int TAG_BITS = 128;

	private final ShreddingKeyStore keyStore;
	private final SecureRandom secureRandom = new SecureRandom();

	/**
	 * @param keyStore where keys are minted, resolved and destroyed; not closed by this codec
	 * @throws IllegalArgumentException if the key store is null
	 */
	public AesGcmShreddingCodec ( ShreddingKeyStore keyStore ) {
		if ( keyStore == null ) {
			throw new IllegalArgumentException("keyStore cannot be null");
		}
		this.keyStore = keyStore;
	}

	/**
	 * @param keyStore where keys are minted, resolved and destroyed
	 * @return a codec sealing under AES-256-GCM with keys from that store
	 */
	public static AesGcmShreddingCodec over ( ShreddingKeyStore keyStore ) {
		return new AesGcmShreddingCodec(keyStore);
	}

	/**
	 * The key store this codec seals against, for a caller that needs to inspect or close it.
	 *
	 * @return the key store
	 */
	public ShreddingKeyStore keyStore ( ) {
		return keyStore;
	}

	@Override
	public Sealed seal ( String plaintext, DataSubject subject ) {
		if ( plaintext == null ) {
			throw new IllegalArgumentException("plaintext cannot be null");
		}
		if ( subject == null ) {
			throw new IllegalArgumentException("subject cannot be null");
		}
		// Before the key store is asked, so that a subject this codec can never seal for is not given a
		// key row it will never use.
		requireSeparatorFree(subject);

		ActiveKey activeKey = keyStore.keyFor(subject);
		requireSeparatorFree(activeKey.id(), subject);
		requireSealingKey(activeKey, subject);

		byte[] iv = new byte[IV_BYTES];
		secureRandom.nextBytes(iv);

		try {
			Cipher cipher = Cipher.getInstance(TRANSFORMATION);
			cipher.init(Cipher.ENCRYPT_MODE, activeKey.key(), new GCMParameterSpec(TAG_BITS, iv));
			cipher.updateAAD(additionalAuthenticatedData(activeKey.id(), subject));
			byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

			return new Sealed(ALGORITHM, activeKey.id(), subject, encode(iv), encode(ciphertext));

		} catch (GeneralSecurityException e) {
			// The plaintext is deliberately absent from this message: it is the personal data this whole
			// mechanism exists to protect, and an exception message ends up in logs and error reporters.
			throw new ShreddingException(
					"failed to seal a value for subject %s under key %s: %s".formatted(subject, activeKey.id(), e), e);
		}
	}

	@Override
	public Unsealed open ( Sealed sealed ) {
		if ( sealed == null ) {
			throw new IllegalArgumentException("sealed cannot be null");
		}
		if ( !ALGORITHM.equals(sealed.alg()) ) {
			// Not a corrupt envelope and not an erasure: an algorithm this codec does not implement. It
			// throws rather than reporting "erased" so that a store holding values written by a newer
			// codec fails visibly instead of silently presenting readable data as destroyed.
			throw new ShreddingException(
					"cannot unseal a value written with algorithm '%s': this codec implements '%s' only. The event is intact -- read it with a codec that supports its algorithm."
							.formatted(sealed.alg(), ALGORITHM));
		}

		return switch ( keyStore.resolveKey(sealed.key()) ) {
			// The key is gone, which is the mechanism working. Never conflate this with a key store that
			// could not be reached, or one that never held the key -- both throw, from the key store itself.
			case KeyResolution.Erased erased -> Unsealed.Erased.INSTANCE;
			// The key exists and this reader may not have it: the key store's own boundary, passed on as
			// what it is rather than as an erasure or a retry.
			case KeyResolution.Withheld withheld -> new Unsealed.Withheld(withheld.reason());
			case KeyResolution.Resolved resolved -> new Unsealed.Plaintext(decrypt(sealed, resolved.key()));
		};
	}

	/**
	 * Judges a detached value whose ciphertext is gone by its key alone: erased when the key store says
	 * the key is destroyed, withheld when it refuses it to this reader. A key it resolves means the
	 * ciphertext should still be there, so its absence throws rather than reading as an erasure.
	 * <p>
	 * A resolved key is confirmed with {@link ShreddingKeyStore#resolveKeyUncached} first: a key store may
	 * answer from a cache filled before another instance erased the subject, and the missing ciphertext
	 * is the very sign that one did.
	 */
	@Override
	public Unsealed openWithoutCiphertext ( String alg, KeyId key, DataSubject subject ) {
		if ( key == null ) {
			throw new IllegalArgumentException("key cannot be null");
		}
		if ( subject == null ) {
			throw new IllegalArgumentException("subject cannot be null");
		}
		if ( !ALGORITHM.equals(alg) ) {
			throw new ShreddingException(
					"cannot judge a value written with algorithm '%s': this codec implements '%s' only".formatted(alg, ALGORITHM));
		}
		KeyResolution resolution = keyStore.resolveKey(key);
		if ( resolution instanceof KeyResolution.Resolved ) {
			resolution = keyStore.resolveKeyUncached(key);
		}
		return switch ( resolution ) {
			case KeyResolution.Erased erased -> Unsealed.Erased.INSTANCE;
			case KeyResolution.Withheld withheld -> new Unsealed.Withheld(withheld.reason());
			case KeyResolution.Resolved resolved -> throw new ShreddingException(
					"the ciphertext of a detached value of subject %s under key %s is missing while its key still exists: the value was not erased, so this storage is not the one it was written to, or a copy of the events left their detached values behind"
							.formatted(subject, key));
		};
	}

	private static String decrypt ( Sealed sealed, SecretKey key ) {
		try {
			byte[] iv = decode(sealed.iv(), "iv", sealed);
			byte[] ciphertext = decode(sealed.ciphertext(), "ct", sealed);

			Cipher cipher = Cipher.getInstance(TRANSFORMATION);
			cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
			cipher.updateAAD(additionalAuthenticatedData(sealed.key(), sealed.subject()));

			return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);

		} catch (GeneralSecurityException e) {
			// An authentication failure here means the ciphertext, the iv or the authenticated metadata
			// was altered -- or the key store returned the wrong key. All of them are real problems that
			// must not be reported as an erasure.
			throw new ShreddingException(
					"failed to unseal a value for subject %s under key %s; the envelope or its metadata does not authenticate: %s"
							.formatted(sealed.subject(), sealed.key(), e), e);
		}
	}

	@Override
	public ErasureReport shred ( DataSubject subject, ErasureReason reason ) {
		if ( subject == null ) {
			throw new IllegalArgumentException("subject cannot be null");
		}
		if ( reason == null ) {
			throw new IllegalArgumentException("reason cannot be null");
		}
		List<KeyId> shredded = keyStore.shred(subject, reason);
		return new ErasureReport(subject, reason, shredded == null ? List.of() : shredded, Instant.now());
	}

	@Override
	public SubjectErasureReport shredAllCategories ( String subjectType, String subjectId, ErasureReason reason ) {
		if ( subjectType == null || subjectType.isBlank() ) {
			throw new IllegalArgumentException("subjectType cannot be null or blank");
		}
		if ( subjectId == null || subjectId.isBlank() ) {
			throw new IllegalArgumentException("subjectId cannot be null or blank");
		}
		if ( reason == null ) {
			throw new IllegalArgumentException("reason cannot be null");
		}
		List<ErasureReport> categories = keyStore.shredAllCategories(subjectType, subjectId, reason);
		return new SubjectErasureReport(subjectType, subjectId, reason, categories == null ? List.of() : categories);
	}

	@Override
	public Optional<ShreddingAudit> audit ( ) {
		return keyStore.audit();
	}

	/**
	 * Binds the envelope's plaintext metadata to its ciphertext.
	 * <p>
	 * Everything here is stored in the clear beside the ciphertext, so authenticating it is what stops a
	 * sealed value being relabelled — moved to another subject, attributed to another key, or claimed to
	 * have been written with another algorithm — without decryption failing.
	 * <p>
	 * This is wire format: every value ever sealed authenticates against exactly these bytes, and they
	 * are stored nowhere else, so the layout cannot change without every existing envelope failing to
	 * open. The join is unambiguous only because {@link #seal} keeps {@link #AAD_SEPARATOR} out of the
	 * fields.
	 */
	private static byte[] additionalAuthenticatedData ( KeyId key, DataSubject subject ) {
		return String.join(String.valueOf(AAD_SEPARATOR), ALGORITHM, key.value(), subject.type(), subject.id(), subject.category())
				.getBytes(StandardCharsets.UTF_8);
	}

	private static void requireSeparatorFree ( DataSubject subject ) {
		if ( subject.type().indexOf(AAD_SEPARATOR) >= 0 || subject.id().indexOf(AAD_SEPARATOR) >= 0
				|| subject.category().indexOf(AAD_SEPARATOR) >= 0 ) {
			throw new ShreddingException(
					"cannot seal a value for subject %s: '%s' separates the fields of the authenticated metadata, and a subject type, id or category containing it would let two different subjects authenticate as one. Choose a subject without it."
							.formatted(subject, AAD_SEPARATOR));
		}
	}

	private static void requireSeparatorFree ( KeyId key, DataSubject subject ) {
		if ( key.value().indexOf(AAD_SEPARATOR) >= 0 ) {
			throw new ShreddingException(
					"cannot seal a value for subject %s: the key store minted key id '%s', and '%s' separates the fields of the authenticated metadata; a key id containing it would let two different labels authenticate as one. Mint key ids without it."
							.formatted(subject, key, AAD_SEPARATOR));
		}
	}

	/**
	 * Refuses a key this codec cannot seal under as {@link #ALGORITHM}: one of another algorithm or
	 * length, which the JCE would accept and encrypt with all the same, or one whose material is not
	 * extractable, which cannot be measured and so cannot be vouched for.
	 */
	private static void requireSealingKey ( ActiveKey activeKey, DataSubject subject ) {
		SecretKey key = activeKey.key();
		byte[] encoded = key.getEncoded();
		if ( encoded == null ) {
			throw new ShreddingException(
					"cannot seal a value for subject %s: key %s does not expose its material (getEncoded() is null), so this codec cannot vouch that an envelope recording %s was sealed under a %d-bit AES key. A key that never leaves its hardware belongs behind a ShreddingCodec of its own."
							.formatted(subject, activeKey.id(), ALGORITHM, KEY_BITS));
		}
		int bits = encoded.length * Byte.SIZE;
		if ( !KEY_ALGORITHM.equalsIgnoreCase(key.getAlgorithm()) || bits != KEY_BITS ) {
			throw new ShreddingException(
					"cannot seal a value for subject %s: key %s is a %d-bit %s key, and this codec seals under %d-bit %s only; an envelope recording %s for it would lie about how the value was sealed. Mint %d-bit %s keys in the key store."
							.formatted(subject, activeKey.id(), bits, key.getAlgorithm(), KEY_BITS, KEY_ALGORITHM, ALGORITHM, KEY_BITS, KEY_ALGORITHM));
		}
	}

	private static String encode ( byte[] bytes ) {
		return Base64.getEncoder().encodeToString(bytes);
	}

	private static byte[] decode ( String value, String field, Sealed sealed ) {
		try {
			return Base64.getDecoder().decode(value);
		} catch (IllegalArgumentException e) {
			throw new ShreddingException(
					"the '%s' of a sealed value for subject %s under key %s is not valid base64"
							.formatted(field, sealed.subject(), sealed.key()), e);
		}
	}

	@Override
	public String toString ( ) {
		return "AesGcmShreddingCodec[%s over %s]".formatted(ALGORITHM, keyStore);
	}

}
