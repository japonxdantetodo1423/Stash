package com.stash.core.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v81 -> v82 adds `artist_images.image_path`, the artist photo's durable
 * local copy. The rows a library already resolved keep working untouched:
 * the column starts NULL and the photo-file backfill fills it in as it
 * downloads, so an updated app degrades exactly to today's behavior until
 * its first online pass lands.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MigrationV81V82Test {

    private val dbName = "migration-v81v82-test"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        StashDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun `81 to 82 adds image_path and keeps the resolved rows`() {
        helper.createDatabase(dbName, 81).use { db ->
            db.execSQL(
                "INSERT INTO artist_images (artist_name, image_url, attempted_at) VALUES " +
                    "('Aarne', 'https://photo/aarne.jpg', 123)",
            )
            db.execSQL(
                "INSERT INTO artist_images (artist_name, image_url, attempted_at) VALUES " +
                    "('Mystery Band', NULL, 456)",
            )
        }

        helper.runMigrationsAndValidate(dbName, 82, true, StashDatabase.MIGRATION_81_82).use { db ->
            db.query(
                "SELECT artist_name, image_url, attempted_at, image_path FROM artist_images " +
                    "ORDER BY artist_name",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Aarne", cursor.getString(0))
                assertEquals("https://photo/aarne.jpg", cursor.getString(1))
                assertEquals(123L, cursor.getLong(2))
                assertNull("the column starts empty: the file backfill fills it in", cursor.getString(3))

                assertTrue(cursor.moveToNext())
                assertEquals("Mystery Band", cursor.getString(0))
                assertNull(cursor.getString(1))
                assertNull(cursor.getString(3))
            }
        }
    }
}
