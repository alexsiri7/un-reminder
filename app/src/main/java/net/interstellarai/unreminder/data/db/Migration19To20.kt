package net.interstellarai.unreminder.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

val MIGRATION_19_20 = object : Migration(19, 20) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `triggers` ADD COLUMN `activity_mode` TEXT")
        db.execSQL("ALTER TABLE `triggers` ADD COLUMN `dedication_level` INTEGER")
        db.execSQL("ALTER TABLE `triggers` ADD COLUMN `location_id` INTEGER")
        db.execSQL("ALTER TABLE `triggers` ADD COLUMN `outcome_at` INTEGER")
    }
}
