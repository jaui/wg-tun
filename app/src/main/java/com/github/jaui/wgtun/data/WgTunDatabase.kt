package com.github.jaui.wgtun.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters

/**
 * The app's only database: profiles, and nothing else.
 *
 * `exportSchema = true` writes `app/schemas/…/<version>.json`, which is committed. Later
 * migrations are then written against a recorded previous version rather than reconstructed
 * from memory — the difference between a migration that is reviewed and one that is guessed.
 *
 * There is no `fallbackToDestructiveMigration`: a profile holds the WireGuard config and the
 * wstunnel path prefix, which may exist nowhere else. Wiping them on a schema change would be
 * silent data loss, so a missing migration must fail loudly instead.
 */
@Database(entities = [Profile::class], version = 1, exportSchema = true)
@TypeConverters(WgTunDatabase.Converters::class)
abstract class WgTunDatabase : RoomDatabase() {

    abstract fun profiles(): ProfileDao

    object Converters {
        @TypeConverter
        fun protoToString(proto: Profile.Proto): String = proto.name

        /**
         * Falls back to UDP rather than throwing.
         *
         * A value that no longer maps to an enum constant means the row was written by a newer
         * build. Refusing to read it would make the whole profile unreachable; UDP is what
         * WireGuard needs anyway, so it is the safe reading.
         */
        @TypeConverter
        fun stringToProto(value: String): Profile.Proto =
            runCatching { Profile.Proto.valueOf(value) }.getOrDefault(Profile.Proto.UDP)
    }

    companion object {
        @Volatile
        private var instance: WgTunDatabase? = null

        /**
         * Room instances are expensive and must not be duplicated — two would keep separate
         * caches over one file. Double-checked locking because the service and the UI can both
         * ask for it first.
         */
        fun get(context: Context): WgTunDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                // The application context, so a finished Activity is not held alive by the
                // process-lifetime singleton.
                context.applicationContext,
                WgTunDatabase::class.java,
                "wgtun.db",
            ).build().also { instance = it }
        }
    }
}
