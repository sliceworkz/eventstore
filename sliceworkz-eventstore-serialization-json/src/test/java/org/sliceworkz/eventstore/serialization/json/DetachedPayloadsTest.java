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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.sliceworkz.eventstore.events.EventReference;
import org.sliceworkz.eventstore.events.EventType;
import org.sliceworkz.eventstore.events.Tags;
import org.sliceworkz.eventstore.serialization.json.DetachedPayloads.Detached;
import org.sliceworkz.eventstore.serialization.json.DetachedPayloads.DetachedEvent;
import org.sliceworkz.eventstore.shredding.DataSubject;
import org.sliceworkz.eventstore.shredding.KeyId;
import org.sliceworkz.eventstore.spi.EventStorage.EventToStore;
import org.sliceworkz.eventstore.spi.EventStorage.StoredEvent;
import org.sliceworkz.eventstore.stream.EventStreamId;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class DetachedPayloadsTest {

	private static final JsonMapper MAPPER = JsonMapper.builder().build();
	private static final EventStreamId STREAM = EventStreamId.forContext("payments");
	private static final Tags SEALED = Tags.of(KeyId.TAG_KEY, "k-1");

	private static String envelope ( String key, String subjectId, String category, String iv, String ct ) {
		return """
				{"alg":"A256GCM","dek":"%s","sub":{"type":"customer","id":"%s","category":"%s"},"iv":"%s","ct":"%s"}"""
				.formatted(key, subjectId, category, iv, ct);
	}

	private static final String PAYLOAD = """
			{"transferId":"t-1","cents":25000,"rate":1.10,"big":123456789012345678901234567890,
			 "from":%s,
			 "signatories":[%s,{"name":"not sealed"}],
			 "nested":{"deeper":{"to":%s}}}"""
			.formatted(
					envelope("k-1", "alice-42", "default", "iv-a", "ct-a"),
					envelope("k-1", "alice-42", "identity", "iv-b", "ct-b"),
					envelope("k-2", "bob-77", "default", "iv-c", "ct-c"));

	@Test
	void everyEmbeddedEnvelopeIsDetachedWhereverItSits ( ) {
		AtomicInteger refs = new AtomicInteger();
		Detached detached = DetachedPayloads.detach(PAYLOAD, () -> "r-" + refs.incrementAndGet());

		assertEquals(List.of("r-1", "r-2", "r-3"), detached.values().stream().map(DetachedValue::ref).toList());
		DetachedValue first = detached.values().getFirst();
		assertEquals(KeyId.of("k-1"), first.key());
		assertEquals(new DataSubject("customer", "alice-42", "default"), first.subject());
		assertEquals("iv-a", first.iv());
		assertEquals("ct-a", first.ciphertext());
		assertEquals(new DataSubject("customer", "alice-42", "identity"), detached.values().get(1).subject());

		assertFalse(detached.payload().contains("\"ct\""), detached.payload());
		assertFalse(detached.payload().contains("\"iv\""), detached.payload());
		JsonNode tree = MAPPER.readTree(detached.payload());
		assertEquals("r-1", tree.get("from").get("ref").asString());
		assertEquals("A256GCM", tree.get("from").get("alg").asString());
		assertEquals("alice-42", tree.get("from").get("sub").get("id").asString());
		assertEquals("not sealed", tree.get("signatories").get(1).get("name").asString());
		assertEquals("r-3", tree.get("nested").get("deeper").get("to").get("ref").asString());
	}

	@Test
	void embeddingPutsBackExactlyWhatWasTakenOutAndKeepsEveryNumberAsWritten ( ) {
		Detached detached = DetachedPayloads.detach(PAYLOAD);
		Map<String, DetachedValue> held = detached.values().stream().collect(Collectors.toMap(DetachedValue::ref, Function.identity()));

		String embedded = DetachedPayloads.embed(detached.payload(), held::get);

		assertEquals(MAPPER.readTree(PAYLOAD), MAPPER.readTree(embedded));
		assertTrue(embedded.contains("1.10"), "a float lost its trailing zero: " + embedded);
		assertTrue(embedded.contains("123456789012345678901234567890"), "a large integer lost precision: " + embedded);
		assertTrue(detached.payload().contains("1.10") && detached.payload().contains("123456789012345678901234567890"), detached.payload());
	}

	@Test
	void aValueNoLongerHeldStaysItsLabelAndReference ( ) {
		Detached detached = DetachedPayloads.detach(PAYLOAD);
		DetachedValue bob = detached.values().get(2);

		String embedded = DetachedPayloads.embed(detached.payload(), ref -> ref.equals(bob.ref()) ? bob : null);

		JsonNode tree = MAPPER.readTree(embedded);
		assertTrue(tree.get("from").has("ref") && !tree.get("from").has("ct"), embedded);
		assertEquals("ct-c", tree.get("nested").get("deeper").get("to").get("ct").asString());
		assertEquals(Set.of(detached.values().get(0).ref(), detached.values().get(1).ref()), DetachedPayloads.refsIn(embedded));

		// and detaching it again leaves it as it is: there is no ciphertext to take out
		Detached again = DetachedPayloads.detach(embedded);
		assertEquals(1, again.values().size());
		assertEquals("ct-c", again.values().getFirst().ciphertext());
		assertEquals(detached.values().get(0).ref(), MAPPER.readTree(again.payload()).get("from").get("ref").asString());
	}

	@Test
	void aPayloadWithNothingToMoveIsReturnedUntouched ( ) {
		String plain = "{ \"ct\": \"not an envelope\", \"ref\": 7 }";
		assertSame(plain, DetachedPayloads.detach(plain).payload());
		assertTrue(DetachedPayloads.detach(plain).values().isEmpty());
		assertSame(plain, DetachedPayloads.embed(plain, ref -> { throw new AssertionError("nothing to look up"); }));
		assertTrue(DetachedPayloads.refsIn(plain).isEmpty());
	}

	@Test
	void anEventWithoutAKeyTagIsNeverParsed ( ) {
		// not JSON at all: parsing it would throw, so passing it through proves it was not parsed
		EventToStore untagged = new EventToStore(STREAM, EventType.named("T"), "not json \"ct\"", Tags.none(), null);
		DetachedEvent detached = DetachedPayloads.detach(untagged);
		assertSame(untagged, detached.event());
		assertTrue(detached.values().isEmpty());

		StoredEvent stored = untagged.positionAt(EventReference.create(1, 1), Instant.now());
		assertSame(stored, DetachedPayloads.embed(stored, ref -> null));
		assertSame(List.of(stored).getClass(), DetachedPayloads.embed(List.of(stored), refs -> { throw new AssertionError(); }).getClass());
	}

	@Test
	void aBatchIsEmbeddedWithOneLookup ( ) {
		Detached first = DetachedPayloads.detach(PAYLOAD);
		Detached second = DetachedPayloads.detach(PAYLOAD);
		Map<String, DetachedValue> held = new java.util.HashMap<>();
		first.values().forEach(v -> held.put(v.ref(), v));
		second.values().forEach(v -> held.put(v.ref(), v));
		List<StoredEvent> page = List.of(
				new StoredEvent(STREAM, EventType.named("T"), EventReference.create(1, 1), first.payload(), SEALED, Instant.now()),
				new StoredEvent(STREAM, EventType.named("T"), EventReference.create(2, 1), second.payload(), SEALED, Instant.now()));

		AtomicInteger lookups = new AtomicInteger();
		List<StoredEvent> embedded = DetachedPayloads.embed(page, refs -> {
			lookups.incrementAndGet();
			assertEquals(6, refs.size());
			return held;
		});

		assertEquals(1, lookups.get());
		assertEquals(MAPPER.readTree(PAYLOAD), MAPPER.readTree(embedded.get(0).payload()));
		assertEquals(MAPPER.readTree(PAYLOAD), MAPPER.readTree(embedded.get(1).payload()));
	}

	@Test
	void aValueBelongsToItsSubjectAndCategory ( ) {
		DetachedValue value = new DetachedValue("r", KeyId.of("k"), new DataSubject("customer", "alice-42", "identity"), "iv", "8Kd2vRhT");
		assertTrue(value.belongsTo("customer", "alice-42", null));
		assertTrue(value.belongsTo("customer", "alice-42", "identity"));
		assertFalse(value.belongsTo("customer", "alice-42", "default"));
		assertFalse(value.belongsTo("customer", "bob-77", null));
		assertFalse(value.toString().contains("8Kd2vRhT"), "a value names no ciphertext: " + value);
	}

}
