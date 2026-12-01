package com.netforge.booster.turbo

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class TurboUiState(
    val gpuReliefActive: Boolean = false,
    val lockdownActive: Boolean = false,
    val lockedAppCount: Int = 0,
    val radioMode: CellularRadioMode = CellularRadioMode.AUTO_DEFAULT,
    val isBusy: Boolean = false,
    val lastMessage: String = "Turbo ready — connect Shizuku to unlock non-root GPU, Lockdown & Radio controls.",
)

/**
 * Unified Phase 3 facade coordinating ShizukuBridge, GpuReliefController,
 * BackgroundLockdownController, CellularRadioController, and ThermalRamMonitor.
 */
class TurboEngineManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    val shizukuBridge: ShizukuBridge = ShizukuBridge.getInstance()
    val gpuReliefController = GpuReliefController(appContext, shizukuBridge)
    val backgroundLockdownController = BackgroundLockdownController(appContext, shizukuBridge)
    val cellularRadioController = CellularRadioController(appContext, shizukuBridge)
    val thermalRamMonitor = ThermalRamMonitor(appContext, shizukuBridge)
    val deviceTurboController = DeviceTurboController(
        context = appContext,
        shizukuBridge = shizukuBridge,
        backgroundLockdownController = backgroundLockdownController,
    )

    val shizukuState: StateFlow<ShizukuState> = shizukuBridge.state
    val healthSnapshot: StateFlow<DeviceHealthSnapshot> = thermalRamMonitor.snapshot
    val graphicsState: StateFlow<GraphicsTurboState> = deviceTurboController.graphicsState

    private val _turboState = MutableStateFlow(
        TurboUiState(
            gpuReliefActive = gpuReliefController.isActive(),
            lockdownActive = backgroundLockdownController.isActive(),
            lockedAppCount = backgroundLockdownController.getLockedPackages().size,
            radioMode = cellularRadioController.currentMode(),
        ),
    )
    val turboState: StateFlow<TurboUiState> = _turboState.asStateFlow()

    fun start() {
        shizukuBridge.initialize()
        thermalRamMonitor.startMonitoring()
    }

    fun stopMonitoring() {
        thermalRamMonitor.stopMonitoring()
    }

    fun requestShizukuPermission(): String {
        val msg = shizukuBridge.requestPermission()
        _turboState.update { it.copy(lastMessage = msg) }
        return msg
    }

    suspend fun connectShizuku(): String {
        _turboState.update { it.copy(isBusy = true) }
        return try {
            val status = shizukuBridge.refreshStatus()
            val msg = when (status.status) {
                ShizukuStatus.NOT_RUNNING -> status.message
                ShizukuStatus.PERMISSION_REQUIRED -> shizukuBridge.requestPermission()
                ShizukuStatus.ERROR -> status.message
                ShizukuStatus.BINDING, ShizukuStatus.READY -> {
                    val bound = shizukuBridge.ensureBound()
                    if (bound != null) {
                        val verify = shizukuBridge.execute("id", timeoutSec = 4)
                        if (verify.success) {
                            "Shizuku UserService bound: ${verify.output}"
                        } else {
                            "Shizuku bound (${shizukuBridge.state.value.message})"
                        }
                    } else {
                        shizukuBridge.state.value.message
                    }
                }
            }
            _turboState.update { it.copy(lastMessage = msg) }
            msg
        } finally {
            _turboState.update { it.copy(isBusy = false) }
        }
    }

    suspend fun toggleGpuRelief(targetGamePackage: String? = null): TurboOperationResult {
        _turboState.update { it.copy(isBusy = true) }
        return try {
            val result = if (gpuReliefController.isActive()) {
                gpuReliefController.restoreGpuRelief(targetGamePackage)
            } else {
                gpuReliefController.enableGpuRelief(targetGamePackage)
            }
            _turboState.update {
                it.copy(
                    gpuReliefActive = gpuReliefController.isActive(),
                    lastMessage = result.summary,
                )
            }
            result
        } finally {
            _turboState.update { it.copy(isBusy = false) }
        }
    }

    suspend fun toggleBackgroundLockdown(protectedGamePackages: Set<String> = emptySet()): LockdownResult {
        _turboState.update { it.copy(isBusy = true) }
        return try {
            val result = if (backgroundLockdownController.isActive()) {
                backgroundLockdownController.restoreLockdown()
            } else {
                backgroundLockdownController.engageLockdown(protectedGamePackages = protectedGamePackages).also { res ->
                    if (res.lockedPackages.isNotEmpty()) {
                        deviceTurboController.recordRestrictedPackagesInBackup(res.lockedPackages)
                    }
                }
            }
            _turboState.update {
                it.copy(
                    lockdownActive = backgroundLockdownController.isActive(),
                    lockedAppCount = backgroundLockdownController.getLockedPackages().size,
                    lastMessage = result.summary,
                )
            }
            result
        } finally {
            _turboState.update { it.copy(isBusy = false) }
        }
    }

    suspend fun setCellularRadioMode(mode: CellularRadioMode): TurboOperationResult {
        _turboState.update { it.copy(isBusy = true) }
        return try {
            val result = cellularRadioController.applyRadioMode(mode)
            _turboState.update {
                it.copy(
                    radioMode = cellularRadioController.currentMode(),
                    lastMessage = result.summary,
                )
            }
            result
        } finally {
            _turboState.update { it.copy(isBusy = false) }
        }
    }

    fun openRadioInfo(context: Context): String {
        val msg = cellularRadioController.openRadioInfoActivity(context)
        _turboState.update { it.copy(lastMessage = msg) }
        return msg
    }

    suspend fun engageFullTurbo(
        targetGamePackage: String? = null,
        protectedGamePackages: Set<String> = emptySet(),
    ): String {
        _turboState.update { it.copy(isBusy = true) }
        return try {
            val bound = shizukuBridge.ensureBound()
            if (bound == null) {
                val msg = shizukuBridge.state.value.message
                _turboState.update { it.copy(lastMessage = msg) }
                return msg
            }

            val gpuRes = gpuReliefController.enableGpuRelief(targetGamePackage)
            val lockRes = backgroundLockdownController.engageLockdown(protectedGamePackages)
            if (lockRes.lockedPackages.isNotEmpty()) {
                deviceTurboController.recordRestrictedPackagesInBackup(lockRes.lockedPackages)
            }
            val summary = listOf(gpuRes.summary, lockRes.summary).joinToString("\n")
            _turboState.update {
                it.copy(
                    gpuReliefActive = gpuReliefController.isActive(),
                    lockdownActive = backgroundLockdownController.isActive(),
                    lockedAppCount = backgroundLockdownController.getLockedPackages().size,
                    lastMessage = summary,
                )
            }
            summary
        } finally {
            _turboState.update { it.copy(isBusy = false) }
        }
    }

    suspend fun restoreAll(): String {
        _turboState.update { it.copy(isBusy = true) }
        return try {
            val parts = mutableListOf<String>()
            val graphicsRestore = deviceTurboController.restoreAllTweaks()
            if (graphicsRestore.appliedSteps.isNotEmpty()) {
                parts += graphicsRestore.summary
            }
            if (gpuReliefController.isActive()) {
                parts += gpuReliefController.restoreGpuRelief().summary
            }
            if (backgroundLockdownController.isActive()) {
                parts += backgroundLockdownController.restoreLockdown().summary
            }
            if (cellularRadioController.currentMode() != CellularRadioMode.AUTO_DEFAULT) {
                parts += cellularRadioController.restoreDefaults().summary
            }
            val summary = if (parts.isEmpty()) {
                "All Turbo modules are already in default state."
            } else {
                parts.joinToString("\n")
            }
            _turboState.update {
                it.copy(
                    gpuReliefActive = gpuReliefController.isActive(),
                    lockdownActive = backgroundLockdownController.isActive(),
                    lockedAppCount = backgroundLockdownController.getLockedPackages().size,
                    radioMode = cellularRadioController.currentMode(),
                    lastMessage = summary,
                )
            }
            summary
        } finally {
            _turboState.update { it.copy(isBusy = false) }
        }
    }

    companion object {
        @Volatile
        private var instance: TurboEngineManager? = null

        fun getInstance(context: Context): TurboEngineManager {
            return instance ?: synchronized(this) {
                instance ?: TurboEngineManager(context).also { instance = it }
            }
        }
    }
}
