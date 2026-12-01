package com.netforge.booster.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface RouteScoreDao {

    @Upsert
    suspend fun upsert(routeScore: RouteScoreEntity)

    @Upsert
    suspend fun upsertAll(routeScores: List<RouteScoreEntity>)

    @Query(
        """
        SELECT * FROM route_scores
        WHERE networkKey = :networkKey AND hourBucket = :hourBucket
        ORDER BY (avgRttMs + (2.5 * avgJitterMs) + (120.0 * lossPercent) - (0.3 * trustScore)) ASC
        LIMIT :limit
        """,
    )
    suspend fun getTopRoutes(
        networkKey: String,
        hourBucket: Int,
        limit: Int = 5,
    ): List<RouteScoreEntity>

    @Query(
        """
        SELECT * FROM route_scores
        WHERE endpoint = :endpoint AND networkKey = :networkKey AND hourBucket = :hourBucket
        LIMIT 1
        """,
    )
    suspend fun getRoute(
        endpoint: String,
        networkKey: String,
        hourBucket: Int,
    ): RouteScoreEntity?

    @Query(
        """
        SELECT * FROM route_scores
        WHERE networkKey = :networkKey AND hourBucket = :hourBucket
        """,
    )
    suspend fun getRoutesForBucket(
        networkKey: String,
        hourBucket: Int,
    ): List<RouteScoreEntity>

    @Query(
        """
        UPDATE route_scores
        SET trustScore = MAX(0, MIN(100, trustScore + :delta)),
            lastTestedAt = :timestampMs
        WHERE endpoint = :endpoint AND networkKey = :networkKey AND hourBucket = :hourBucket
        """,
    )
    suspend fun adjustTrustScore(
        endpoint: String,
        networkKey: String,
        hourBucket: Int,
        delta: Int,
        timestampMs: Long = System.currentTimeMillis(),
    )
}
