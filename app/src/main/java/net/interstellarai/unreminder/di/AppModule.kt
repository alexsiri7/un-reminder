package net.interstellarai.unreminder.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import androidx.work.WorkManager
import net.interstellarai.unreminder.data.db.AppDatabase
import net.interstellarai.unreminder.data.db.HabitDao
import net.interstellarai.unreminder.data.db.HabitLocationCrossRefDao
import net.interstellarai.unreminder.data.db.LocationDao
import net.interstellarai.unreminder.data.db.MIGRATION_1_2
import net.interstellarai.unreminder.data.db.MIGRATION_2_3
import net.interstellarai.unreminder.data.db.MIGRATION_3_4
import net.interstellarai.unreminder.data.db.MIGRATION_4_5
import net.interstellarai.unreminder.data.db.MIGRATION_5_6
import net.interstellarai.unreminder.data.db.MIGRATION_6_7
import net.interstellarai.unreminder.data.db.MIGRATION_7_8
import net.interstellarai.unreminder.data.db.MIGRATION_8_9
import net.interstellarai.unreminder.data.db.MIGRATION_9_10
import net.interstellarai.unreminder.data.db.MIGRATION_10_11
import net.interstellarai.unreminder.data.db.MIGRATION_11_12
import net.interstellarai.unreminder.data.db.MIGRATION_12_13
import net.interstellarai.unreminder.data.db.MIGRATION_13_14
import net.interstellarai.unreminder.data.db.MIGRATION_14_15
import net.interstellarai.unreminder.data.db.MIGRATION_15_16
import net.interstellarai.unreminder.data.db.MIGRATION_16_17
import net.interstellarai.unreminder.data.db.MIGRATION_17_18
import net.interstellarai.unreminder.data.db.MIGRATION_18_19
import net.interstellarai.unreminder.data.db.MIGRATION_19_20
import net.interstellarai.unreminder.data.db.HabitLevelDescriptionDao
import net.interstellarai.unreminder.data.db.HabitWindowCrossRefDao
import net.interstellarai.unreminder.data.db.PendingFeedbackDao
import net.interstellarai.unreminder.data.db.TriggerDao
import net.interstellarai.unreminder.data.db.VariationDao
import net.interstellarai.unreminder.data.db.WindowDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * The system clock in whatever zone the device is in at each reading. Clock.systemDefaultZone()
 * would fix the zone when a singleton is built, so "today" would stop following the user across
 * a time-zone change until the process restarts.
 */
private object DeviceZoneClock : Clock() {
    override fun getZone(): ZoneId = ZoneId.systemDefault()
    override fun withZone(zone: ZoneId): Clock = system(zone)
    override fun instant(): Instant = Instant.now()
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    fun provideClock(): Clock = DeviceZoneClock

    @Provides
    @Singleton
    fun provideDataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        context.dataStore

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AppDatabase {
        return Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            "unreminder.db"
        ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20).build()
    }

    @Provides
    fun provideHabitDao(db: AppDatabase): HabitDao = db.habitDao()

    @Provides
    fun provideWindowDao(db: AppDatabase): WindowDao = db.windowDao()

    @Provides
    fun provideTriggerDao(db: AppDatabase): TriggerDao = db.triggerDao()

    @Provides
    fun provideLocationDao(db: AppDatabase): LocationDao = db.locationDao()

    @Provides
    fun provideHabitLocationCrossRefDao(db: AppDatabase): HabitLocationCrossRefDao =
        db.habitLocationCrossRefDao()

    @Provides
    fun provideHabitWindowCrossRefDao(db: AppDatabase): HabitWindowCrossRefDao =
        db.habitWindowCrossRefDao()

    @Provides
    fun providePendingFeedbackDao(db: AppDatabase): PendingFeedbackDao = db.pendingFeedbackDao()

    @Provides
    fun provideVariationDao(db: AppDatabase): VariationDao = db.variationDao()

    @Provides
    fun provideHabitLevelDescriptionDao(db: AppDatabase): HabitLevelDescriptionDao =
        db.habitLevelDescriptionDao()

    @Provides
    @Singleton
    fun provideWorkManager(@ApplicationContext context: Context): WorkManager =
        WorkManager.getInstance(context)

    @Provides
    @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @DefaultDispatcher
    fun provideDefaultDispatcher(): CoroutineDispatcher = Dispatchers.Default

    @Provides
    @Singleton
    @ApplicationScope
    fun provideApplicationScope(@IoDispatcher io: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + io)
}
