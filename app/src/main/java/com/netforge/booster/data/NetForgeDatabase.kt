package com.netforge.booster.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [RouteScoreEntity::class, MatchSessionEntity::class],
    version = 2,
    exportSchema = false,
)
abstract class NetForgeDatabase : RoomDatabase() {

    abstract fun routeScoreDao(): RouteScoreDao
    abstract fun matchSessionDao(): MatchSessionDao

    companion object {
        private const val DB_NAME = "netforge_route_memory.db"

        @Volatile
        private var instance: NetForgeDatabase? = null

        fun getInstance(context: Context): NetForgeDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    NetForgeDatabase::class.java,
                    DB_NAME,
                )
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
        }
    }
}
