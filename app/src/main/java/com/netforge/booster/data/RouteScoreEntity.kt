package com.netforge.booster.data

import androidx.room.Entity

@Entity(
    tableName = "route_scores",
    primaryKeys = ["endpoint", "networkKey", "hourBucket"],
)
data class RouteScoreEntity(
    val endpoint: String,
    val networkKey: String,
    val hourBucket: Int,
    val trustScore: Int = 100,
    val avgRttMs: Double,
    val avgJitterMs: Double,
    val lossPercent: Double,
    val lastTestedAt: Long,
)
