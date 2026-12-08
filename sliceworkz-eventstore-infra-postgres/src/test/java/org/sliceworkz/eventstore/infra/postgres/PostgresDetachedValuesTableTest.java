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
package org.sliceworkz.eventstore.infra.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.sliceworkz.eventstore.infra.postgres.util.PostgresContainer;
import org.sliceworkz.eventstore.spi.EventStorage;
import org.sliceworkz.eventstore.spi.EventStorage.ShreddableValuePlacement;
import org.sliceworkz.eventstore.spi.EventStorageException;

/**
 * The table a storage set to detach writes its values to, against the schema modes. {@code ENSURE}
 * creates it whatever the setting; a storage set to detach refuses to start without it under
 * {@code VALIDATE} and {@code NONE}, naming the table, rather than failing at the first append holding
 * personal data; and a storage set to embed starts without it and erases without it, deleting nothing,
 * so an upgrade of a deployment that never runs {@code ENSURE} changes nothing until it switches.
 * The behaviour of the values themselves is the TCK's ({@code DetachedPersonalDataTest}).
 */
public class PostgresDetachedValuesTableTest {

	abstract static class Tests {

		final String image;

		Tests ( String image ) {
			this.image = image;
		}

		@Test
		public void testEnsureCreatesTheTableWhateverTheSetting ( ) throws Exception {
			DataSource dataSource = PostgresContainer.dataSource(image);
			try ( EventStorage storage = builder("dv_ensure_", dataSource).ensureDatabase().build() ) {
				assertEquals(ShreddableValuePlacement.EMBEDDED, storage.shreddableValuePlacement());
				assertTrue(tableExists(dataSource, "dv_ensure_detached_values"));
			} finally {
				PostgresContainer.closeDataSource(image);
			}
		}

		@Test
		public void testAStorageSetToDetachRefusesToStartWithoutTheTable ( ) throws Exception {
			DataSource dataSource = PostgresContainer.dataSource(image);
			try {
				builder("dv_missing_", dataSource).ensureDatabase().build().close();
				dropTable(dataSource, "dv_missing_detached_values");

				for ( DatabaseInitMode mode : new DatabaseInitMode[] { DatabaseInitMode.VALIDATE, DatabaseInitMode.NONE } ) {
					EventStorageException refused = assertThrows(EventStorageException.class, ( ) ->
							builder("dv_missing_", dataSource).databaseInitMode(mode)
									.shreddableValuePlacement(ShreddableValuePlacement.DETACHED).build());
					assertTrue(refused.getMessage().contains("dv_missing_detached_values"), mode + ": " + refused.getMessage());
				}

				// set to embed, it starts as it always did, and an erasure finds nothing to delete
				for ( DatabaseInitMode mode : new DatabaseInitMode[] { DatabaseInitMode.VALIDATE, DatabaseInitMode.NONE } ) {
					try ( EventStorage embedding = builder("dv_missing_", dataSource).databaseInitMode(mode).build() ) {
						assertEquals(0, embedding.eraseDetachedValues("customer", "alice-42", null), mode.name());
					}
				}
			} finally {
				PostgresContainer.closeDataSource(image);
			}
		}

		@Test
		public void testAClosedStorageSetToDetachRefusesToErase ( ) throws Exception {
			DataSource dataSource = PostgresContainer.dataSource(image);
			try {
				EventStorage detaching = builder("dv_closed_", dataSource).ensureDatabase()
						.shreddableValuePlacement(ShreddableValuePlacement.DETACHED).build();
				detaching.close();
				// the keys are already gone by the time this is asked; refusing says the erasure must be repeated
				assertThrows(EventStorageException.class, ( ) -> detaching.eraseDetachedValues("customer", "alice-42", null));

				EventStorage embedding = builder("dv_closed_", dataSource).ensureDatabase().build();
				embedding.close();
				assertEquals(0, embedding.eraseDetachedValues("customer", "alice-42", null));
			} finally {
				PostgresContainer.closeDataSource(image);
			}
		}

		private PostgresEventStorage.Builder builder ( String prefix, DataSource dataSource ) {
			return PostgresEventStorage.newBuilder().name("unit-test").prefix(prefix).dataSource(dataSource);
		}

		private static void dropTable ( DataSource dataSource, String table ) throws SQLException {
			try ( Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement() ) {
				statement.execute("DROP TABLE " + table);
			}
		}

		private static boolean tableExists ( DataSource dataSource, String table ) throws SQLException {
			try ( Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
					var rs = statement.executeQuery("SELECT to_regclass('" + table + "') IS NOT NULL") ) {
				return rs.next() && rs.getBoolean(1);
			}
		}
	}

	@Nested
	class OnPostgres16 extends Tests {

		OnPostgres16 ( ) { super(PostgresContainer.IMAGE_PG16); }

		@BeforeAll
		public static void setUpBeforeAll ( ) {
			PostgresContainer.start(PostgresContainer.IMAGE_PG16);
		}

		@AfterAll
		public static void tearDownAfterAll ( ) {
			PostgresContainer.stop(PostgresContainer.IMAGE_PG16);
			PostgresContainer.cleanup(PostgresContainer.IMAGE_PG16);
		}
	}

	@Nested
	class OnPostgres17 extends Tests {

		OnPostgres17 ( ) { super(PostgresContainer.IMAGE_PG17); }

		@BeforeAll
		public static void setUpBeforeAll ( ) {
			PostgresContainer.start(PostgresContainer.IMAGE_PG17);
		}

		@AfterAll
		public static void tearDownAfterAll ( ) {
			PostgresContainer.stop(PostgresContainer.IMAGE_PG17);
			PostgresContainer.cleanup(PostgresContainer.IMAGE_PG17);
		}
	}

	@Nested
	class OnPostgres18 extends Tests {

		OnPostgres18 ( ) { super(PostgresContainer.IMAGE_PG18); }

		@BeforeAll
		public static void setUpBeforeAll ( ) {
			PostgresContainer.start(PostgresContainer.IMAGE_PG18);
		}

		@AfterAll
		public static void tearDownAfterAll ( ) {
			PostgresContainer.stop(PostgresContainer.IMAGE_PG18);
			PostgresContainer.cleanup(PostgresContainer.IMAGE_PG18);
		}
	}

}
