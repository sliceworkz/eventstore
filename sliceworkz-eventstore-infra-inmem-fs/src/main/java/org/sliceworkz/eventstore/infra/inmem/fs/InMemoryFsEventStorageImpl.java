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
package org.sliceworkz.eventstore.infra.inmem.fs;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.sliceworkz.eventstore.events.Bookmark;
import org.sliceworkz.eventstore.events.EventId;
import org.sliceworkz.eventstore.events.EventReference;
import org.sliceworkz.eventstore.events.Lease;
import org.sliceworkz.eventstore.events.Tags;
import org.sliceworkz.eventstore.infra.inmem.InMemoryEventStorage;
import org.sliceworkz.eventstore.query.EventFilter;
import org.sliceworkz.eventstore.query.EventQuery.Direction;
import org.sliceworkz.eventstore.query.Limit;
import org.sliceworkz.eventstore.serialization.json.JsonBookmark;
import org.sliceworkz.eventstore.serialization.json.JsonBookmarkCodec;
import org.sliceworkz.eventstore.serialization.json.JsonEventCodec;
import org.sliceworkz.eventstore.serialization.json.DetachedPayloads;
import org.sliceworkz.eventstore.observability.EventStoreObserver;
import org.sliceworkz.eventstore.observability.HealthCheck;
import org.sliceworkz.eventstore.observability.HealthStatus;
import org.sliceworkz.eventstore.observability.StorageHealth;
import org.sliceworkz.eventstore.shredding.ShreddingCodec;
import org.sliceworkz.eventstore.spi.EventStorage;
import org.sliceworkz.eventstore.spi.EventStorageException;
import org.sliceworkz.eventstore.spi.EventToImport;
import org.sliceworkz.eventstore.stream.AppendCriteria;
import org.sliceworkz.eventstore.stream.EventStreamId;

/**
 * In-memory event storage with filesystem persistence.
 * <p>
 * Wraps an {@link InMemoryEventStorage} delegate, persisting events and bookmarks to disk
 * as JSON files on every write. On startup, previously persisted files are loaded back into memory.
 * Values held beside the events ({@link ShreddableValuePlacement#DETACHED}) go to a file each, written
 * before the event file they belong to and deleted when their subject is erased; see
 * {@link FileDetachedValueStore}.
 */
class InMemoryFsEventStorageImpl implements EventStorage {

	/** Renders an event's timestamp for its file name, at UTC: the name is for a human listing the directory and is never parsed back. */
	private static final DateTimeFormatter TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss-SSSS").withZone(ZoneOffset.UTC);

	private final EventStorage delegate;
	private final Path eventsDir;
	private final Path bookmarksDir;
	private final JsonEventCodec eventCodec;
	private final JsonBookmarkCodec bookmarkCodec;
	private final FileDetachedValueStore detachedValues;

	InMemoryFsEventStorageImpl ( Path baseDirectory, String name, Limit limit, ShreddingCodec shreddingCodec, EventStoreObserver observer, ShreddableValuePlacement shreddableValuePlacement ) {
		this.eventsDir = baseDirectory.resolve("events");
		this.bookmarksDir = baseDirectory.resolve("bookmarks");
		this.eventCodec = new JsonEventCodec();
		this.bookmarkCodec = new JsonBookmarkCodec();

		createDirectories();

		List<StoredEvent> initialEvents = loadEvents();
		Map<String, Bookmark> initialBookmarks = loadBookmarks();

		// Values are held whatever the placement: a directory written while detaching is read with its
		// values when opened set to embed. One no event refers to was written by a process stopped before
		// its event file; it was never acknowledged, so it goes, as a write in progress does.
		this.detachedValues = new FileDetachedValueStore(baseDirectory.resolve(DETACHED_VALUES_DIRECTORY));
		this.detachedValues.removeUnreferenced(DetachedPayloads.refsIn(initialEvents));

		InMemoryEventStorage.Builder builder = InMemoryEventStorage.newBuilder()
				.name(name)
				.initialEvents(initialEvents)
				.initialBookmarks(initialBookmarks)
				.shreddableValuePlacement(shreddableValuePlacement)
				.detachedValueStore(detachedValues)
				// each event file is written under the delegate's monitor as the event is stored, its
				// values already on disk, and in the form it is stored in
				.onEventsStored(stored -> stored.forEach(this::persistEvent))
				// the delegate reports the lifecycle, under this storage's name, and answers observer()
				.observer(observer);
		if ( limit != null && limit.isSet() ) {
			builder.resultLimit(limit.value().intValue());
		}
		if ( shreddingCodec != null ) {
			// carried by the delegate, and answered from there: a store built on this storage through the
			// factory finds the codec the builder was given, as one from buildStore() does
			builder.shredding(shreddingCodec);
		}
		this.delegate = builder.build();
	}

	private void createDirectories ( ) {
		try {
			Files.createDirectories(eventsDir);
			Files.createDirectories(bookmarksDir);
		} catch ( IOException e ) {
			throw new IllegalStateException("failed to create storage directories at " + eventsDir.getParent(), e);
		}
	}

	// --- delegation ---

	@Override
	public String name ( ) {
		return delegate.name();
	}

	@Override
	public Optional<ShreddingCodec> shreddingCodec ( ) {
		return delegate.shreddingCodec();
	}

	@Override
	public EventStoreObserver observer ( ) {
		return delegate.observer();
	}

	/**
	 * The in-memory delegate's health, plus {@link InMemoryFsEventStorage#HEALTH_DIRECTORIES}: every append and bookmark is written to
	 * a file as it happens, so a directory that is gone or no longer writable fails each of them. Only
	 * checked while open — a closed storage writes nothing.
	 */
	@Override
	public StorageHealth health ( Duration timeout ) {
		StorageHealth delegated = delegate.health(timeout);
		if ( delegated.status() == HealthStatus.DOWN ) {
			return delegated;
		}
		List<HealthCheck> checks = new ArrayList<>(delegated.checks());
		checks.add(directoriesCheck());
		return new StorageHealth(delegated.storage(), checks);
	}

	private HealthCheck directoriesCheck ( ) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("events", eventsDir.toAbsolutePath().toString());
		details.put("bookmarks", bookmarksDir.toAbsolutePath().toString());
		List<Path> unwritable = Stream.of(eventsDir, bookmarksDir)
			.filter(dir -> !Files.isDirectory(dir) || !Files.isWritable(dir))
			.toList();
		return unwritable.isEmpty()
			? HealthCheck.up(InMemoryFsEventStorage.HEALTH_DIRECTORIES, details)
			: HealthCheck.of(InMemoryFsEventStorage.HEALTH_DIRECTORIES, HealthStatus.DOWN,
				"not a writable directory: %s; every append or bookmark written there fails".formatted(unwritable), details);
	}

	@Override
	public List<StoredEvent> query ( EventFilter filter, EventStreamId stream, EventReference after, EventReference notAfter, Limit limit, Direction direction ) {
		return delegate.query(filter, stream, after, notAfter, limit, direction);
	}

	@Override
	public List<StoredEvent> append ( AppendCriteria appendCriteria, EventStreamId stream, List<EventToStore> events ) {
		// persisted by the delegate as it stores them (onEventsStored)
		return delegate.append(appendCriteria, stream, events);
	}

	@Override
	public List<StoredEvent> importEvents ( List<EventToImport> events, ImportMode mode ) {
		// persisted by the delegate as it stores them (onEventsStored), like an append
		return delegate.importEvents(events, mode);
	}

	@Override
	public ShreddableValuePlacement shreddableValuePlacement ( ) {
		return delegate.shreddableValuePlacement();
	}

	@Override
	public java.util.Optional<org.sliceworkz.eventstore.shredding.DetachedValueAudit> detachedValueAudit ( ) {
		return delegate.detachedValueAudit();
	}

	@Override
	public long eraseDetachedValues ( String subjectType, String subjectId, String category ) {
		// deletes the files, under the delegate's monitor
		return delegate.eraseDetachedValues(subjectType, subjectId, category);
	}

	@Override
	public Optional<StoredEvent> getEventById ( EventId eventId ) {
		return delegate.getEventById(eventId);
	}

	@Override
	public Optional<EventReference> head ( EventStreamId stream ) {
		return delegate.head(stream);
	}

	@Override
	public void subscribe ( EventStoreListener listener ) {
		delegate.subscribe(listener);
	}

	@Override
	public void unsubscribe ( EventStoreListener listener ) {
		delegate.unsubscribe(listener);
	}

	@Override
	public Optional<EventReference> getBookmark ( String reader ) {
		return delegate.getBookmark(reader);
	}

	@Override
	public List<Bookmark> getBookmarks ( ) {
		return delegate.getBookmarks();
	}

	@Override
	public void bookmark ( String reader, EventReference eventReference, Tags tags ) {
		bookmark(reader, eventReference, null, tags);
	}

	@Override
	public Optional<Bookmark> findBookmark ( String reader ) {
		return delegate.findBookmark(reader);
	}

	@Override
	public void bookmark ( String reader, EventReference eventReference, EventReference readUpTo, Tags tags ) {
		delegate.bookmark(reader, eventReference, readUpTo, tags);
		persistBookmarkOf(reader);
	}

	@Override
	public void bookmarkReadPosition ( String reader, EventReference readUpTo, Tags tags ) {
		delegate.bookmarkReadPosition(reader, readUpTo, tags);
		persistBookmarkOf(reader);
	}

	/**
	 * Persists the reader's bookmark as the delegate now holds it: after a placement, the snapshot there
	 * carries the canonical metadata (effective tags, updatedAt assigned by the delegate) and, for a read
	 * position placed alone, the handled reference the delegate kept.
	 */
	private void persistBookmarkOf ( String reader ) {
		Bookmark snapshot = delegate.findBookmark(reader)
				.orElseThrow(() -> new EventStorageException("bookmark snapshot missing for reader " + reader));
		persistBookmark(snapshot);
	}

	@Override
	public void removeBookmark ( String reader ) {
		delegate.removeBookmark(reader);
		deleteBookmark(reader);
	}

	// Leases are deliberately NOT persisted: a lease held by a process that no longer runs must
	// expire, not be resurrected on reload. Forwarded explicitly all the same — inheriting the SPI
	// defaults would make this storage claim "unsupported" while its delegate supports them.

	@Override
	public LeaseResponse requestLease ( LeaseRequest request ) {
		return delegate.requestLease(request);
	}

	@Override
	public List<LeaseResponse> requestLeases ( List<LeaseRequest> requests ) {
		return delegate.requestLeases(requests);
	}

	@Override
	public void releaseLease ( String leaseName, String owner ) {
		delegate.releaseLease(leaseName, owner);
	}

	@Override
	public List<Lease> getLeases ( ) {
		return delegate.getLeases();
	}

	/**
	 * Closes this storage by closing its in-memory delegate.
	 * <p>
	 * Nothing is buffered on this side: every event and bookmark is written to its own file as it is
	 * appended (see {@link #writeAtomically}), so there is nothing to flush and no handle to release. Closing only stops further operations, per the contract on {@link EventStorage#close()}.
	 */
	@Override
	public void close ( ) {
		delegate.close();
	}

	// --- persistence: writing ---

	private void persistEvent ( StoredEvent event ) {
		try {
			String fileName = "%010d-%06d-%d-%s.json".formatted(event.reference().tx(), event.reference().position(), event.reference().index(), TIMESTAMP_FORMAT.format(event.timestamp()));
			Path filePath = eventsDir.resolve(fileName);
			writeAtomically(filePath, eventCodec.write(event));
		} catch ( IOException e ) {
			throw new EventStorageException("failed to persist event to " + eventsDir, e);
		}
	}

	private void persistBookmark ( Bookmark bookmark ) {
		try {
			String fileName = sanitizeFileName(bookmark.reader()) + ".json";
			Path filePath = bookmarksDir.resolve(fileName);
			writeAtomically(filePath, bookmarkCodec.write(bookmark.reader(), bookmark.reference(), bookmark.readUpTo(), bookmark.tags(), bookmark.updatedAt()));
		} catch ( IOException e ) {
			throw new EventStorageException("failed to persist bookmark for reader " + bookmark.reader(), e);
		}
	}

	/**
	 * Writes a file whole or not at all: the content goes to a {@value #IN_PROGRESS_SUFFIX} file beside the
	 * target and is renamed onto it once written. A process stopped mid-write leaves that file behind, which
	 * the next start removes, never a truncated {@code .json} the next start cannot read. The alternative --
	 * writing the target in place -- loses because the file exists, empty, from the moment it is opened:
	 * a stop between opening and writing left a file that failed every later start. Nothing is forced to
	 * disk: this guards against a process that is stopped, not against a machine that loses power, which a
	 * store for local development does not promise to survive.
	 */
	static void writeAtomically ( Path target, String content ) throws IOException {
		Path inProgress = target.resolveSibling(target.getFileName() + IN_PROGRESS_SUFFIX);
		Files.writeString(inProgress, content);
		try {
			Files.move(inProgress, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} catch ( AtomicMoveNotSupportedException e ) {
			Files.move(inProgress, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	/** The directory, beside {@code events} and {@code bookmarks}, holding one file per detached value. */
	static final String DETACHED_VALUES_DIRECTORY = "detached-values";

	/** The suffix of a file still being written; never loaded, and removed on the next start. */
	static final String IN_PROGRESS_SUFFIX = ".tmp";

	/** Removes what a process stopped mid-write left behind: a write that never completed was never acknowledged. */
	static void removeWritesInProgress ( Path dir ) throws IOException {
		try ( Stream<Path> paths = Files.list(dir) ) {
			for ( Path leftOver : paths.filter(p -> p.toString().endsWith(IN_PROGRESS_SUFFIX)).toList() ) {
				Files.deleteIfExists(leftOver);
			}
		}
	}

	private void deleteBookmark ( String reader ) {
		try {
			String fileName = sanitizeFileName(reader) + ".json";
			Path filePath = bookmarksDir.resolve(fileName);
			Files.deleteIfExists(filePath);
		} catch ( IOException e ) {
			throw new EventStorageException("failed to delete bookmark for reader " + reader, e);
		}
	}

	// --- persistence: loading ---

	private List<StoredEvent> loadEvents ( ) {
		List<StoredEvent> events = new ArrayList<>();
		try {
			if ( !Files.exists(eventsDir) ) {
				return events;
			}
			removeWritesInProgress(eventsDir);
			try ( Stream<Path> paths = Files.list(eventsDir) ) {
				List<Path> jsonFiles = paths
						.filter(p -> p.toString().endsWith(".json"))
						.toList();
				for ( Path file : jsonFiles ) {
					events.add(readEvent(file));
				}
			}
		} catch ( IOException e ) {
			throw new EventStorageException("failed to load events from " + eventsDir, e);
		}

		events.sort(Comparator
				.<StoredEvent, Long>comparing(e -> e.reference().tx())
				.thenComparing(e -> e.reference().position())
				.thenComparing(e -> e.reference().index()));

		return events;
	}

	private StoredEvent readEvent ( Path file ) {
		try {
			return eventCodec.read(Files.readString(file));
		} catch ( IOException e ) {
			throw new EventStorageException("failed to read event file " + file, e);
		} catch ( RuntimeException e ) {
			throw new EventStorageException(unreadable("event", file), e);
		}
	}

	private Map<String, Bookmark> loadBookmarks ( ) {
		Map<String, Bookmark> bookmarks = new HashMap<>();
		try {
			if ( !Files.exists(bookmarksDir) ) {
				return bookmarks;
			}
			removeWritesInProgress(bookmarksDir);
			try ( Stream<Path> paths = Files.list(bookmarksDir) ) {
				List<Path> jsonFiles = paths
						.filter(p -> p.toString().endsWith(".json"))
						.toList();
				for ( Path file : jsonFiles ) {
					readBookmark(file, bookmarks);
				}
			}
		} catch ( IOException e ) {
			throw new EventStorageException("failed to load bookmarks from " + bookmarksDir, e);
		}
		return bookmarks;
	}

	private void readBookmark ( Path file, Map<String, Bookmark> bookmarks ) {
		try {
			JsonBookmark parsed = bookmarkCodec.read(Files.readString(file));
			bookmarks.put(parsed.reader(), new Bookmark(parsed.reader(), parsed.reference(), parsed.readUpTo(), parsed.tags(), parsed.updatedAt()));
		} catch ( IOException e ) {
			throw new EventStorageException("failed to read bookmark file " + file, e);
		} catch ( RuntimeException e ) {
			throw new EventStorageException(unreadable("bookmark", file), e);
		}
	}

	// --- helpers ---

	/**
	 * Names the file that cannot be read and what can be done about it, where the codec's own failure
	 * names neither: a file this storage wrote whole is never unreadable, so it is one written by a
	 * version that wrote in place, or changed by hand.
	 */
	private static String unreadable ( String kind, Path file ) {
		long size;
		try {
			size = Files.size(file);
		} catch ( IOException e ) {
			size = -1;
		}
		return "unreadable " + kind + " file " + file + (size == 0 ? " (empty)" : "")
				+ ": it was not written whole, or was changed outside this storage; restore it from a copy, or remove it if losing what it held is acceptable";
	}

	private static String sanitizeFileName ( String name ) {
		return name.replaceAll("[^a-zA-Z0-9._-]", "_");
	}

}
