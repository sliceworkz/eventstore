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
package org.sliceworkz.eventstore.testing.tck.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.sliceworkz.eventstore.spi.EventStorage.LeaseRequest;
import org.sliceworkz.eventstore.spi.EventStorage.LeaseResponse;
import org.sliceworkz.eventstore.spi.EventStorage.LeaseStatus;
import org.sliceworkz.eventstore.spi.EventStorageClosedException;
import org.sliceworkz.eventstore.testing.AbstractEventStoreTest;
import org.sliceworkz.eventstore.testing.EventStoreBackend.Capability;
import org.sliceworkz.eventstore.testing.ForEachBackend;

/**
 * Shared compliance scenarios for {@code requestLeases}, the batch form of {@code requestLease}: a
 * contender holding many leases renews them in one call. Every request in a batch must be answered
 * exactly as it would be on its own ({@link LeaseTest} pins those answers), in the order of the batch;
 * a batch naming a lease twice is refused with nothing written; and batches racing each other — the
 * same leases in opposite orders, or many contenders for the same leases — neither deadlock nor elect
 * two leaders.
 */
public class LeaseBatchTest extends AbstractEventStoreTest {

	private static final Duration LONG_TTL = Duration.ofSeconds(60);

	private static LeaseRequest request ( String lease, String owner, long priority ) {
		return new LeaseRequest(lease, owner, priority, LONG_TTL);
	}

	@ForEachBackend(requires = Capability.LEASE)
	public void testEachRequestOfABatchIsAnsweredAsItWouldBeAloneInTheOrderOfTheBatch ( ) {
		eventStorage().requestLease(request("tck/batch/held", "owner-a", 0));

		List<LeaseResponse> responses = eventStorage().requestLeases(List.of(
				request("tck/batch/free", "owner-b", 0),
				request("tck/batch/held", "owner-b", 0)));

		assertEquals(2, responses.size());
		assertEquals(new LeaseResponse(LeaseStatus.LEADER, 1, "owner-b"), responses.get(0));
		assertEquals(new LeaseResponse(LeaseStatus.STANDBY, 1, "owner-a"), responses.get(1));
	}

	@ForEachBackend(requires = Capability.LEASE)
	public void testABatchRenewsWhatItHoldsUnderTheSameTokens ( ) {
		List<LeaseRequest> batch = List.of(
				request("tck/batch/one", "owner-a", 0),
				request("tck/batch/two", "owner-a", 0),
				request("tck/batch/three", "owner-a", 0));
		eventStorage().requestLeases(batch);

		List<LeaseResponse> renewal = eventStorage().requestLeases(batch);

		renewal.forEach(r -> assertEquals(new LeaseResponse(LeaseStatus.LEADER, 1, "owner-a"), r));
		assertEquals(3, eventStorage().getLeases().size());
	}

	@ForEachBackend(requires = Capability.LEASE)
	public void testABatchAsksAStepDownWhereAHigherPriorityContenderWaits ( ) {
		eventStorage().requestLeases(List.of(request("tck/batch/one", "owner-a", 1), request("tck/batch/two", "owner-a", 1)));
		assertEquals(LeaseStatus.STANDBY, eventStorage().requestLease(request("tck/batch/two", "owner-preferred", 2)).status());

		List<LeaseResponse> renewal = eventStorage().requestLeases(List.of(request("tck/batch/one", "owner-a", 1), request("tck/batch/two", "owner-a", 1)));

		assertEquals(LeaseStatus.LEADER, renewal.get(0).status());
		assertEquals(LeaseStatus.LEADER_STEP_DOWN_REQUESTED, renewal.get(1).status());
	}

	@ForEachBackend(requires = Capability.LEASE)
	public void testAnEmptyBatchAsksNothing ( ) {
		assertEquals(List.of(), eventStorage().requestLeases(List.of()));
		assertTrue(eventStorage().getLeases().isEmpty());
	}

	@ForEachBackend(requires = Capability.LEASE)
	public void testABatchNamingALeaseTwiceIsRefusedWithNothingWritten ( ) {
		IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> eventStorage().requestLeases(List.of(
				request("tck/batch/other", "owner-a", 0),
				request("tck/batch/twice", "owner-a", 0),
				request("tck/batch/twice", "owner-a", 0))));

		assertTrue(refused.getMessage().contains("tck/batch/twice"), refused.getMessage());
		assertTrue(eventStorage().getLeases().isEmpty(), "a refused batch writes nothing");
	}

	@ForEachBackend(requires = Capability.LEASE)
	public void testABatchHoldingANullRequestOrNoListIsRefused ( ) {
		assertThrows(IllegalArgumentException.class, () -> eventStorage().requestLeases(null));
		assertThrows(IllegalArgumentException.class, () -> eventStorage().requestLeases(Arrays.asList(request("tck/batch/one", "owner-a", 0), null)));
		assertTrue(eventStorage().getLeases().isEmpty());
	}

	/**
	 * Two contenders batching the same leases, each listing them in the opposite order of the other: a
	 * backend locking per lease in the order of the batch would deadlock here. Every batch must complete,
	 * and every lease must end with exactly one of the two as its leader.
	 */
	@ForEachBackend(requires = Capability.LEASE)
	public void testBatchesOverTheSameLeasesInOppositeOrdersNeverDeadlock ( ) throws Exception {
		List<String> leases = IntStream.range(0, 6).mapToObj(i -> "tck/batch/overlap-" + i).toList();
		List<String> reversed = new ArrayList<>(leases);
		java.util.Collections.reverse(reversed);
		int rounds = 20;

		try ( ExecutorService executor = Executors.newFixedThreadPool(2) ) {
			CountDownLatch start = new CountDownLatch(1);
			Future<List<LeaseResponse>> forwards = executor.submit(() -> {
				start.await();
				List<LeaseResponse> last = null;
				for ( int i = 0; i < rounds; i++ ) {
					last = eventStorage().requestLeases(leases.stream().map(l -> request(l, "owner-forwards", 0)).toList());
				}
				return last;
			});
			Future<List<LeaseResponse>> backwards = executor.submit(() -> {
				start.await();
				List<LeaseResponse> last = null;
				for ( int i = 0; i < rounds; i++ ) {
					last = eventStorage().requestLeases(reversed.stream().map(l -> request(l, "owner-backwards", 0)).toList());
				}
				return last;
			});
			start.countDown();

			List<LeaseResponse> f = forwards.get(60, TimeUnit.SECONDS);
			List<LeaseResponse> b = backwards.get(60, TimeUnit.SECONDS);
			for ( int i = 0; i < leases.size(); i++ ) {
				LeaseResponse fromForwards = f.get(i);
				LeaseResponse fromBackwards = b.get(leases.size() - 1 - i);
				long leaders = List.of(fromForwards, fromBackwards).stream().filter(r -> r.status() != LeaseStatus.STANDBY).count();
				assertEquals(1, leaders, "exactly one owner leads " + leases.get(i));
				assertEquals(fromForwards.currentOwner(), fromBackwards.currentOwner());
			}
		}
	}

	/**
	 * The single-writer property for batches: N contenders race the same acquirable leases in one batch
	 * each, and every lease is won by exactly one of them.
	 */
	@ForEachBackend(requires = Capability.LEASE)
	public void testConcurrentBatchesElectExactlyOneLeaderPerLease ( ) throws Exception {
		int contenders = 8;
		List<String> leases = IntStream.range(0, 4).mapToObj(i -> "tck/batch/race-" + i).toList();
		CountDownLatch start = new CountDownLatch(1);

		try ( ExecutorService executor = Executors.newFixedThreadPool(contenders) ) {
			List<Future<List<LeaseResponse>>> futures = IntStream.range(0, contenders)
					.mapToObj(c -> executor.submit(() -> {
						start.await();
						return eventStorage().requestLeases(leases.stream().map(l -> request(l, "owner-" + c, 0)).toList());
					}))
					.toList();
			start.countDown();

			int[] leaders = new int[leases.size()];
			for ( Future<List<LeaseResponse>> future : futures ) {
				List<LeaseResponse> responses = future.get(60, TimeUnit.SECONDS);
				for ( int i = 0; i < leases.size(); i++ ) {
					if ( responses.get(i).status() == LeaseStatus.LEADER ) {
						leaders[i]++;
						assertEquals(1, responses.get(i).fencingToken());
					} else {
						assertEquals(LeaseStatus.STANDBY, responses.get(i).status());
					}
				}
			}
			for ( int i = 0; i < leases.size(); i++ ) {
				assertEquals(1, leaders[i], "exactly one contender may win " + leases.get(i));
			}
		}
	}

	@ForEachBackend(requires = Capability.LEASE)
	public void testABatchThrowsOnAClosedStorage ( ) {
		eventStorage().close();
		assertThrows(EventStorageClosedException.class, () -> eventStorage().requestLeases(List.of(request("tck/batch/one", "owner-a", 0))));
	}

}
