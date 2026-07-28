package com.github.jaui.wgtun.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters

@Database(entities = [Profile::class], version = 1, exportSchema = true)
@TypeConverters(WgTunDatabase.Converters::class)
abstract class WgTunDatabase : RoomDatabase() {

    abstract fun profiles(): ProfileDao

    object Converters {
        @TypeConverter
        fun protoToString(proto: Profile.Proto): String = proto.name

        @TypeConverter
        fun stringToProto(value: String): Profile.Proto =
            runCatching { Profile.Proto.valueOf(value) }.getOrDefault(Profile.Proto.UDP)
    }

    companion object {
        @Volatile
        private var instance: WgTunDatabase? = null

        fun get(context: Context): WgTunDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                WgTunDatabase::class.java,
                "wgtun.db",
            ).build().also { instance = it }
        }
    }
}
