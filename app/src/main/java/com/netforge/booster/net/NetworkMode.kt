package com.netforge.booster.net

import java.util.Locale

enum class NetworkMode(
    val displayName: String,
    val shortLabel: String,
    val subtitle: String,
) {
    ZERO_DETOUR_FIREWALL(
        displayName = "ZERO-DETOUR FIREWALL",
        shortLabel = "ZERO-DETOUR",
        subtitle = "Local Anti-Bufferbloat • 100% Direct Carrier Route",
    ),
    CUSTOM_TUNNEL_WARP(
        displayName = "CUSTOM TUNNEL / WARP",
        shortLabel = "WARP / TUNNEL",
        subtitle = "WireGuard .conf or Cloudflare WARP + Detour Guard",
    ),
}

data class DetourGuardResult(
    val blocked: Boolean,
    val directRttMs: Double,
    val warpRttMs: Double,
    val deltaMs: Double,
    val warningMessage: String,
)

/**
 * Pure JVM-testable Auto-Detour Guard.
 * Benchmarks Direct Carrier RTT vs. Best Scanned WARP Endpoint RTT and blocks
 * overseas WARP detours (e.g. MTN Nigeria -> Amsterdam AMS) unless the user
 * explicitly overrides or imports a custom local WireGuard .conf.
 */
object DetourGuard {
    const val MAX_WARP_OVERHEAD_MS = 15.0
    const val MAX_ABSOLUTE_WARP_RTT_MS = 85.0

    fun evaluate(
        directRttMs: Double,
        warpRttMs: Double,
        isCustomConf: Boolean = false,
    ): DetourGuardResult {
        if (isCustomConf) {
            return DetourGuardResult(
                blocked = false,
                directRttMs = directRttMs,
                warpRttMs = warpRttMs,
                deltaMs = (warpRttMs - directRttMs),
                warningMessage = "",
            )
        }

        val validDirect = directRttMs > 0.0 && directRttMs < EndpointScanner.UNREACHABLE_RTT_MS
        val validWarp = warpRttMs > 0.0 && warpRttMs < EndpointScanner.UNREACHABLE_RTT_MS
        val delta = if (validDirect && validWarp) {
            (warpRttMs - directRttMs).coerceAtLeast(0.0)
        } else {
            0.0
        }

        val exceedsRelative = validDirect && validWarp && warpRttMs > (directRttMs + MAX_WARP_OVERHEAD_MS)
        val exceedsAbsolute = validWarp && warpRttMs > MAX_ABSOLUTE_WARP_RTT_MS

        if (exceedsRelative || exceedsAbsolute) {
            val deltaDisplay = if (delta >= 1.0) {
                "+${delta.toInt()}ms"
            } else {
                String.format(Locale.US, "%.0fms", warpRttMs)
            }
            return DetourGuardResult(
                blocked = true,
                directRttMs = directRttMs,
                warpRttMs = warpRttMs,
                deltaMs = delta,
                warningMessage = "Carrier routes WARP overseas ($deltaDisplay detour). Use Zero-Detour Firewall or import a local WireGuard .conf.",
            )
        }

        return DetourGuardResult(
            blocked = false,
            directRttMs = directRttMs,
            warpRttMs = warpRttMs,
            deltaMs = delta,
            warningMessage = "",
        )
    }
}
