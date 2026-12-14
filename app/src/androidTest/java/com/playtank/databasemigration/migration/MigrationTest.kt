package com.playtank.databasemigration.migration

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.playtank.databasemigration.data.AppDatabaseV2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val TEST_DB = "migration_test"

@RunWith(AndroidJUnit4::class)
class MigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabaseV2::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory()
    )

    @Test
    fun migration2To3_preservesUserFields_andDefaultsSyncMetadata() {
        helper.createDatabase(TEST_DB, 2).use { db ->
            db.execSQL("INSERT INTO users (id, name, email) VALUES (1, 'Alice', 'a@example.com')")
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, 3, true, MIGRATION_2_3)

        db.query("SELECT name, email, syncState, editVersion, lastSyncedAt FROM users WHERE id = 1").use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertEquals("Alice", c.getString(c.getColumnIndexOrThrow("name")))
            assertEquals("a@example.com", c.getString(c.getColumnIndexOrThrow("email")))
            assertEquals("PENDING", c.getString(c.getColumnIndexOrThrow("syncState")))
            assertEquals(0, c.getInt(c.getColumnIndexOrThrow("editVersion")))
            assertEquals(0L, c.getLong(c.getColumnIndexOrThrow("lastSyncedAt")))
        }
    }

    @Test
    fun migration3To4_renamesVersion_andGivesUnsyncedRowsAMutationId() {
        helper.createDatabase(TEST_DB, 3).use { db ->
            db.execSQL("INSERT INTO users (id, name, email, syncState, editVersion, lastSyncedAt) VALUES (1, 'Alice', 'a@example.com', 'PENDING', 2, 0)")
            db.execSQL("INSERT INTO users (id, name, email, syncState, editVersion, lastSyncedAt) VALUES (2, 'Bob', 'b@example.com', 'SYNCED', 1, 500)")
            db.execSQL("INSERT INTO users (id, name, email, syncState, editVersion, lastSyncedAt) VALUES (3, 'Carol', 'c@example.com', 'IN_FLIGHT', 0, 0)")
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, 4, true, MIGRATION_3_4)

        db.query("SELECT id, syncState, localVersion, clientMutationId FROM users ORDER BY id").use { c ->
            c.moveToNext()
            assertEquals("PENDING", c.getString(1))
            assertEquals(2, c.getInt(2)) // editVersion carried over
            assertEquals(32, c.getString(3).length)

            c.moveToNext()
            assertEquals("SYNCED", c.getString(1))
            assertTrue(c.isNull(3)) // synced rows need no key

            c.moveToNext()
            assertEquals("PENDING", c.getString(1)) // legacy state normalized
            assertFalse(c.isNull(3))
        }
    }
}
