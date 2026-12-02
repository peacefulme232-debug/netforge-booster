package com.netforge.booster.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface MatchSessionDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(session: MatchSessionEntity): Long

    @Update
    suspend fun update(session: MatchSessionEntity)

    @Query("UPDATE match_sessions SET aiReport = :aiReport WHERE id = :sessionId")
    suspend fun updateAiReport(sessionId: Long, aiReport: String)

    @Query("SELECT * FROM match_sessions ORDER BY startedAt DESC")
    fun observeAllSessions(): Flow<List<MatchSessionEntity>>

    @Query("SELECT * FROM match_sessions ORDER BY startedAt DESC LIMIT 1")
    suspend fun getLatestSession(): MatchSessionEntity?

    @Query(
        """
        DELETE FROM match_sessions
        WHERE id NOT IN (
            SELECT id FROM match_sessions ORDER BY startedAt DESC LIMIT :keepCount
        )
        """,
    )
    suspend fun pruneOldSessions(keepCount: Int = 50)
    @Query("DELETE FROM match_sessions WHERE id = :sessionId")
    suspend fun deleteById(sessionId: Long)

    @Query("DELETE FROM match_sessions")
    suspend fun deleteAll()
}
