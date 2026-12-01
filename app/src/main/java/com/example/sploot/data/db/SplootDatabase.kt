package com.example.sploot.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Sploot Room database. Holds derived session data (features, stages,
 * denormalized IBIs, reference hypnograms), daily recovery baselines and the
 * Garmin overnight SpO2 curves. Raw high-rate samples stay in the binary
 * session files written by `RawRecorder`; only IBI intervals are mirrored
 * here for querying.
 */
@Database(
    entities = [
        SessionEntity::class,
        EpochFeatureEntity::class,
        StageEntity::class,
        RawIntervalEntity::class,
        ComparisonEntity::class,
        DailyBaselineEntity::class,
        Spo2NightEntity::class,
    ],
    version = 2,
    exportSchema = false,
)
@TypeConverters(Converters::class)
abstract class SplootDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun epochFeatureDao(): EpochFeatureDao
    abstract fun stageDao(): StageDao
    abstract fun rawIntervalDao(): RawIntervalDao
    abstract fun comparisonDao(): ComparisonDao
    abstract fun dailyBaselineDao(): DailyBaselineDao
    abstract fun spo2NightDao(): Spo2NightDao

    companion object {
        private const val NAME = "sploot.db"

        /**
         * v1 → v2: adds the `spo2_nights` table (Garmin overnight pulse-ox
         * curves pulled from the TailBridge). Purely additive — every
         * existing table is left untouched, so no fallback-to-destructive is
         * needed and all recorded nights survive the upgrade.
         */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `spo2_nights` (" +
                        "`date` TEXT NOT NULL, " +
                        "`startEpochMs` INTEGER NOT NULL, " +
                        "`endEpochMs` INTEGER NOT NULL, " +
                        "`sleepStartEpochMs` INTEGER, " +
                        "`sleepEndEpochMs` INTEGER, " +
                        "`epochS` INTEGER NOT NULL, " +
                        "`avg` REAL NOT NULL, " +
                        "`lowest` INTEGER NOT NULL, " +
                        "`highest` INTEGER NOT NULL, " +
                        "`hrAvg` REAL, " +
                        "`samplesJson` TEXT NOT NULL, " +
                        "`fetchedAtEpochMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`date`))",
                )
            }
        }

        @Volatile private var instance: SplootDatabase? = null

        fun get(context: Context): SplootDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    SplootDatabase::class.java,
                    NAME,
                ).addMigrations(MIGRATION_1_2).build().also { instance = it }
            }
    }
}
