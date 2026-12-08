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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.sliceworkz.eventstore.infra.inmem.DetachedValueStore;
import org.sliceworkz.eventstore.serialization.json.DetachedValue;
import org.sliceworkz.eventstore.shredding.DataSubject;
import org.sliceworkz.eventstore.shredding.KeyId;
import org.sliceworkz.eventstore.spi.EventStorageException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The values a file-backed storage holds beside its events, one file each, in a directory of their own.
 * <p>
 * Each file is written whole or not at all, like an event file, and before the event file it belongs to:
 * a process stopped in between leaves a value no event refers to, which {@link #removeUnreferenced}
 * deletes at the next start, and never an event whose value is missing. An erasure deletes the files, so
 * nothing of the subject is left in the directory. Every value is also held in memory, so a read never
 * touches the disk.
 */
final class FileDetachedValueStore implements DetachedValueStore {

	/** The name a value file gets from its reference; a reference is a UUID, so nothing else is allowed. */
	private static final Pattern REF = Pattern.compile("[0-9a-fA-F-]{1,64}");

	private static final JsonMapper MAPPER = JsonMapper.builder().build();

	private final Path dir;
	private final Map<String, DetachedValue> values = new HashMap<>();

	FileDetachedValueStore ( Path dir ) {
		this.dir = dir;
		try {
			Files.createDirectories(dir);
			InMemoryFsEventStorageImpl.removeWritesInProgress(dir);
			try ( Stream<Path> paths = Files.list(dir) ) {
				for ( Path file : paths.filter(p -> p.toString().endsWith(".json")).toList() ) {
					DetachedValue value = read(file);
					values.put(value.ref(), value);
				}
			}
		} catch ( IOException e ) {
			throw new EventStorageException("failed to load detached values from " + dir, e);
		}
	}

	/**
	 * Deletes what a process stopped between writing a value and writing its event left behind: a value
	 * no stored event refers to. Called once the events are loaded, before the storage is built.
	 *
	 * @param referenced the references of every stored event
	 * @return how many values were deleted
	 */
	long removeUnreferenced ( Set<String> referenced ) {
		List<String> unreferenced = values.keySet().stream().filter(ref -> !referenced.contains(ref)).toList();
		for ( String ref : unreferenced ) {
			delete(ref);
		}
		return unreferenced.size();
	}

	@Override
	public void store ( List<DetachedValue> toStore ) {
		for ( DetachedValue value : toStore ) {
			try {
				InMemoryFsEventStorageImpl.writeAtomically(fileOf(value.ref()), write(value));
			} catch ( IOException e ) {
				throw new EventStorageException("failed to persist a detached value to " + dir, e);
			}
			values.put(value.ref(), value);
		}
	}

	@Override
	public Map<String, DetachedValue> find ( Set<String> refs ) {
		Map<String, DetachedValue> found = new HashMap<>();
		for ( String ref : refs ) {
			DetachedValue value = values.get(ref);
			if ( value != null ) {
				found.put(ref, value);
			}
		}
		return found;
	}

	@Override
	public long erase ( String subjectType, String subjectId, String category ) {
		List<String> refs = values.values().stream()
				.filter(value -> value.belongsTo(subjectType, subjectId, category))
				.map(DetachedValue::ref)
				.toList();
		for ( String ref : refs ) {
			delete(ref);
		}
		return refs.size();
	}

	/** How many values are held; for tests. */
	@Override
	public java.util.Collection<DetachedValue> values ( ) {
		return List.copyOf(values.values());
	}

	int size ( ) {
		return values.size();
	}

	private void delete ( String ref ) {
		try {
			Files.deleteIfExists(fileOf(ref));
		} catch ( IOException e ) {
			throw new EventStorageException("failed to delete detached value " + ref + " from " + dir, e);
		}
		values.remove(ref);
	}

	private Path fileOf ( String ref ) {
		if ( !REF.matcher(ref).matches() ) {
			throw new EventStorageException("a detached value's reference is not a UUID: " + ref);
		}
		return dir.resolve(ref + ".json");
	}

	private static String write ( DetachedValue value ) {
		ObjectNode node = MAPPER.createObjectNode();
		node.put("ref", value.ref());
		node.put("key", value.key().value());
		node.put("subjectType", value.subject().type());
		node.put("subjectId", value.subject().id());
		node.put("category", value.subject().category());
		node.put("iv", value.iv());
		node.put("ct", value.ciphertext());
		return MAPPER.writeValueAsString(node);
	}

	private static DetachedValue read ( Path file ) {
		try {
			JsonNode node = MAPPER.readTree(Files.readString(file));
			return new DetachedValue(
					node.get("ref").asString(),
					KeyId.of(node.get("key").asString()),
					new DataSubject(node.get("subjectType").asString(), node.get("subjectId").asString(), node.get("category").asString()),
					node.get("iv").asString(),
					node.get("ct").asString());
		} catch ( IOException e ) {
			throw new EventStorageException("failed to read detached value file " + file, e);
		} catch ( RuntimeException e ) {
			throw new EventStorageException("unreadable detached value file " + file
					+ ": it was not written whole, or was changed outside this storage; restore it from a copy, or remove it if losing the value it held is acceptable", e);
		}
	}

}
