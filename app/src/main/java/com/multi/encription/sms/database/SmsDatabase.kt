package com.multi.encription.sms.database

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [SmsEntity::class, SmsPartEvent::class],
    version = 2,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class SmsDatabase : RoomDatabase() {
    
    abstract fun smsDao(): SmsDao
    
    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sms_history ADD COLUMN partCount INTEGER NOT NULL DEFAULT 1")
                db.execSQL("UPDATE sms_history SET apiKey = NULL")
                db.execSQL("CREATE TABLE IF NOT EXISTS sms_part_events (smsId INTEGER NOT NULL, partIndex INTEGER NOT NULL, kind TEXT NOT NULL, succeeded INTEGER NOT NULL, PRIMARY KEY(smsId, partIndex, kind), FOREIGN KEY(smsId) REFERENCES sms_history(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_sms_part_events_smsId ON sms_part_events(smsId)")
            }
        }

        @Volatile
        private var INSTANCE: SmsDatabase? = null
        
        fun getDatabase(context: Context): SmsDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    SmsDatabase::class.java,
                    "sms_database"
                )
                .addMigrations(MIGRATION_1_2)
                .build()
                INSTANCE = instance
                instance
            }
        }
    }
}

class Converters {
    @TypeConverter
    fun fromSmsStatus(status: SmsStatus): String {
        return status.name
    }
    
    @TypeConverter
    fun toSmsStatus(status: String): SmsStatus {
        return try {
            SmsStatus.valueOf(status)
        } catch (e: IllegalArgumentException) {
            SmsStatus.UNKNOWN
        }
    }
}
