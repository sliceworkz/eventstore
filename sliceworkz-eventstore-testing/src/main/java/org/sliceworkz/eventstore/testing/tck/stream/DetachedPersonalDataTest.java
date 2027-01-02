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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.sliceworkz.eventstore.EventStore;
import org.sliceworkz.eventstore.events.Event;
import org.sliceworkz.eventstore.events.Tags;
import org.sliceworkz.eventstore.infra.inmem.shredding.InMemoryShreddingKeyStore;
import org.sliceworkz.eventstore.migration.EventStoreImporter;
import org.sliceworkz.eventstore.query.EventFilter;
import org.sliceworkz.eventstore.query.Limit;
import org.sliceworkz.eventstore.shredding.AesGcmShreddingCodec;
import org.sliceworkz.eventstore.shredding.DataSubject;
import org.sliceworkz.eventstore.shredding.DetachedValueAudit;
import org.sliceworkz.eventstore.shredding.KeyAuditQuery;
import org.sliceworkz.eventstore.shredding.KeyId;
import org.sliceworkz.eventstore.shredding.ShreddingAudit;
import org.sliceworkz.eventstore.shredding.ErasureReason;
import org.sliceworkz.eventstore.shredding.ErasureReport;
import org.sliceworkz.eventstore.shredding.Shreddable;
import org.sliceworkz.eventstore.shredding.ShreddingCodec;
import org.sliceworkz.eventstore.shredding.ShreddingException;
import org.sliceworkz.eventstore.shredding.ShreddingKeyStore;
import org.sliceworkz.eventstore.shredding.SubjectErasureReport;
import org.sliceworkz.eventstore.spi.EventStorage;
import org.sliceworkz.eventstore.spi.EventStorageClosedException;
import org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement;
import org.sliceworkz.eventstore.spi.EventStorage.StoredEvent;
import org.sliceworkz.eventstore.stream.AppendCriteria;
import org.sliceworkz.eventstore.stream.EventStream;
import org.sliceworkz.eventstore.stream.EventStreamId;
import org.sliceworkz.eventstore.stream.OptimisticLockingException;
import org.sliceworkz.eventstore.testing.AbstractEventStoreTest;
import org.sliceworkz.eventstore.testing.EventStoreBackend.Capability;
import org.sliceworkz.eventstore.testing.ForEachBackend;
import org.sliceworkz.eventstore.testing.StorageOptions;
import org.sliceworkz.eventstore.testing.tck.stream.ShreddableEventDataTest.ContactRecorded;
import org.sliceworkz.eventstore.testing.tck.stream.ShreddableEventDataTest.DocumentSigned;
import org.sliceworkz.eventstore.testing.tck.stream.ShreddableEventDataTest.PartyDetails;
import org.sliceworkz.eventstore.testing.tck.stream.ShreddableEventDataTest.PaymentEvent;
import org.sliceworkz.eventstore.testing.tck.stream.ShreddableEventDataTest.TransferMade;

/**
 * Protected values a storage holds beside its events ({@link ShreddableValuePlacement#DETACHED}): what an
 * erasure deletes, what it leaves, and how events move between storages set differently.
 * <p>
 * What every scenario here holds a storage to, whatever its backend:
 * <ul>
 *   <li>a detached value is handed up embedded, so nothing above the storage sees the difference;</li>
 *   <li>an erasure destroys the keys and then deletes the subject's values, found by subject, and only
 *       those -- so a repeated erasure finishes one that stopped after the keys;</li>
 *   <li>a value is written with its event or not at all: a conflicting or de-duplicated append leaves
 *       none behind;</li>
 *   <li>a value gone while its key lives is an error, never an erasure;</li>
 *   <li>a storage reads both forms whatever it is set to, so a storage switched between the two, and an
 *       import between two storages set differently, read exactly as the events were written.</li>
 * </ul>
 * The whole of {@link ShreddableEventDataTest} runs against detached storages, and against embedding ones in
 * {@link EmbeddedShreddableEventDataTest}.
 */
public class DetachedPersonalDataTest extends AbstractEventStoreTest {

	private static final DataSubject ALICE = DataSubject.of("customer", "alice-42");
	private static final DataSubject BOB = DataSubject.of("customer", "bob-77");
	private static final DataSubject CAROL = DataSubject.of("customer", "carol-13");

	private static final EventStreamId STREAM = EventStreamId.forContext("payments");

	private static final Pattern CIPHERTEXT = Pattern.compile("\"ct\"\\s*:");
	private static final Pattern REFERENCE = Pattern.compile("\"ref\"\\s*:");

	private final List<EventStorage> otherStorages = new ArrayList<>();
	private EventStorage reopened;
	private ShreddingKeyStore keys;

	@Override
	protected StorageOptions storageOptions ( ) {
		return StorageOptions.defaults().withShreddableValuePlacement(ShreddableValuePlacement.DETACHED);
	}

	@AfterEach
	void destroyOtherStorages ( ) {
		for ( EventStorage storage : otherStorages ) {
			backend().destroyEventStorage(storage);
		}
		otherStorages.clear();
		if ( reopened != null ) {
			backend().destroyEventStorage(reopened);
			reopened = null;
		}
	}

	// --- one storage set to detach ------------------------------------------------------------------

	@ForEachBackend
	void aDetachedValueIsHandedUpEmbedded ( ) {
		EventStream<PaymentEvent> payments = stream(storage());
		TransferMade transfer = transfer("t-1");
		payments.append(AppendCriteria.none(), Event.of(transfer, Tags.of("transfer", "t-1")));

		assertEquals(transfer, payments.query(EventFilter.matchAll()).getFirst().data());

		String payload = rawPayloads(storage()).getFirst();
		assertEquals(2, count(CIPHERTEXT, payload), "both values come back with their ciphertext in the envelope: " + payload);
		assertEquals(0, count(REFERENCE, payload), payload);
		assertFalse(payload.contains("Alice Martin"), payload);
	}

	@ForEachBackend(requires = Capability.RAW_STORAGE_ACCESS)
	void theEventItselfHoldsNoCiphertext ( ) throws SQLException {
		stream(storage()).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));

		String stored = query("SELECT event_data::text FROM events").getFirst();
		assertEquals(0, count(CIPHERTEXT, stored), "the stored payload still holds ciphertext: " + stored);
		assertEquals(2, count(REFERENCE, stored), stored);
		assertEquals(List.of("2"), query("SELECT count(*)::text FROM detached_values"));
	}

	@ForEachBackend
	void erasingASubjectDeletesItsValuesAndNothingElse ( ) {
		EventStream<PaymentEvent> payments = stream(storage());
		payments.append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
		payments.append(AppendCriteria.none(), Event.of(transfer("t-2"), Tags.none()));

		SubjectErasureReport report = store(storage()).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17"));
		assertEquals(1, report.keysShredded());
		assertEquals(2, report.detachedValuesErased(), "Alice's value in each of the two events");

		for ( String payload : rawPayloads(storage()) ) {
			// Alice's envelope is its label and reference; Bob's still carries its ciphertext
			assertEquals(1, count(CIPHERTEXT, payload), payload);
			assertEquals(1, count(REFERENCE, payload), payload);
		}
		for ( Event<PaymentEvent> event : payments.query(EventFilter.matchAll()) ) {
			TransferMade read = (TransferMade) event.data();
			assertInstanceOf(Shreddable.Shredded.class, read.from());
			assertEquals(ALICE, read.from().subject());
			assertEquals("Bob Jansen", read.to().map(PartyDetails::name).orElse(null));
		}
	}

	@ForEachBackend
	void erasingOneCategoryDeletesThatCategoryOnly ( ) {
		DataSubject aliceName = ALICE.withCategory("identity");
		DataSubject aliceAddress = ALICE.withCategory("address");
		EventStream<PaymentEvent> payments = stream(storage());
		payments.append(AppendCriteria.none(), Event.of(
				new ContactRecorded("c-1", Shreddable.of("Alice Martin", aliceName), Shreddable.of("Kerkstraat 1", aliceAddress)), Tags.none()));

		ErasureReport report = store(storage()).eraseCategory(aliceAddress, ErasureReason.of("moved"));
		assertEquals(1, report.detachedValuesErased());

		ContactRecorded read = (ContactRecorded) payments.query(EventFilter.matchAll()).getFirst().data();
		assertEquals("Alice Martin", read.name().orElse(null));
		assertTrue(read.address().isShredded());
	}

	@ForEachBackend
	void aRepeatedErasureFinishesOneThatStoppedAfterTheKeys ( ) {
		EventStream<PaymentEvent> payments = stream(storage());
		payments.append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));

		// an erasure that destroyed the keys and stopped before the storage deleted anything
		keys().shred(ALICE, ErasureReason.of("art.17"));
		assertTrue(((TransferMade) payments.query(EventFilter.matchAll()).getFirst().data()).from().isShredded(),
				"the value is unreadable from the moment its key is gone");

		// repeated: the key store has nothing left to destroy, and the values are found by subject anyway
		SubjectErasureReport repeated = store(storage()).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17, repeated"));
		assertEquals(0, repeated.keysShredded());
		assertEquals(1, repeated.detachedValuesErased());
		assertFalse(repeated.isNoop());

		assertTrue(store(storage()).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17, once more")).isNoop());
		assertEquals(1, count(REFERENCE, rawPayloads(storage()).getFirst()));
	}

	// --- what the storage reports it holds beside its events ------------------------------------------

	@ForEachBackend
	void theAuditCountsTheValuesHeldPerCategoryAndPerKey ( ) {
		EventStream<PaymentEvent> payments = stream(storage());
		payments.append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
		payments.append(AppendCriteria.none(), Event.of(carolToBob("t-2"), Tags.none()));
		payments.append(AppendCriteria.none(), Event.of(new ContactRecorded("c-1",
				Shreddable.of("Alice Martin", ALICE.withCategory("marketing")), Shreddable.of("alice@example.org", ALICE.withCategory("marketing"))), Tags.none()));

		DetachedValueAudit audit = storage().detachedValueAudit().orElseThrow();
		assertEquals(List.of(
				new DetachedValueAudit.CategoryTotals("default", 3, 4),
				new DetachedValueAudit.CategoryTotals("marketing", 1, 2)), audit.categories(),
				"Alice, Bob twice and Carol in the default category; Alice's two values in marketing");

		DetachedValueAudit.SealedUnder bobs = sealedUnder(BOB);
		DetachedValueAudit.SealedUnder alices = sealedUnder(ALICE);
		assertEquals(Map.of(bobs.key(), 2L, alices.key(), 1L), audit.valuesSealedUnder(List.of(bobs, alices)));

		// a key is counted with its own subject only, which is how its values are found
		DetachedValueAudit.SealedUnder bobsKeyAsCarols = new DetachedValueAudit.SealedUnder(CAROL, bobs.key());
		assertEquals(Map.of(bobs.key(), 0L), audit.valuesSealedUnder(List.of(bobsKeyAsCarols)));
		assertEquals(Map.of(), audit.valuesSealedUnder(List.of()));
	}

	@ForEachBackend
	void theAuditTellsAFinishedErasureFromOneThatStoppedAfterTheKeys ( ) {
		stream(storage()).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
		DetachedValueAudit.SealedUnder alices = sealedUnder(ALICE);
		DetachedValueAudit audit = storage().detachedValueAudit().orElseThrow();

		keys().shred(ALICE, ErasureReason.of("art.17")); // keys destroyed, values not yet deleted
		assertEquals(Map.of(alices.key(), 1L), audit.valuesSealedUnder(List.of(alices)), "the key is gone, its value is still held");

		store(storage()).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17, repeated"));
		assertEquals(Map.of(alices.key(), 0L), audit.valuesSealedUnder(List.of(alices)), "finished");
		assertEquals(List.of(new DetachedValueAudit.CategoryTotals("default", 1, 1)), audit.categories(), "Bob's value is still held");
	}

	@ForEachBackend
	void aStorageThatNeverDetachedReportsNothing ( ) {
		EventStorage embedding = otherStorage("embedding", ShreddableValuePlacement.EMBEDDED);
		stream(embedding).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));

		DetachedValueAudit audit = embedding.detachedValueAudit().orElseThrow();
		assertEquals(List.of(), audit.categories());
		DetachedValueAudit.SealedUnder alices = sealedUnder(ALICE);
		assertEquals(Map.of(alices.key(), 0L), audit.valuesSealedUnder(List.of(alices)));
	}

	@ForEachBackend
	void theAuditCountsTheValuesStillInsideTheEventsErasedOrNot ( ) {
		stream(storage()).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
		assertEquals(List.of(), embedded(storage()), "a detaching storage leaves no ciphertext in its events");

		EventStorage embedding = otherStorage("embedding", ShreddableValuePlacement.EMBEDDED);
		EventStream<PaymentEvent> payments = stream(embedding);
		payments.append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
		payments.append(AppendCriteria.none(), Event.of(new DocumentSigned("doc-1", List.of(Shreddable.of("Alice Martin", ALICE), Shreddable.of("Bob Jansen", BOB))), Tags.none()));
		payments.append(AppendCriteria.none(), Event.of(new ContactRecorded("c-1",
				Shreddable.of("Alice Martin", ALICE.withCategory("marketing")), Shreddable.of("alice@example.org", ALICE.withCategory("marketing"))), Tags.none()));

		List<DetachedValueAudit.CategoryTotals> inTheEvents = List.of(
				new DetachedValueAudit.CategoryTotals("default", 2, 4),
				new DetachedValueAudit.CategoryTotals("marketing", 1, 2));
		assertEquals(inTheEvents, embedded(embedding), "each value once, those inside a list included");

		store(embedding).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17"));
		assertEquals(inTheEvents, embedded(embedding), "an erasure makes them unreadable and cannot delete them");
	}

	@ForEachBackend(requires = Capability.REOPEN)
	void theAuditCountsEachValueOfASwitchedStorageWhereItIs ( ) {
		EventStorage storage = reopen(storage(), ShreddableValuePlacement.EMBEDDED);
		stream(storage).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
		storage = reopen(storage, ShreddableValuePlacement.DETACHED);
		stream(storage).append(AppendCriteria.none(), Event.of(transfer("t-2"), Tags.none()));

		List<DetachedValueAudit.CategoryTotals> oneTransfer = List.of(new DetachedValueAudit.CategoryTotals("default", 2, 2));
		assertEquals(oneTransfer, embedded(storage));
		assertEquals(oneTransfer, storage.detachedValueAudit().orElseThrow().categories());
	}

	@ForEachBackend
	void aClosedStorageRefusesToReport ( ) {
		EventStorage detaching = otherStorage("closing", ShreddableValuePlacement.DETACHED);
		DetachedValueAudit audit = detaching.detachedValueAudit().orElseThrow();
		detaching.close();
		assertThrows(EventStorageClosedException.class, audit::categories);
		assertThrows(EventStorageClosedException.class, audit::embeddedCategories);
	}

	@ForEachBackend
	void aConflictingAppendLeavesNoValueBehind ( ) {
		EventStream<PaymentEvent> payments = stream(storage());
		payments.append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.of("account", "1")));

		// decided on an empty boundary, which the event above is in: refused, nothing stored
		assertThrows(OptimisticLockingException.class, () -> payments.append(
				AppendCriteria.of(EventFilter.forTags("account", "1"), null),
				Event.of(carolToBob("t-2"), Tags.of("account", "1"))));

		// Carol's key was minted before the append, as every key is; her value was never written
		SubjectErasureReport report = store(storage()).erase(CAROL.type(), CAROL.id(), ErasureReason.of("art.17"));
		assertEquals(0, report.detachedValuesErased(), "a refused append stored a value");
	}

	@ForEachBackend
	void aRetriedAppendStoresItsValuesOnce ( ) {
		EventStream<PaymentEvent> payments = stream(storage());
		payments.append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()).withIdempotencyKey("transfer-t-1"));
		// a retry: sealed again, under fresh references, and swallowed whole
		assertTrue(payments.append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()).withIdempotencyKey("transfer-t-1")).isEmpty());

		SubjectErasureReport report = store(storage()).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17"));
		assertEquals(1, report.detachedValuesErased(), "a swallowed retry stored its values anyway");
	}

	@ForEachBackend
	void aValueGoneWhileItsKeyLivesIsAnErrorNotAnErasure ( ) {
		EventStream<PaymentEvent> payments = stream(storage());
		payments.append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));

		// the values gone without the keys: what a copy of the events without their values looks like
		assertEquals(1, storage().eraseDetachedValues(ALICE.type(), ALICE.id(), null));

		assertThrows(ShreddingException.class, () -> payments.query(EventFilter.matchAll()));
	}

	@ForEachBackend
	void anErasureByAnotherInstanceIsSeenByAReaderThatCachedTheKey ( ) {
		stream(storage()).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));

		EventStream<PaymentEvent> reader = EventStore.on(storage()).shredding(AesGcmShreddingCodec.over(new CachingKeyStore(keys()))).build()
				.getEventStream(STREAM, PaymentEvent.class);
		assertEquals(transfer("t-1"), reader.query(EventFilter.matchAll()).getFirst().data());

		// through a store that knows nothing of what the reader cached
		store(storage()).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17"));

		TransferMade read = (TransferMade) reader.query(EventFilter.matchAll()).getFirst().data();
		assertTrue(read.from().isShredded(), "the cached key must not turn an erasure into a failed read");
		assertTrue(read.to().isPresent());
	}

	@ForEachBackend
	void aReaderWithoutKeysSeesAGoneValueAsWithheld ( ) {
		stream(storage()).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
		store(storage()).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17"));

		// a reader that may not resolve keys cannot tell an erased value from one it may not read
		TransferMade read = (TransferMade) EventStore.on(storage()).shredding(ShreddingCodec.withholdingAll()).build()
				.getEventStream(STREAM, PaymentEvent.class).query(EventFilter.matchAll()).getFirst().data();
		assertTrue(read.from().isWithheld());
		assertTrue(read.to().isWithheld());
	}

	@ForEachBackend
	void aStorageSetToEmbedDeletesNothing ( ) {
		EventStorage embedding = otherStorage("embedding", ShreddableValuePlacement.EMBEDDED);
		EventStream<PaymentEvent> payments = stream(embedding);
		payments.append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));

		SubjectErasureReport report = store(embedding).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17"));
		assertEquals(1, report.keysShredded());
		assertEquals(0, report.detachedValuesErased());
		// the ciphertext stays in the event, unreadable
		assertEquals(2, count(CIPHERTEXT, rawPayloads(embedding).getFirst()));
		assertTrue(((TransferMade) payments.query(EventFilter.matchAll()).getFirst().data()).from().isShredded());
	}

	// --- one storage, switched between the two ---------------------------------------------------------

	@ForEachBackend(requires = Capability.REOPEN)
	void aStorageSwitchedBetweenTheTwoReadsEveryEventAsItWasWritten ( ) {
		EventStorage storage = reopen(storage(), ShreddableValuePlacement.EMBEDDED);
		stream(storage).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));

		// upgraded: from here on, values go beside the events
		storage = reopen(storage, ShreddableValuePlacement.DETACHED);
		stream(storage).append(AppendCriteria.none(), Event.of(transfer("t-2"), Tags.none()));
		assertEquals(List.of(transfer("t-1"), transfer("t-2")), data(stream(storage)));

		SubjectErasureReport report = store(storage).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17"));
		assertEquals(1, report.keysShredded(), "one key, whatever form her values were written in");
		assertEquals(1, report.detachedValuesErased(), "only the value written after the switch is beside its event");

		List<String> payloads = rawPayloads(storage);
		assertEquals(2, count(CIPHERTEXT, payloads.get(0)), "an event written embedded is never rewritten: " + payloads.get(0));
		assertEquals(1, count(CIPHERTEXT, payloads.get(1)), payloads.get(1));
		assertEquals(1, count(REFERENCE, payloads.get(1)), payloads.get(1));

		// switched back: the values detached in between are still read, and erased
		storage = reopen(storage, ShreddableValuePlacement.EMBEDDED);
		stream(storage).append(AppendCriteria.none(), Event.of(carolToBob("t-3"), Tags.none()));
		for ( Event<PaymentEvent> event : stream(storage).query(EventFilter.matchAll()) ) {
			TransferMade read = (TransferMade) event.data();
			assertEquals("Bob Jansen", read.to().map(PartyDetails::name).orElse(null));
		}
		SubjectErasureReport bob = store(storage).erase(BOB.type(), BOB.id(), ErasureReason.of("art.17"));
		assertEquals(1, bob.detachedValuesErased(), "the value detached before the switch back");
		assertTrue(stream(storage).query(EventFilter.matchAll()).stream()
				.allMatch(e -> ((TransferMade) e.data()).to().isShredded()));
	}

	// --- copying events between storages ------------------------------------------------------------

	@ForEachBackend(requires = Capability.IMPORT)
	void anImportConvertsBetweenTheTwoInEveryDirection ( ) {
		for ( ShreddableValuePlacement from : ShreddableValuePlacement.values() ) {
			for ( ShreddableValuePlacement to : ShreddableValuePlacement.values() ) {
				String combination = from.name().toLowerCase() + "_to_" + to.name().toLowerCase();
				EventStorage source = otherStorage("src_" + combination, from);
				EventStorage target = otherStorage("tgt_" + combination, to);

				DocumentSigned signed = new DocumentSigned("doc-1", List.of(Shreddable.of("Alice Martin", ALICE), Shreddable.of("Bob Jansen", BOB)));
				stream(source).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
				stream(source).append(AppendCriteria.none(), Event.of(signed, Tags.none()));

				EventStoreImporter.from(source).to(target).run();

				assertEquals(List.of(transfer("t-1"), signed), data(stream(target)), combination);
				for ( String payload : rawPayloads(target) ) {
					assertEquals(0, count(REFERENCE, payload), "handed up embedded whatever the target's placement, " + combination);
				}

				// the target's values are its own: erasing there deletes what the target holds beside its
				// events, in the target's placement
				ErasureReport erased = store(target).eraseCategory(BOB, ErasureReason.of("art.17, " + combination));
				assertEquals(to == ShreddableValuePlacement.DETACHED ? 2 : 0, erased.detachedValuesErased(), combination);
				assertTrue(data(stream(target)).stream().allMatch(DetachedPersonalDataTest::bobIsShredded), combination);
				// the source's values were imported, never moved: a detached source keeps its own
				assertEquals(from == ShreddableValuePlacement.DETACHED ? 2 : 0,
						source.eraseDetachedValues(BOB.type(), BOB.id(), null), combination);

				// a storage holds connections of its own (PostgreSQL's notification monitors), so the
				// combinations do not all stay open at once
				release(source);
				release(target);
			}
		}
	}

	@ForEachBackend(requires = { Capability.IMPORT, Capability.REOPEN })
	void anImportOfAStorageHoldingBothFormsReadsAsWritten ( ) {
		EventStorage source = reopen(storage(), ShreddableValuePlacement.EMBEDDED);
		stream(source).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
		source = reopen(source, ShreddableValuePlacement.DETACHED);
		stream(source).append(AppendCriteria.none(), Event.of(transfer("t-2"), Tags.none()));

		for ( ShreddableValuePlacement to : ShreddableValuePlacement.values() ) {
			EventStorage target = otherStorage("tgt_mixed_" + to.name().toLowerCase(), to);
			EventStoreImporter.from(source).to(target).run();
			assertEquals(List.of(transfer("t-1"), transfer("t-2")), data(stream(target)), to.name());
			assertEquals(to == ShreddableValuePlacement.DETACHED ? 2 : 0,
					target.eraseDetachedValues(ALICE.type(), ALICE.id(), null), "every value is written in the target's own placement");
			release(target);
		}
	}

	@ForEachBackend(requires = Capability.IMPORT)
	void anErasedDetachedValueTravelsAsItsLabel ( ) {
		stream(storage()).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
		store(storage()).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17"));

		for ( ShreddableValuePlacement to : ShreddableValuePlacement.values() ) {
			EventStorage target = otherStorage("tgt_erased_" + to.name().toLowerCase(), to);
			EventStoreImporter.from(storage()).to(target).run();

			String payload = rawPayloads(target).getFirst();
			assertEquals(1, count(REFERENCE, payload), "Alice's value is its label and reference wherever it goes: " + payload);
			assertEquals(1, count(CIPHERTEXT, payload), payload);
			TransferMade read = (TransferMade) stream(target).query(EventFilter.matchAll()).getFirst().data();
			assertTrue(read.from().isShredded());
			assertEquals("Bob Jansen", read.to().map(PartyDetails::name).orElse(null));
			release(target);
		}
	}

	@ForEachBackend(requires = Capability.IMPORT)
	void anEmbeddedValueWhoseKeyIsGoneMovesBesideTheEvent ( ) {
		EventStorage source = otherStorage("embedded_src", ShreddableValuePlacement.EMBEDDED);
		stream(source).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
		store(source).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17"));

		EventStoreImporter.from(source).to(storage()).run();

		assertTrue(((TransferMade) stream(storage()).query(EventFilter.matchAll()).getFirst().data()).from().isShredded());
		// its ciphertext moved with it, and the target's erasure finds it
		assertEquals(1, store(storage()).erase(ALICE.type(), ALICE.id(), ErasureReason.of("art.17, on the copy")).detachedValuesErased());
	}

	@ForEachBackend(requires = Capability.IMPORT)
	void anImportWhoseKeysWereLeftBehindFailsRatherThanReadingAsErased ( ) {
		stream(storage()).append(AppendCriteria.none(), Event.of(transfer("t-1"), Tags.none()));
		EventStorage target = otherStorage("tgt_no_keys", ShreddableValuePlacement.DETACHED);
		EventStoreImporter.from(storage()).to(target).run();

		EventStream<PaymentEvent> withoutKeys = EventStore.on(target).shredding(AesGcmShreddingCodec.over(new InMemoryShreddingKeyStore())).build()
				.getEventStream(STREAM, PaymentEvent.class);
		assertThrows(ShreddingException.class, () -> withoutKeys.query(EventFilter.matchAll()));
	}

	// --- helpers --------------------------------------------------------------------------------------

	private static boolean bobIsShredded ( PaymentEvent event ) {
		return switch ( event ) {
			case TransferMade transfer -> transfer.to().isShredded() && transfer.from().isPresent();
			case DocumentSigned signed -> signed.signatories().get(1).isShredded() && signed.signatories().get(0).isPresent();
			default -> false;
		};
	}

	private TransferMade transfer ( String id ) {
		return new TransferMade(id, 25000, "alice-42", "bob-77",
				Shreddable.of(new PartyDetails("Alice Martin", "BE68 5390 0754 7034"), ALICE),
				Shreddable.of(new PartyDetails("Bob Jansen", "NL91 ABNA 0417 1643 00"), BOB));
	}

	private TransferMade carolToBob ( String id ) {
		return new TransferMade(id, 1200, "carol-13", "bob-77",
				Shreddable.of(new PartyDetails("Carol Peeters", "BE71 0961 2345 6769"), CAROL),
				Shreddable.of(new PartyDetails("Bob Jansen", "NL91 ABNA 0417 1643 00"), BOB));
	}

	/** The key the subject's values are sealed under, as the key store reports it. */
	private static List<DetachedValueAudit.CategoryTotals> embedded ( EventStorage storage ) {
		return storage.detachedValueAudit().orElseThrow().embeddedCategories().orElseThrow();
	}

	private DetachedValueAudit.SealedUnder sealedUnder ( DataSubject subject ) {
		ShreddingAudit.KeyRecord record = keys().audit().orElseThrow()
				.keys(KeyAuditQuery.forSubject(subject.type(), subject.id()).withCategory(subject.category())).getFirst();
		return new DetachedValueAudit.SealedUnder(subject, record.id());
	}

	/** The storage the scenario works on, the reopened one when it was reopened. */
	private EventStorage storage ( ) {
		return reopened != null ? reopened : eventStorage();
	}

	/** One key store per scenario, shared by every storage it opens: a key store is per deployment. */
	private ShreddingKeyStore keys ( ) {
		if ( keys == null ) {
			keys = backend().shreddingKeyStore(eventStorage());
		}
		return keys;
	}

	private EventStore store ( EventStorage storage ) {
		return EventStore.on(storage).shredding(AesGcmShreddingCodec.over(keys())).build();
	}

	private EventStream<PaymentEvent> stream ( EventStorage storage ) {
		return store(storage).getEventStream(STREAM, PaymentEvent.class);
	}

	private static List<PaymentEvent> data ( EventStream<PaymentEvent> stream ) {
		return stream.query(EventFilter.matchAll()).stream().map(Event::data).toList();
	}

	/** The payloads as the storage hands them up: no codec, nothing decrypted. */
	private static List<String> rawPayloads ( EventStorage storage ) {
		return storage.query(EventFilter.matchAll(), STREAM, null, Limit.none()).stream().map(StoredEvent::payload).toList();
	}

	private EventStorage otherStorage ( String discriminator, ShreddableValuePlacement placement ) {
		keys(); // bound to the scenario's own storage, before any other exists
		EventStorage storage = backend().createEventStorage(StorageOptions.defaults().withDiscriminator(discriminator).withShreddableValuePlacement(placement));
		otherStorages.add(storage);
		return storage;
	}

	private void release ( EventStorage storage ) {
		otherStorages.remove(storage);
		backend().destroyEventStorage(storage);
	}

	private EventStorage reopen ( EventStorage storage, ShreddableValuePlacement placement ) {
		keys(); // bound before the storage it is found by is closed
		reopened = backend().reopenEventStorage(storage, storageOptions().withShreddableValuePlacement(placement));
		return reopened;
	}

	/** The key store of another instance: what it resolved once it answers from memory for good. */
	private static final class CachingKeyStore implements ShreddingKeyStore {

		private final ShreddingKeyStore delegate;
		private final Map<KeyId, KeyResolution> cache = new HashMap<>();

		CachingKeyStore ( ShreddingKeyStore delegate ) {
			this.delegate = delegate;
		}

		@Override
		public ActiveKey keyFor ( DataSubject subject ) {
			return delegate.keyFor(subject);
		}

		@Override
		public KeyResolution resolveKey ( KeyId key ) {
			return cache.computeIfAbsent(key, delegate::resolveKey);
		}

		@Override
		public KeyResolution resolveKeyUncached ( KeyId key ) {
			return delegate.resolveKeyUncached(key);
		}

		@Override
		public List<KeyId> shred ( DataSubject subject, ErasureReason reason ) {
			return delegate.shred(subject, reason);
		}

	}

	private static int count ( Pattern pattern, String text ) {
		Matcher matcher = pattern.matcher(text);
		int count = 0;
		while ( matcher.find() ) {
			count++;
		}
		return count;
	}

	private List<String> query ( String sql ) throws SQLException {
		DataSource dataSource = dataSource().orElseThrow();
		List<String> rows = new ArrayList<>();
		try ( Connection connection = dataSource.getConnection(); PreparedStatement stmt = connection.prepareStatement(sql); ResultSet rs = stmt.executeQuery() ) {
			while ( rs.next() ) {
				rows.add(rs.getString(1));
			}
		}
		return rows;
	}

}
