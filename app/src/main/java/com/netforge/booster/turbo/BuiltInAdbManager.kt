package com.netforge.booster.turbo

import android.content.Context
import android.os.Build
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.conscrypt.Conscrypt
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

data class BuiltInAdbState(
    val connected: Boolean = false,
    val paired: Boolean = false,
    val pairingInProgress: Boolean = false,
    val discoveredPairingHost: String? = null,
    val discoveredPairingPort: Int? = null,
    val discoveredConnectHost: String? = null,
    val discoveredConnectPort: Int? = null,
    val message: String = "Wireless ADB not paired yet.",
)

/**
 * Native Built-In Wireless ADB Manager powered by libadb-android + Conscrypt.
 * Generates & persists an app-private RSA-2048 keypair + X509 certificate,
 * performs TLS SPAKE2 pairing on loopback/local Wireless Debugging ports,
 * and executes privileged shell commands with zero external Shizuku dependency.
 */
class BuiltInAdbManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val connectionMutex = Mutex()
    private val execMutex = Mutex()

    private val keyFile: File get() = File(appContext.filesDir, KEY_FILE_NAME)
    private val certFile: File get() = File(appContext.filesDir, CERT_FILE_NAME)

    private val _state = MutableStateFlow(
        BuiltInAdbState(
            paired = prefs.getBoolean(KEY_PAIRED, false),
            message = if (prefs.getBoolean(KEY_PAIRED, false)) {
                "Wireless ADB paired. Enable Wireless Debugging & tap Reconnect Turbo."
            } else {
                "Wireless ADB not paired. Tap Pair Wireless ADB to unlock built-in Turbo."
            },
        ),
    )
    val state: StateFlow<BuiltInAdbState> = _state.asStateFlow()

    @Volatile
    private var connectionManager: NetForgeAdbConnectionManager? = null

    init {
        ensureConscryptInstalled()
    }

    fun isPaired(): Boolean = prefs.getBoolean(KEY_PAIRED, false)

    fun isConnected(): Boolean = runCatching {
        connectionManager?.isConnected == true
    }.getOrDefault(false)

    internal fun onPairingServiceStateChanged(
        active: Boolean,
        host: String? = null,
        port: Int? = null,
        message: String? = null,
    ) {
        _state.update { prev ->
            prev.copy(
                pairingInProgress = active,
                discoveredPairingHost = host ?: prev.discoveredPairingHost,
                discoveredPairingPort = port ?: prev.discoveredPairingPort,
                message = message ?: prev.message,
            )
        }
    }

    internal fun onConnectServiceDiscovered(host: String, port: Int) {
        _state.update { prev ->
            prev.copy(
                discoveredConnectHost = host,
                discoveredConnectPort = port,
            )
        }
    }

    /**
     * Pairs with Android Wireless Debugging via TLS SPAKE2 and immediately connects.
     */
    suspend fun pairAndConnect(
        host: String,
        port: Int,
        pairingCode: String,
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanCode = pairingCode.filter { it.isDigit() }
        if (cleanCode.length != 6) {
            return@withContext Result.failure(IllegalArgumentException("Pairing code must be 6 digits."))
        }
        if (port !in 1..65535) {
            return@withContext Result.failure(IllegalArgumentException("Invalid pairing port: $port"))
        }

        connectionMutex.withLock {
            runCatching {
                val manager = getOrCreateManagerLocked()
                manager.setHostAddress(host.ifBlank { LOOPBACK_HOST })
                val pairedOk = manager.pair(host.ifBlank { LOOPBACK_HOST }, port, cleanCode)
                if (!pairedOk) {
                    throw IllegalStateException("Wireless Debugging rejected pairing code.")
                }

                prefs.edit().putBoolean(KEY_PAIRED, true).apply()
                _state.update {
                    it.copy(
                        paired = true,
                        pairingInProgress = false,
                        message = "Paired! Connecting to Wireless ADB daemon...",
                    )
                }

                val connected = connectInternalLocked(manager, timeoutMs = 6_000L)
                if (connected) {
                    "Built-In NetForge Turbo connected via Wireless ADB!"
                } else {
                    "Paired successfully! Keep Wireless Debugging ON and tap Reconnect."
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        connected = false,
                        pairingInProgress = false,
                        message = "Pairing failed: ${err.message ?: err.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    /**
     * Reconnects to an already-paired device via NSD discovery of `_adb-tls-connect._tcp`.
     */
    suspend fun reconnect(timeoutMs: Long = 5_000L): Result<String> = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            runCatching {
                val manager = getOrCreateManagerLocked()
                if (manager.isConnected) {
                    _state.update {
                        it.copy(
                            connected = true,
                            paired = true,
                            message = "NetForge Turbo Active (Native Wireless ADB)",
                        )
                    }
                    return@runCatching "Already connected to Built-In Wireless ADB."
                }

                val connected = connectInternalLocked(manager, timeoutMs)
                if (!connected) {
                    throw IllegalStateException(
                        "Could not reach Wireless Debugging. Ensure Developer Options -> Wireless Debugging is ON.",
                    )
                }
                "Built-In NetForge Turbo connected via Wireless ADB!"
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        connected = false,
                        message = err.message ?: "Wireless ADB reconnect failed.",
                    )
                }
            }
        }
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            runCatching { connectionManager?.disconnect() }
            _state.update {
                it.copy(
                    connected = false,
                    message = if (it.paired) {
                        "Wireless ADB disconnected. Tap Reconnect Turbo when ready."
                    } else {
                        "Wireless ADB not paired."
                    },
                )
            }
        }
    }

    suspend fun execute(command: String, timeoutSec: Int = 8): ShellResult =
        withContext(Dispatchers.IO) {
            if (command.isBlank()) {
                return@withContext ShellResult(
                    success = false,
                    exitCode = -1,
                    output = "",
                    error = "Empty shell command",
                )
            }

            val manager = connectionManager
            if (manager == null || !manager.isConnected) {
                return@withContext ShellResult(
                    success = false,
                    exitCode = -1,
                    output = "",
                    error = _state.value.message,
                )
            }

            execMutex.withLock {
                val wrapped = "$command; echo \"${EXIT_MARKER}$?\""
                val result = withTimeoutOrNull(timeoutSec.coerceIn(2, 30) * 1_000L) {
                    var stream: AdbStream? = null
                    try {
                        stream = manager.openStream("shell:$wrapped")
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        stream.openInputStream().use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) out.write(buf, 0, n)
                            }
                        }
                        val rawOutput = out.toString(Charsets.UTF_8.name())
                        parseMarkedShellOutput(rawOutput)
                    } catch (t: Throwable) {
                        if (!runCatching { manager.isConnected }.getOrDefault(false)) {
                            _state.update {
                                it.copy(
                                    connected = false,
                                    message = "Wireless ADB disconnected. Re-enable Wireless Debugging to reconnect.",
                                )
                            }
                        }
                        ShellResult(
                            success = false,
                            exitCode = -1,
                            output = "",
                            error = "ADB shell error: ${t.message ?: t.javaClass.simpleName}",
                        )
                    } finally {
                        runCatching { stream?.close() }
                    }
                }

                result ?: ShellResult(
                    success = false,
                    exitCode = 124,
                    output = "",
                    error = "ADB shell command timed out after ${timeoutSec}s",
                )
            }
        }

    private fun connectInternalLocked(
        manager: NetForgeAdbConnectionManager,
        timeoutMs: Long,
    ): Boolean {
        // First try known discovered connect port if available
        val knownHost = _state.value.discoveredConnectHost
        val knownPort = _state.value.discoveredConnectPort
        if (knownHost != null && knownPort != null && knownPort in 1..65535) {
            val directOk = runCatching { manager.connect(knownHost, knownPort) }.getOrDefault(false)
            if (directOk && manager.isConnected) {
                markConnected(knownHost, knownPort)
                return true
            }
        }

        // Fall back to libadb's built-in NSD TLS autoConnect (_adb-tls-connect._tcp)
        val autoOk = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                manager.connectTls(appContext, timeoutMs)
            } else {
                manager.autoConnect(appContext, timeoutMs)
            }
        }.getOrDefault(false)

        if (autoOk && manager.isConnected) {
            markConnected(manager.hostAddress ?: LOOPBACK_HOST, knownPort)
            return true
        }
        return false
    }

    private fun markConnected(host: String, port: Int?) {
        prefs.edit().putBoolean(KEY_PAIRED, true).apply()
        _state.update {
            it.copy(
                connected = true,
                paired = true,
                pairingInProgress = false,
                discoveredConnectHost = host,
                discoveredConnectPort = port ?: it.discoveredConnectPort,
                message = "NetForge Turbo Active (Native Wireless ADB)",
            )
        }
    }

    private fun getOrCreateManagerLocked(): NetForgeAdbConnectionManager {
        connectionManager?.let { return it }
        val (privateKey, certificate) = loadOrGenerateCredentials()
        return NetForgeAdbConnectionManager(
            privateKey = privateKey,
            certificate = certificate,
            deviceName = "NetForge-Turbo",
        ).apply {
            setApi(Build.VERSION.SDK_INT)
            setHostAddress(LOOPBACK_HOST)
            setTimeout(10L, TimeUnit.SECONDS)
        }.also { connectionManager = it }
    }

    private fun loadOrGenerateCredentials(): Pair<PrivateKey, Certificate> {
        if (keyFile.exists() && certFile.exists()) {
            val loaded = runCatching {
                val keyBytes = keyFile.readBytes()
                val certBytes = certFile.readBytes()
                val privateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certBytes))
                privateKey to cert
            }.getOrNull()
            if (loaded != null) return loaded
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val keyPair = kpg.generateKeyPair()

        val now = Date()
        val expiry = Date(now.time + CERT_VALIDITY_MS)
        val owner = X500Name("CN=NetForge Turbo, O=NetForge, C=US")
        val info = X509CertInfo().apply {
            set(X509CertInfo.VERSION, CertificateVersion(CertificateVersion.V3))
            set(X509CertInfo.SERIAL_NUMBER, CertificateSerialNumber(BigInteger(64, SecureRandom())))
            set(X509CertInfo.SUBJECT, CertificateSubjectName(owner))
            set(X509CertInfo.ISSUER, CertificateIssuerName(owner))
            set(X509CertInfo.VALIDITY, CertificateValidity(now, expiry))
            set(X509CertInfo.KEY, CertificateX509Key(keyPair.public))
            set(
                X509CertInfo.ALGORITHM_ID,
                CertificateAlgorithmId(AlgorithmId(AlgorithmId.sha256WithRSAEncryption_oid)),
            )
        }
        val certImpl = X509CertImpl(info)
        certImpl.sign(keyPair.private, "SHA256withRSA")

        runCatching {
            keyFile.writeBytes(keyPair.private.encoded)
            certFile.writeBytes(certImpl.encoded)
        }
        return keyPair.private to certImpl
    }

    private class NetForgeAdbConnectionManager(
        private val privateKey: PrivateKey,
        private val certificate: Certificate,
        private val deviceName: String,
    ) : AbsAdbConnectionManager() {
        override fun getPrivateKey(): PrivateKey = privateKey
        override fun getCertificate(): Certificate = certificate
        override fun getDeviceName(): String = deviceName
    }

    companion object {
        private const val PREFS_NAME = "netforge_builtin_adb"
        private const val KEY_PAIRED = "adb_paired"
        private const val KEY_FILE_NAME = "netforge_adb_key.pkcs8"
        private const val CERT_FILE_NAME = "netforge_adb_cert.der"
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val CERT_VALIDITY_MS = 10L * 365L * 24L * 60L * 60L * 1000L
        const val EXIT_MARKER = "__NF_EXIT__:"

        @Volatile
        private var conscryptInstalled = false

        private fun ensureConscryptInstalled() {
            if (conscryptInstalled) return
            synchronized(this) {
                if (conscryptInstalled) return
                runCatching {
                    if (Security.getProvider("Conscrypt") == null) {
                        Security.insertProviderAt(Conscrypt.newProvider(), 1)
                    }
                }
                conscryptInstalled = true
            }
        }

        internal fun parseMarkedShellOutput(raw: String): ShellResult {
            val cleaned = raw.replace("\r\n", "\n")
            val markerIdx = cleaned.lastIndexOf(EXIT_MARKER)
            if (markerIdx < 0) {
                val trimmed = cleaned.trim()
                return ShellResult(
                    success = true,
                    exitCode = 0,
                    output = trimmed,
                )
            }
            val body = cleaned.substring(0, markerIdx).trim()
            val tail = cleaned.substring(markerIdx + EXIT_MARKER.length).trim()
            val exitCode = tail.lineSequence().firstOrNull()?.trim()?.toIntOrNull() ?: 1
            return ShellResult(
                success = exitCode == 0,
                exitCode = exitCode,
                output = body,
                error = if (exitCode == 0) null else body.ifEmpty { "Command exited with code $exitCode" },
            )
        }

        @Volatile
        private var instance: BuiltInAdbManager? = null

        fun getInstance(context: Context): BuiltInAdbManager {
            return instance ?: synchronized(this) {
                instance ?: BuiltInAdbManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
