package com.netforge.booster.turbo

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

enum class PrivilegedBackend(
    val displayName: String,
    val badgeLabel: String,
) {
    BUILT_IN_ADB("NetForge Turbo (Wireless ADB)", "TURBO ADB"),
    SHIZUKU("Shizuku Fallback", "SHIZUKU"),
    STANDARD("Standard Mode", "STD"),
}

data class PrivilegedShellState(
    val backend: PrivilegedBackend = PrivilegedBackend.STANDARD,
    val isConnected: Boolean = false,
    val statusLabel: String = "STANDARD",
    val detailMessage: String = "Standard Mode — pair Built-In Wireless ADB (or Shizuku) to unlock Turbo FPS/GPU controls.",
    val isPaired: Boolean = false,
    val isPairingActive: Boolean = false,
    val discoveredPairingPort: Int? = null,
    val discoveredConnectPort: Int? = null,
)

/**
 * Unified privileged shell executor interface.
 * Priority 1: Built-In NetForge Turbo Engine (Native Wireless ADB)
 * Priority 2: Shizuku AIDL (Automatic fallback)
 * Priority 3: Standard Mode (Honest non-privileged fallback)
 */
interface PrivilegedShellExecutor {
    val state: StateFlow<PrivilegedShellState>
    fun isConnected(): Boolean
    suspend fun execute(command: String, timeoutSec: Int = 8): ShellResult
}

class UnifiedShellExecutor(
    private val builtInAdb: BuiltInAdbManager,
    private val shizukuBridge: ShizukuBridge,
) : PrivilegedShellExecutor {

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private val _state = MutableStateFlow(
        resolveState(builtInAdb.state.value, shizukuBridge.state.value),
    )
    override val state: StateFlow<PrivilegedShellState> = _state.asStateFlow()

    init {
        scope.launch {
            combine(builtInAdb.state, shizukuBridge.state) { adb, shizuku ->
                resolveState(adb, shizuku)
            }.collect { next ->
                _state.value = next
            }
        }
    }

    override fun isConnected(): Boolean {
        return builtInAdb.isConnected() || shizukuBridge.state.value.status == ShizukuStatus.READY
    }

    suspend fun ensureReady(timeoutMs: Long = 3_000L): Boolean {
        if (builtInAdb.isConnected()) return true
        if (shizukuBridge.state.value.status == ShizukuStatus.READY) return true
        if (builtInAdb.isPaired()) {
            val reconnect = builtInAdb.reconnect(timeoutMs = timeoutMs)
            if (reconnect.isSuccess) return true
        }
        return shizukuBridge.ensureBound(timeoutMs = timeoutMs) != null
    }

    override suspend fun execute(command: String, timeoutSec: Int): ShellResult {
        // Priority 1: Built-In NetForge Turbo Engine (Native Wireless ADB)
        if (builtInAdb.isConnected()) {
            val adbResult = builtInAdb.execute(command, timeoutSec)
            if (adbResult.success || builtInAdb.isConnected()) {
                return adbResult
            }
        }

        // Priority 2: Shizuku AIDL Fallback
        if (shizukuBridge.state.value.status == ShizukuStatus.READY ||
            shizukuBridge.ensureBound(timeoutMs = 2_000L) != null
        ) {
            return shizukuBridge.execute(command, timeoutSec)
        }

        // Priority 3: Honest Standard Mode fallback (never fake ACTIVE)
        return ShellResult(
            success = false,
            exitCode = -1,
            output = "",
            error = _state.value.detailMessage,
        )
    }

    companion object {
        internal fun resolveState(
            adb: BuiltInAdbState,
            shizuku: ShizukuState,
        ): PrivilegedShellState {
            if (adb.connected) {
                return PrivilegedShellState(
                    backend = PrivilegedBackend.BUILT_IN_ADB,
                    isConnected = true,
                    statusLabel = "TURBO ACTIVE",
                    detailMessage = adb.message,
                    isPaired = adb.paired,
                    isPairingActive = adb.pairingInProgress,
                    discoveredPairingPort = adb.discoveredPairingPort,
                    discoveredConnectPort = adb.discoveredConnectPort,
                )
            }

            if (shizuku.status == ShizukuStatus.READY) {
                return PrivilegedShellState(
                    backend = PrivilegedBackend.SHIZUKU,
                    isConnected = true,
                    statusLabel = "SHIZUKU ACTIVE",
                    detailMessage = shizuku.message,
                    isPaired = adb.paired,
                    isPairingActive = adb.pairingInProgress,
                    discoveredPairingPort = adb.discoveredPairingPort,
                    discoveredConnectPort = adb.discoveredConnectPort,
                )
            }

            val statusLabel = when {
                adb.pairingInProgress -> "PAIRING..."
                adb.paired -> "RECONNECT READY"
                shizuku.status == ShizukuStatus.PERMISSION_REQUIRED -> "SHIZUKU PERM"
                else -> "STANDARD"
            }

            val detail = when {
                adb.pairingInProgress -> adb.message
                adb.paired -> adb.message
                shizuku.status == ShizukuStatus.PERMISSION_REQUIRED -> shizuku.message
                else -> "Standard Mode — tap Pair Wireless ADB for built-in Turbo (no external Shizuku needed)."
            }

            return PrivilegedShellState(
                backend = PrivilegedBackend.STANDARD,
                isConnected = false,
                statusLabel = statusLabel,
                detailMessage = detail,
                isPaired = adb.paired,
                isPairingActive = adb.pairingInProgress,
                discoveredPairingPort = adb.discoveredPairingPort,
                discoveredConnectPort = adb.discoveredConnectPort,
            )
        }
    }
}
