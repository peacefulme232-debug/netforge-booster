package com.netforge.booster.turbo

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.netforge.booster.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

enum class ShizukuStatus {
    NOT_RUNNING,
    PERMISSION_REQUIRED,
    BINDING,
    READY,
    ERROR,
}

data class ShizukuState(
    val status: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val message: String = "Shizuku not detected. Start Shizuku for non-root Turbo controls.",
    val shizukuUid: Int = -1,
    val shizukuVersion: Int = -1,
    val serviceBound: Boolean = false,
)

data class ShellResult(
    val success: Boolean,
    val exitCode: Int,
    val output: String,
    val error: String? = null,
)

/**
 * Crash-proof Shizuku binder & AIDL UserService bridge.
 * Every single Shizuku API call is wrapped in try/catch(Throwable) so the app
 * never crashes if Shizuku is uninstalled, stopped, pre-v11, or denied.
 */
class ShizukuBridge private constructor() {

    private val _state = MutableStateFlow(ShizukuState())
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    private val bindMutex = Mutex()
    @Volatile
    private var shellService: IShellService? = null
    @Volatile
    private var pendingConnection: CompletableDeferred<IShellService?>? = null
    @Volatile
    private var listenersRegistered = false

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(
                BuildConfig.APPLICATION_ID,
                NetForgeShellUserService::class.java.name,
            ),
        )
            .daemon(false)
            .processNameSuffix("shell")
            .tag("netforge_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val bound = try {
                if (service != null && service.pingBinder()) {
                    IShellService.Stub.asInterface(service)
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
            shellService = bound
            pendingConnection?.complete(bound)
            pendingConnection = null

            if (bound != null) {
                val uid = safeGetUid()
                val version = safeGetVersion()
                val privilegeLabel = if (uid == 0) "root (UID 0)" else "adb shell (UID $uid)"
                _state.value = ShizukuState(
                    status = ShizukuStatus.READY,
                    message = "Shizuku Turbo bridge active via $privilegeLabel",
                    shizukuUid = uid,
                    shizukuVersion = version,
                    serviceBound = true,
                )
            } else {
                _state.value = ShizukuState(
                    status = ShizukuStatus.ERROR,
                    message = "Shizuku UserService binder died during connection.",
                    serviceBound = false,
                )
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellService = null
            pendingConnection?.complete(null)
            pendingConnection = null
            refreshStatus()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellService = null
        pendingConnection?.complete(null)
        pendingConnection = null
        _state.value = ShizukuState(
            status = ShizukuStatus.NOT_RUNNING,
            message = "Shizuku service stopped. Restart Shizuku to resume Turbo controls.",
            serviceBound = false,
        )
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    _state.value = ShizukuState(
                        status = ShizukuStatus.BINDING,
                        message = "Shizuku permission granted. Ready to bind Turbo shell.",
                        shizukuUid = safeGetUid(),
                        shizukuVersion = safeGetVersion(),
                        serviceBound = false,
                    )
                } else {
                    _state.value = ShizukuState(
                        status = ShizukuStatus.PERMISSION_REQUIRED,
                        message = "Shizuku permission denied. Grant access in Shizuku to enable Turbo.",
                        shizukuUid = safeGetUid(),
                        shizukuVersion = safeGetVersion(),
                        serviceBound = false,
                    )
                }
            }
        }

    fun initialize() {
        if (!listenersRegistered) {
            try {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
                listenersRegistered = true
            } catch (_: Throwable) {
                // Shizuku provider unavailable or running on JVM unit tests.
            }
        }
        refreshStatus()
    }

    fun refreshStatus(): ShizukuState {
        val binderAlive = safePingBinder()
        if (!binderAlive) {
            shellService = null
            val next = ShizukuState(
                status = ShizukuStatus.NOT_RUNNING,
                message = "Shizuku not running. Install & start Shizuku (Wireless Debugging) for Turbo.",
                serviceBound = false,
            )
            _state.value = next
            return next
        }

        if (safeIsPreV11()) {
            val next = ShizukuState(
                status = ShizukuStatus.ERROR,
                message = "Shizuku version is too old (< v11). Please update Shizuku.",
                shizukuVersion = safeGetVersion(),
                serviceBound = false,
            )
            _state.value = next
            return next
        }

        val granted = safeCheckPermission()
        val uid = safeGetUid()
        val version = safeGetVersion()
        if (!granted) {
            val next = ShizukuState(
                status = ShizukuStatus.PERMISSION_REQUIRED,
                message = "Shizuku running (v$version). Tap 'Grant Shizuku' to authorize Turbo.",
                shizukuUid = uid,
                shizukuVersion = version,
                serviceBound = false,
            )
            _state.value = next
            return next
        }

        val activeService = shellService
        val boundAlive = try {
            activeService != null && activeService.asBinder().pingBinder()
        } catch (_: Throwable) {
            false
        }

        val next = if (boundAlive) {
            val privilegeLabel = if (uid == 0) "root (UID 0)" else "adb shell (UID $uid)"
            ShizukuState(
                status = ShizukuStatus.READY,
                message = "Shizuku Turbo bridge active via $privilegeLabel",
                shizukuUid = uid,
                shizukuVersion = version,
                serviceBound = true,
            )
        } else {
            ShizukuState(
                status = ShizukuStatus.BINDING,
                message = "Shizuku authorized (v$version). Ready to bind Turbo shell.",
                shizukuUid = uid,
                shizukuVersion = version,
                serviceBound = false,
            )
        }
        _state.value = next
        return next
    }

    fun requestPermission(): String {
        return try {
            if (!safePingBinder()) {
                refreshStatus()
                return "Shizuku is not running. Open Shizuku and start via Wireless Debugging."
            }
            if (safeIsPreV11()) {
                return "Shizuku pre-v11 is unsupported. Please update Shizuku."
            }
            if (safeCheckPermission()) {
                refreshStatus()
                return "Shizuku permission already granted."
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                _state.value = _state.value.copy(
                    status = ShizukuStatus.PERMISSION_REQUIRED,
                    message = "Permission previously denied. Allow NetForge inside the Shizuku app.",
                )
            }
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            "Requested Shizuku authorization..."
        } catch (t: Throwable) {
            val msg = "Unable to request Shizuku permission: ${t.message ?: t.javaClass.simpleName}"
            _state.value = ShizukuState(
                status = ShizukuStatus.ERROR,
                message = msg,
                serviceBound = false,
            )
            msg
        }
    }

    suspend fun ensureBound(timeoutMs: Long = 5_000L): IShellService? {
        val current = shellService
        val alive = try {
            current != null && current.asBinder().pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (alive) return current

        if (!safePingBinder()) {
            refreshStatus()
            return null
        }
        if (safeIsPreV11() || !safeCheckPermission()) {
            refreshStatus()
            return null
        }

        val deferred = bindMutex.withLock {
            val recheck = shellService
            val recheckAlive = try {
                recheck != null && recheck.asBinder().pingBinder()
            } catch (_: Throwable) {
                false
            }
            if (recheckAlive) return recheck

            val newDeferred = CompletableDeferred<IShellService?>()
            pendingConnection = newDeferred
            _state.value = _state.value.copy(
                status = ShizukuStatus.BINDING,
                message = "Binding Shizuku Turbo UserService...",
            )

            try {
                Shizuku.bindUserService(userServiceArgs, serviceConnection)
            } catch (t: Throwable) {
                pendingConnection = null
                newDeferred.complete(null)
                _state.value = ShizukuState(
                    status = ShizukuStatus.ERROR,
                    message = "Failed to bind Shizuku UserService: ${t.message ?: t.javaClass.simpleName}",
                    serviceBound = false,
                )
            }
            newDeferred
        }

        val service = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (service == null) {
            _state.value = _state.value.copy(
                status = ShizukuStatus.ERROR,
                message = "Timed out binding Shizuku UserService. Check Shizuku status.",
                serviceBound = false,
            )
        }
        return service
    }

    suspend fun runShellCommand(command: String, timeoutSec: Int = 8): ShellResult =
        execute(command, timeoutSec)

    suspend fun execute(command: String, timeoutSec: Int = 8): ShellResult =
        withContext(Dispatchers.IO) {
            val service = ensureBound()
            if (service == null) {
                val statusMsg = _state.value.message
                return@withContext ShellResult(
                    success = false,
                    exitCode = -1,
                    output = "",
                    error = statusMsg,
                )
            }

            try {
                val raw = service.runCommand(command, timeoutSec)
                parseServiceResponse(raw)
            } catch (t: Throwable) {
                shellService = null
                refreshStatus()
                ShellResult(
                    success = false,
                    exitCode = -1,
                    output = "",
                    error = "Shizuku IPC failed: ${t.message ?: t.javaClass.simpleName}",
                )
            }
        }

    fun unbind() {
        try {
            if (safePingBinder()) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        } catch (_: Throwable) {
            // Safe ignore on teardown.
        } finally {
            shellService = null
            pendingConnection?.complete(null)
            pendingConnection = null
            refreshStatus()
        }
    }

    private fun safePingBinder(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    private fun safeIsPreV11(): Boolean = try {
        Shizuku.isPreV11()
    } catch (_: Throwable) {
        false
    }

    private fun safeCheckPermission(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    private fun safeGetUid(): Int = try {
        Shizuku.getUid()
    } catch (_: Throwable) {
        -1
    }

    private fun safeGetVersion(): Int = try {
        Shizuku.getVersion()
    } catch (_: Throwable) {
        -1
    }

    companion object {
        const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001

        @Volatile
        private var instance: ShizukuBridge? = null

        fun getInstance(): ShizukuBridge {
            return instance ?: synchronized(this) {
                instance ?: ShizukuBridge().also { instance = it }
            }
        }

        internal fun parseServiceResponse(raw: String?): ShellResult {
            if (raw == null) {
                return ShellResult(
                    success = false,
                    exitCode = -1,
                    output = "",
                    error = "Null response from Shizuku UserService",
                )
            }
            if (!raw.startsWith(NetForgeShellUserService.EXIT_PREFIX)) {
                return ShellResult(
                    success = true,
                    exitCode = 0,
                    output = raw.trim(),
                )
            }
            val newlineIdx = raw.indexOf('\n')
            val exitStr = if (newlineIdx >= 0) {
                raw.substring(NetForgeShellUserService.EXIT_PREFIX.length, newlineIdx).trim()
            } else {
                raw.substring(NetForgeShellUserService.EXIT_PREFIX.length).trim()
            }
            val exitCode = exitStr.toIntOrNull() ?: 1
            val body = if (newlineIdx >= 0 && newlineIdx + 1 < raw.length) {
                raw.substring(newlineIdx + 1).trim()
            } else {
                ""
            }
            return ShellResult(
                success = exitCode == 0,
                exitCode = exitCode,
                output = body,
                error = if (exitCode == 0) null else body.ifEmpty { "Command exited with code $exitCode" },
            )
        }
    }
}
