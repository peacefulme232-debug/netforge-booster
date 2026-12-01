package com.netforge.booster.net

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.wireguard.config.Config
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException
import java.io.StringReader
import java.net.Inet4Address
import java.net.Inet6Address
import java.time.Instant
import java.util.concurrent.TimeUnit

private val Context.warpDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "netforge_warp_account",
)

data class WarpProfile(
    val accountId: String,
    val accessToken: String,
    val privateKey: String,
    val publicKey: String,
    val clientV4: String,
    val clientV6: String,
    val peerPublicKey: String,
    val defaultEndpointHost: String,
    val defaultEndpointPort: Int = 2408,
    val isManualImport: Boolean = false,
)

@Serializable
internal data class WarpRegistrationRequest(
    val key: String,
    @SerialName("install_id") val installId: String = "",
    @SerialName("fcm_token") val fcmToken: String = "",
    val tos: String,
    val model: String = "Android",
    @SerialName("serial_number") val serialNumber: String = "",
    val locale: String = "en_US",
)

@Serializable
internal data class WarpRegistrationResponse(
    val id: String = "",
    val token: String = "",
    val config: WarpConfigDto? = null,
)

@Serializable
internal data class WarpConfigDto(
    val peers: List<WarpPeerDto> = emptyList(),
    @SerialName("interface") val wgInterface: WarpInterfaceDto? = null,
)

@Serializable
internal data class WarpPeerDto(
    @SerialName("public_key") val publicKey: String = "",
    val endpoint: WarpEndpointDto? = null,
)

@Serializable
internal data class WarpEndpointDto(
    val v4: String = "",
    val v6: String = "",
    val host: String = "",
)

@Serializable
internal data class WarpInterfaceDto(
    val addresses: WarpAddressesDto? = null,
)

@Serializable
internal data class WarpAddressesDto(
    val v4: String = "",
    val v6: String = "",
)

class WarpAccountManager(
    context: Context,
    private val httpClient: OkHttpClient = defaultOkHttpClient(),
) {
    private val appContext = context.applicationContext

    suspend fun getSavedProfile(): WarpProfile? = withContext(Dispatchers.IO) {
        val prefs = appContext.warpDataStore.data.first()
        val privateKey = prefs[KEY_PRIVATE_KEY].orEmpty()
        val peerPublicKey = prefs[KEY_PEER_PUBLIC_KEY].orEmpty()
        val clientV4 = prefs[KEY_CLIENT_V4].orEmpty()
        if (privateKey.isBlank() || peerPublicKey.isBlank() || clientV4.isBlank()) {
            return@withContext null
        }
        WarpProfile(
            accountId = prefs[KEY_ACCOUNT_ID].orEmpty(),
            accessToken = prefs[KEY_ACCESS_TOKEN].orEmpty(),
            privateKey = privateKey,
            publicKey = prefs[KEY_PUBLIC_KEY].orEmpty(),
            clientV4 = clientV4,
            clientV6 = prefs[KEY_CLIENT_V6].orEmpty(),
            peerPublicKey = peerPublicKey,
            defaultEndpointHost = prefs[KEY_DEFAULT_ENDPOINT_HOST].orEmpty()
                .ifBlank { DEFAULT_WARP_HOST },
            defaultEndpointPort = prefs[KEY_DEFAULT_ENDPOINT_PORT] ?: DEFAULT_WARP_PORT,
            isManualImport = prefs[KEY_IS_MANUAL_IMPORT] ?: false,
        )
    }

    suspend fun getOrRegisterProfile(forceReregister: Boolean = false): Result<WarpProfile> =
        withContext(Dispatchers.IO) {
            if (!forceReregister) {
                getSavedProfile()?.let { return@withContext Result.success(it) }
            }
            registerFreeWarpProfile()
        }

    suspend fun registerFreeWarpProfile(): Result<WarpProfile> = withContext(Dispatchers.IO) {
        runCatching {
            val keyPair = KeyPair()
            val privateKey = keyPair.privateKey.toBase64()
            val publicKey = keyPair.publicKey.toBase64()

            val payload = warpJson.encodeToString(
                WarpRegistrationRequest(
                    key = publicKey,
                    installId = "",
                    fcmToken = "",
                    tos = Instant.now().toString(),
                    model = "Android",
                    serialNumber = "",
                    locale = "en_US",
                ),
            )

            val responseBody = executeRegistrationPost(PRIMARY_REG_URL, payload)
                ?: executeRegistrationPost(FALLBACK_REG_URL, payload)
                ?: throw IOException("Cloudflare WARP registration failed on both primary and fallback endpoints")

            val profile = parseWarpRegistrationJson(
                jsonString = responseBody,
                privateKey = privateKey,
                publicKey = publicKey,
            )
            persistProfile(profile)
            profile
        }
    }

    suspend fun importManualWireGuardConf(rawConfig: String): Result<WarpProfile> =
        withContext(Dispatchers.IO) {
            runCatching {
                val parsed: Config = Config.parse(BufferedReader(StringReader(rawConfig.trim())))
                val wgInterface = parsed.`interface`
                val firstPeer = parsed.peers.firstOrNull()
                    ?: throw IllegalArgumentException("WireGuard config has no [Peer] section")

                val privateKey = wgInterface.keyPair.privateKey.toBase64()
                val publicKey = wgInterface.keyPair.publicKey.toBase64()

                var clientV4 = ""
                var clientV6 = ""
                for (network in wgInterface.addresses) {
                    when (network.address) {
                        is Inet4Address -> if (clientV4.isBlank()) {
                            clientV4 = network.address.hostAddress.orEmpty()
                        }
                        is Inet6Address -> if (clientV6.isBlank()) {
                            clientV6 = network.address.hostAddress.orEmpty()
                        }
                    }
                }
                if (clientV4.isBlank()) {
                    throw IllegalArgumentException("WireGuard config missing IPv4 Address")
                }

                val peerPublicKey = firstPeer.publicKey.toBase64()
                val endpoint = firstPeer.endpoint.orElse(null)
                val host = endpoint?.host?.ifBlank { DEFAULT_WARP_HOST } ?: DEFAULT_WARP_HOST
                val port = endpoint?.port ?: DEFAULT_WARP_PORT

                val profile = WarpProfile(
                    accountId = "manual-import",
                    accessToken = "",
                    privateKey = privateKey,
                    publicKey = publicKey,
                    clientV4 = clientV4,
                    clientV6 = clientV6,
                    peerPublicKey = peerPublicKey,
                    defaultEndpointHost = host,
                    defaultEndpointPort = port,
                    isManualImport = true,
                )
                persistProfile(profile)
                profile
            }
        }

    suspend fun clearSavedProfile() = withContext(Dispatchers.IO) {
        appContext.warpDataStore.edit { it.clear() }
    }

    private fun executeRegistrationPost(url: String, jsonPayload: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", HEADER_USER_AGENT)
            .header("CF-Client-Version", HEADER_CF_CLIENT_VERSION)
            .header("Content-Type", HEADER_CONTENT_TYPE)
            .post(jsonPayload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    response.body?.string()?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
        } catch (_: IOException) {
            null
        }
    }

    private suspend fun persistProfile(profile: WarpProfile) {
        appContext.warpDataStore.edit { prefs ->
            prefs[KEY_ACCOUNT_ID] = profile.accountId
            prefs[KEY_ACCESS_TOKEN] = profile.accessToken
            prefs[KEY_PRIVATE_KEY] = profile.privateKey
            prefs[KEY_PUBLIC_KEY] = profile.publicKey
            prefs[KEY_CLIENT_V4] = profile.clientV4
            prefs[KEY_CLIENT_V6] = profile.clientV6
            prefs[KEY_PEER_PUBLIC_KEY] = profile.peerPublicKey
            prefs[KEY_DEFAULT_ENDPOINT_HOST] = profile.defaultEndpointHost
            prefs[KEY_DEFAULT_ENDPOINT_PORT] = profile.defaultEndpointPort
            prefs[KEY_IS_MANUAL_IMPORT] = profile.isManualImport
        }
    }

    companion object {
        const val PRIMARY_REG_URL = "https://api.cloudflareclient.com/v0a4005/reg"
        const val FALLBACK_REG_URL = "https://api.cloudflareclient.com/v0a2158/reg"

        private const val HEADER_USER_AGENT = "okhttp/3.12.1"
        private const val HEADER_CF_CLIENT_VERSION = "a-7.21-0721"
        private const val HEADER_CONTENT_TYPE = "application/json; charset=UTF-8"
        private val JSON_MEDIA_TYPE = HEADER_CONTENT_TYPE.toMediaType()

        private const val DEFAULT_WARP_HOST = "engage.cloudflareclient.com"
        private const val DEFAULT_WARP_PORT = 2408

        private val KEY_ACCOUNT_ID = stringPreferencesKey("account_id")
        private val KEY_ACCESS_TOKEN = stringPreferencesKey("access_token")
        private val KEY_PRIVATE_KEY = stringPreferencesKey("private_key")
        private val KEY_PUBLIC_KEY = stringPreferencesKey("public_key")
        private val KEY_CLIENT_V4 = stringPreferencesKey("client_v4")
        private val KEY_CLIENT_V6 = stringPreferencesKey("client_v6")
        private val KEY_PEER_PUBLIC_KEY = stringPreferencesKey("peer_public_key")
        private val KEY_DEFAULT_ENDPOINT_HOST = stringPreferencesKey("default_endpoint_host")
        private val KEY_DEFAULT_ENDPOINT_PORT = intPreferencesKey("default_endpoint_port")
        private val KEY_IS_MANUAL_IMPORT = booleanPreferencesKey("is_manual_import")

        val warpJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        fun parseWarpRegistrationJson(
            jsonString: String,
            privateKey: String,
            publicKey: String,
        ): WarpProfile {
            val dto = warpJson.decodeFromString<WarpRegistrationResponse>(jsonString)
            val peer = dto.config?.peers?.firstOrNull()
                ?: throw IllegalStateException("WARP registration response missing peers")
            val addresses = dto.config.wgInterface?.addresses
                ?: throw IllegalStateException("WARP registration response missing interface addresses")

            val clientV4 = addresses.v4.substringBefore("/").trim()
            val clientV6 = addresses.v6.substringBefore("/").trim()
            if (clientV4.isBlank()) {
                throw IllegalStateException("WARP registration response missing client IPv4")
            }
            if (peer.publicKey.isBlank()) {
                throw IllegalStateException("WARP registration response missing peer public_key")
            }

            val rawEndpoint = peer.endpoint?.host?.takeIf { it.isNotBlank() }
                ?: peer.endpoint?.v4?.takeIf { it.isNotBlank() }
                ?: "$DEFAULT_WARP_HOST:$DEFAULT_WARP_PORT"
            val (host, port) = splitHostAndPort(rawEndpoint)

            return WarpProfile(
                accountId = dto.id,
                accessToken = dto.token,
                privateKey = privateKey,
                publicKey = publicKey,
                clientV4 = clientV4,
                clientV6 = clientV6,
                peerPublicKey = peer.publicKey,
                defaultEndpointHost = host,
                defaultEndpointPort = port,
                isManualImport = false,
            )
        }

        internal fun splitHostAndPort(rawEndpoint: String): Pair<String, Int> {
            val trimmed = rawEndpoint.trim()
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx > 0 && !trimmed.endsWith("]")) {
                val hostPart = trimmed.substring(0, colonIdx).trim('[', ']')
                val portPart = trimmed.substring(colonIdx + 1).toIntOrNull()
                if (hostPart.isNotBlank() && portPart != null && portPart in 1..65535) {
                    return hostPart to portPart
                }
            }
            return trimmed.trim('[', ']') to DEFAULT_WARP_PORT
        }
    }
}
