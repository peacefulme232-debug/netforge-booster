package com.netforge.booster.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "match_sessions")
data class MatchSessionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val startedAt: Long,
    val endedAt: Long,
    val durationSec: Int,
    val targetPackage: String,
    val powerMode: String,
    val activeEndpoint: String,
    val avgPingMs: Double,
    val maxPingMs: Double,
    val avgJitterMs: Double,
    val failoverCount: Int,
    val startTempC: Float,
    val peakTempC: Float,
    val timelineJson: String,
    val aiReport: String,
)
