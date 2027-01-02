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

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import org.sliceworkz.eventstore.events.Tags;
import org.sliceworkz.eventstore.shredding.DataSubject;
import org.sliceworkz.eventstore.shredding.KeyId;
import org.sliceworkz.eventstore.spi.EventStorage.EventToStore;
import org.sliceworkz.eventstore.spi.EventStorage.StoredEvent;
import org.sliceworkz.eventstore.spi.EventStorageException;
import org.sliceworkz.eventstore.spi.EventToImport;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Moves the ciphertext of protected values between an event's payload and the storage beside it, for a
 * storage set to {@link org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement#DETACHED}.
 * <p>
 * A sealed value is written into a payload as an envelope:
 * <pre>{@code
 * embedded:  { "alg": "A256GCM", "dek": "k-7f2a…", "sub": { "type", "id", "category" }, "iv": "…", "ct": "…" }
 * detached:  { "alg": "A256GCM", "dek": "k-7f2a…", "sub": { "type", "id", "category" }, "ref": "…" }
 * }</pre>
 * {@link #detach} turns the first into the second and hands back the {@link DetachedValue}s holding what
 * it took out; {@link #embed} puts them back. Neither needs a key: the codec authenticates the algorithm,
 * the key and the subject, never where the ciphertext sits, so moving it changes nothing a reader checks.
 * That is what lets a storage hand its events up in the embedded form whichever form it stores them in,
 * and lets an import between two storages set differently convert them on the way.
 * <p>
 * A detached envelope whose value is no longer held — its subject was erased — is left as it is by
 * {@link #embed}, and passed through unchanged by {@link #detach}: the reader judges it by its key.
 * <p>
 * Only an event tagged with a key ({@code dek:}, see {@link KeyId#TAG_KEY}) can hold a sealed value, since
 * the store tags every event it seals a value of; every other payload is returned untouched without being
 * parsed, and so is one holding no envelope of the form looked for. A payload is rewritten only when an
 * envelope in it changes, and then through a mapper that keeps every number as written.
 */
public final class DetachedPayloads {

	/** The envelope's algorithm. */
	public static final String FIELD_ALGORITHM = "alg";
	/** The envelope's key id. */
	public static final String FIELD_KEY = "dek";
	/** The envelope's subject. */
	public static final String FIELD_SUBJECT = "sub";
	/** The subject's type. */
	public static final String FIELD_SUBJECT_TYPE = "type";
	/** The subject's id. */
	public static final String FIELD_SUBJECT_ID = "id";
	/** The subject's category. */
	public static final String FIELD_SUBJECT_CATEGORY = "category";
	/** The initialisation vector of an embedded envelope. */
	public static final String FIELD_IV = "iv";
	/** The ciphertext of an embedded envelope. */
	public static final String FIELD_CIPHERTEXT = "ct";
	/** The reference of a detached envelope, naming the {@link DetachedValue} that holds its ciphertext. */
	public static final String FIELD_REF = "ref";

	// Floats as BigDecimal and their trailing zeroes kept, so a payload rewritten here keeps every number as
	// written; an integer too large for a long is read as a BigInteger anyway. Nothing is bound to a class.
	private static final JsonMapper MAPPER = JsonMapper.builder()
			.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
			.disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
			.build();

	private DetachedPayloads ( ) {
	}

	/**
	 * A payload with its ciphertext taken out, and what was taken out.
	 *
	 * @param payload the payload to store
	 * @param values  the ciphertext of each envelope detached, in the order met; empty when nothing was
	 */
	public record Detached ( String payload, List<DetachedValue> values ) {

		/**
		 * Copies the values.
		 */
		public Detached {
			values = List.copyOf(values);
		}

	}

	/**
	 * An event to append, in the form a storage writes it, and the values to write beside it.
	 *
	 * @param event  the event, its payload detached
	 * @param values the values to write in the same transaction as the event
	 */
	public record DetachedEvent ( EventToStore event, List<DetachedValue> values ) {
	}

	/**
	 * An event to import, in the form a storage writes it, and the values to write beside it.
	 *
	 * @param event  the event, its payload detached
	 * @param values the values to write in the same transaction as the event
	 */
	public record DetachedImport ( EventToImport event, List<DetachedValue> values ) {
	}

	/**
	 * @param tags an event's tags
	 * @return whether the event can hold a sealed value: it carries a key tag
	 */
	public static boolean maySealValues ( Tags tags ) {
		return tags != null && !tags.tags(KeyId.TAG_KEY).isEmpty();
	}

	/**
	 * Takes the ciphertext out of every embedded envelope of an event to append.
	 *
	 * @param event the event as the store hands it to the storage
	 * @return the event to write and the values to write beside it; the event unchanged and no values
	 *         when it holds nothing to detach
	 */
	public static DetachedEvent detach ( EventToStore event ) {
		if ( !maySealValues(event.tags()) ) {
			return new DetachedEvent(event, List.of());
		}
		Detached detached = detach(event.payload());
		if ( detached.values().isEmpty() ) {
			return new DetachedEvent(event, List.of());
		}
		return new DetachedEvent(new EventToStore(event.stream(), event.type(), detached.payload(), event.tags(), event.idempotencyKey()), detached.values());
	}

	/**
	 * Takes the ciphertext out of every embedded envelope of an event to import.
	 *
	 * @param event the event as the importer hands it to the storage
	 * @return the event to write and the values to write beside it; the event unchanged and no values
	 *         when it holds nothing to detach
	 */
	public static DetachedImport detach ( EventToImport event ) {
		if ( !maySealValues(event.tags()) ) {
			return new DetachedImport(event, List.of());
		}
		Detached detached = detach(event.payload());
		if ( detached.values().isEmpty() ) {
			return new DetachedImport(event, List.of());
		}
		return new DetachedImport(event.withPayload(detached.payload()), detached.values());
	}

	/**
	 * Takes the ciphertext out of every embedded envelope of a payload, under a fresh reference each.
	 *
	 * @param payload one JSON document
	 * @return the payload to store and the values taken out of it; the payload unchanged when it holds no
	 *         embedded envelope
	 */
	public static Detached detach ( String payload ) {
		return detach(payload, () -> UUID.randomUUID().toString());
	}

	/**
	 * Takes the ciphertext out of every embedded envelope of a payload.
	 *
	 * @param payload one JSON document
	 * @param refs    mints the reference of each value
	 * @return the payload to store and the values taken out of it; the payload unchanged when it holds no
	 *         embedded envelope
	 */
	public static Detached detach ( String payload, Supplier<String> refs ) {
		if ( payload == null || !payload.contains("\"" + FIELD_CIPHERTEXT + "\"") ) {
			return new Detached(payload, List.of());
		}
		JsonNode tree = parse(payload);
		List<DetachedValue> values = new ArrayList<>();
		JsonNode rewritten = detachIn(tree, values, refs);
		return values.isEmpty() ? new Detached(payload, List.of()) : new Detached(MAPPER.writeValueAsString(rewritten), values);
	}

	/**
	 * Whose values a stored event holds embedded, for counting them.
	 *
	 * @param event an event as stored
	 * @return the subject of each embedded envelope, one entry per envelope, in the order met; empty when
	 *         it holds none
	 */
	public static List<DataSubject> embeddedSubjectsIn ( StoredEvent event ) {
		if ( !maySealValues(event.tags()) || event.payload() == null || !event.payload().contains("\"" + FIELD_CIPHERTEXT + "\"") ) {
			return List.of();
		}
		List<DataSubject> subjects = new ArrayList<>();
		collectEmbeddedSubjects(parse(event.payload()), subjects);
		return subjects;
	}

	/**
	 * The references of the detached envelopes in a stored event, to look their values up.
	 *
	 * @param event an event as stored
	 * @return the references, in the order met; empty when it holds none
	 */
	public static Set<String> refsIn ( StoredEvent event ) {
		if ( !maySealValues(event.tags()) ) {
			return Set.of();
		}
		return refsIn(event.payload());
	}

	/**
	 * The references of the detached envelopes in a payload.
	 *
	 * @param payload one JSON document
	 * @return the references, in the order met; empty when it holds none
	 */
	public static Set<String> refsIn ( String payload ) {
		if ( payload == null || !payload.contains("\"" + FIELD_REF + "\"") ) {
			return Set.of();
		}
		Set<String> refs = new LinkedHashSet<>();
		collectRefs(parse(payload), refs);
		return refs;
	}

	/**
	 * The references of the detached envelopes in a batch of stored events.
	 *
	 * @param events events as stored
	 * @return every reference, without repeats
	 */
	public static Set<String> refsIn ( Collection<StoredEvent> events ) {
		Set<String> refs = new LinkedHashSet<>();
		for ( StoredEvent event : events ) {
			refs.addAll(refsIn(event));
		}
		return refs;
	}

	/**
	 * Puts the ciphertext back in every detached envelope of a payload whose value is held.
	 *
	 * @param payload one JSON document, as stored
	 * @param values  the values held, by reference
	 * @return the payload with the ciphertext embedded; unchanged when it holds no detached envelope whose
	 *         value is held
	 */
	public static String embed ( String payload, Function<String, DetachedValue> values ) {
		if ( payload == null || !payload.contains("\"" + FIELD_REF + "\"") ) {
			return payload;
		}
		JsonNode tree = parse(payload);
		boolean[] changed = { false };
		JsonNode rewritten = embedIn(tree, values, changed);
		return changed[0] ? MAPPER.writeValueAsString(rewritten) : payload;
	}

	/**
	 * Puts the ciphertext back in the detached envelopes of a batch of stored events, looking up every
	 * value the batch needs at once.
	 *
	 * @param events events as stored
	 * @param lookup answers the values held for a set of references; references it does not answer are
	 *               values no longer held. Not called when the batch holds no detached envelope
	 * @return the events in the embedded form, in the same order; the same list when nothing changed
	 */
	public static List<StoredEvent> embed ( List<StoredEvent> events, Function<Set<String>, Map<String, DetachedValue>> lookup ) {
		Set<String> refs = refsIn(events);
		if ( refs.isEmpty() ) {
			return events;
		}
		Map<String, DetachedValue> held = new HashMap<>(lookup.apply(refs));
		List<StoredEvent> embedded = new ArrayList<>(events.size());
		for ( StoredEvent event : events ) {
			embedded.add(embed(event, held::get));
		}
		return embedded;
	}

	/**
	 * Puts the ciphertext back in the detached envelopes of a stored event.
	 *
	 * @param event  an event as stored
	 * @param values the values held, by reference
	 * @return the event in the embedded form; the same event when nothing changed
	 */
	public static StoredEvent embed ( StoredEvent event, Function<String, DetachedValue> values ) {
		if ( !maySealValues(event.tags()) ) {
			return event;
		}
		String payload = embed(event.payload(), values);
		if ( payload == event.payload() ) {
			return event;
		}
		return new StoredEvent(event.stream(), event.type(), event.reference(), payload, event.tags(), event.timestamp(), event.idempotencyKey());
	}

	private static JsonNode parse ( String payload ) {
		try {
			return MAPPER.readTree(payload);
		} catch ( JacksonException e ) {
			throw new EventStorageException("a payload holding sealed values is not a JSON document", e);
		}
	}

	private static JsonNode detachIn ( JsonNode node, List<DetachedValue> values, Supplier<String> refs ) {
		if ( node instanceof ObjectNode object ) {
			if ( isEmbeddedEnvelope(object) ) {
				DetachedValue value = new DetachedValue(
						refs.get(),
						KeyId.of(object.get(FIELD_KEY).asString()),
						subjectOf(object.get(FIELD_SUBJECT)),
						object.get(FIELD_IV).asString(),
						object.get(FIELD_CIPHERTEXT).asString());
				values.add(value);
				ObjectNode detached = MAPPER.createObjectNode();
				detached.set(FIELD_ALGORITHM, object.get(FIELD_ALGORITHM));
				detached.set(FIELD_KEY, object.get(FIELD_KEY));
				detached.set(FIELD_SUBJECT, object.get(FIELD_SUBJECT));
				detached.put(FIELD_REF, value.ref());
				return detached;
			}
			for ( String name : new ArrayList<>(object.propertyNames()) ) {
				JsonNode child = object.get(name);
				JsonNode rewritten = detachIn(child, values, refs);
				if ( rewritten != child ) {
					object.set(name, rewritten);
				}
			}
		} else if ( node instanceof ArrayNode array ) {
			for ( int i = 0; i < array.size(); i++ ) {
				JsonNode child = array.get(i);
				JsonNode rewritten = detachIn(child, values, refs);
				if ( rewritten != child ) {
					array.set(i, rewritten);
				}
			}
		}
		return node;
	}

	private static JsonNode embedIn ( JsonNode node, Function<String, DetachedValue> values, boolean[] changed ) {
		if ( node instanceof ObjectNode object ) {
			if ( isDetachedEnvelope(object) ) {
				DetachedValue value = values.apply(object.get(FIELD_REF).asString());
				if ( value == null ) {
					return node; // no longer held: left as its label, judged by its key
				}
				ObjectNode embedded = MAPPER.createObjectNode();
				embedded.set(FIELD_ALGORITHM, object.get(FIELD_ALGORITHM));
				embedded.set(FIELD_KEY, object.get(FIELD_KEY));
				embedded.set(FIELD_SUBJECT, object.get(FIELD_SUBJECT));
				embedded.put(FIELD_IV, value.iv());
				embedded.put(FIELD_CIPHERTEXT, value.ciphertext());
				changed[0] = true;
				return embedded;
			}
			for ( String name : new ArrayList<>(object.propertyNames()) ) {
				JsonNode child = object.get(name);
				JsonNode rewritten = embedIn(child, values, changed);
				if ( rewritten != child ) {
					object.set(name, rewritten);
				}
			}
		} else if ( node instanceof ArrayNode array ) {
			for ( int i = 0; i < array.size(); i++ ) {
				JsonNode child = array.get(i);
				JsonNode rewritten = embedIn(child, values, changed);
				if ( rewritten != child ) {
					array.set(i, rewritten);
				}
			}
		}
		return node;
	}

	private static void collectEmbeddedSubjects ( JsonNode node, List<DataSubject> subjects ) {
		if ( node instanceof ObjectNode object ) {
			if ( isEmbeddedEnvelope(object) ) {
				subjects.add(subjectOf(object.get(FIELD_SUBJECT)));
				return;
			}
			for ( JsonNode child : object.values() ) {
				collectEmbeddedSubjects(child, subjects);
			}
		} else if ( node instanceof ArrayNode array ) {
			for ( JsonNode child : array ) {
				collectEmbeddedSubjects(child, subjects);
			}
		}
	}

	private static void collectRefs ( JsonNode node, Set<String> refs ) {
		if ( node instanceof ObjectNode object ) {
			if ( isDetachedEnvelope(object) ) {
				refs.add(object.get(FIELD_REF).asString());
				return;
			}
			for ( JsonNode child : object.values() ) {
				collectRefs(child, refs);
			}
		} else if ( node instanceof ArrayNode array ) {
			for ( JsonNode child : array ) {
				collectRefs(child, refs);
			}
		}
	}

	private static boolean isLabelled ( ObjectNode object ) {
		JsonNode subject = object.get(FIELD_SUBJECT);
		return isText(object.get(FIELD_ALGORITHM)) && isText(object.get(FIELD_KEY))
				&& subject != null && subject.isObject()
				&& isText(subject.get(FIELD_SUBJECT_TYPE)) && isText(subject.get(FIELD_SUBJECT_ID)) && isText(subject.get(FIELD_SUBJECT_CATEGORY));
	}

	/**
	 * @param object a JSON object
	 * @return whether it is a sealed envelope carrying its ciphertext
	 */
	public static boolean isEmbeddedEnvelope ( ObjectNode object ) {
		return isLabelled(object) && isText(object.get(FIELD_IV)) && isText(object.get(FIELD_CIPHERTEXT)) && !object.has(FIELD_REF);
	}

	/**
	 * @param object a JSON object
	 * @return whether it is a sealed envelope whose ciphertext is held beside the event
	 */
	public static boolean isDetachedEnvelope ( ObjectNode object ) {
		return isLabelled(object) && isText(object.get(FIELD_REF)) && !object.has(FIELD_CIPHERTEXT);
	}

	private static boolean isText ( JsonNode node ) {
		return node != null && node.isString();
	}

	private static DataSubject subjectOf ( JsonNode node ) {
		return new DataSubject(
				node.get(FIELD_SUBJECT_TYPE).asString(),
				node.get(FIELD_SUBJECT_ID).asString(),
				node.get(FIELD_SUBJECT_CATEGORY).asString());
	}

}
