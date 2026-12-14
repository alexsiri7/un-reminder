package net.interstellarai.unreminder.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Migration19To20Test {

    private fun createV19Database(): SupportSQLiteDatabase {
        val config = SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
            .name(null) // in-memory
            .callback(object : SupportSQLiteOpenHelper.Callback(19) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `triggers` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`window_id` INTEGER, " +
                        "`habit_id` INTEGER, " +
                        "`scheduled_at` INTEGER NOT NULL, " +
                        "`fired_at` INTEGER, " +
                        "`status` TEXT NOT NULL, " +
                        "`generated_prompt` TEXT, " +
                        "`action_url` TEXT, " +
                        "`style` TEXT, " +
                        "`sprite_tag` TEXT, " +
                        "`variation_id` INTEGER, " +
                        "`source` TEXT)"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()

        return FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
    }

    @Test
    fun `MIGRATION_19_20 keeps existing triggers and leaves their fire-time context null`() {
        val db = createV19Database()

        db.execSQL(
            "INSERT INTO triggers (habit_id, scheduled_at, fired_at, status, generated_prompt, variation_id) " +
            "VALUES (1, 0, 10, 'COMPLETED', 'sing', 7)"
        )

        MIGRATION_19_20.migrate(db)

        val cursor = db.query(
            "SELECT generated_prompt, variation_id, activity_mode, dedication_level, location_id, outcome_at FROM triggers"
        )
        cursor.moveToFirst()
        assertEquals(1, cursor.count)
        assertEquals("sing", cursor.getString(0))
        assertEquals(7L, cursor.getLong(1))
        (2..5).forEach { assertTrue("column $it is null", cursor.isNull(it)) }
        cursor.close()

        db.close()
    }

    @Test
    fun `MIGRATION_19_20 allows storing the fire-time context after migration`() {
        val db = createV19Database()
        MIGRATION_19_20.migrate(db)

        db.execSQL(
            "INSERT INTO triggers (habit_id, scheduled_at, status, activity_mode, dedication_level, location_id, outcome_at) " +
            "VALUES (1, 0, 'COMPLETED', 'WALKING', 3, 9, 1234)"
        )

        val cursor = db.query("SELECT activity_mode, dedication_level, location_id, outcome_at FROM triggers")
        cursor.moveToFirst()
        assertEquals("WALKING", cursor.getString(0))
        assertEquals(3, cursor.getInt(1))
        assertEquals(9L, cursor.getLong(2))
        assertEquals(1234L, cursor.getLong(3))
        cursor.close()

        db.close()
    }
}
