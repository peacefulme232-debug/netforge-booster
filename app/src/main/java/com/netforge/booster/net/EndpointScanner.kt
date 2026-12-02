package com.netforge.booster.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager
import com.netforge.booster.data.RouteScoreDao
import com.netforge.booster.data.RouteScoreEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Calendar
import kotlin.math.abs
import kotlin.random.Random

enum class ProbeMethod {
    ICMP,
    TCP_443,
}

data class ProbeResult(
    val host: String,
    val avgRttMs: Double,
    val avgJitterMs: Double,
    val lossPercent: Double,
    val method: ProbeMethod,
)

data class ScannedEndpoint(
    val ip: String,
    val port: Int,
    val avgRttMs: Double,
    val avgJitterMs: Double,
    val lossPercent: Double,
    val trustScore: Int,
    val score: Double,
    val method: ProbeMethod,
) {
    val endpoint: String get() = "$ip:$port"
}

data class DnsRaceResult(
    val name: String,
    val serverIp: String,
    val rttMs: Double,
    val reachable: Boolean,
)

class EndpointScanner(
    private val routeScoreDao: RouteScoreDao,
) {
    suspend fun scanTopEndpoints(
        context: Context,
        topCount: Int = 5,
    ): List<ScannedEndpoint> = withContext(Dispatchers.IO) {
        val networkKey = resolveNetworkKey(context)
        val hourBucket = currentHourBucket()
        val historicalByEndpoint = routeScoreDao
            .getRoutesForBucket(networkKey, hourBucket)
            .associateBy { it.endpoint }

        val candidates = sampleCandidateEndpoints()
        val semaphore = Semaphore(MAX_CONCURRENT_PROBES)

        val scanned = coroutineScope {
            candidates.map { (ip, port) ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val endpointKey = "$ip:$port"
                        val trustScore = historicalByEndpoint[endpointKey]?.trustScore
                            ?.coerceIn(0, 100) ?: DEFAULT_TRUST_SCORE
                        val probe = probeHost(ip)
                        val score = computeEndpointScore(
                            avgRttMs = probe.avgRttMs,
                            avgJitterMs = probe.avgJitterMs,
                            lossPercent = probe.lossPercent,
                            historicalTrustScore = trustScore,
                        )
                        ScannedEndpoint(
                            ip = ip,
                            port = port,
                            avgRttMs = probe.avgRttMs,
                            avgJitterMs = probe.avgJitterMs,
                            lossPercent = probe.lossPercent,
                            trustScore = trustScore,
                            score = score,
                            method = probe.method,
                        )
                    }
                }
            }.awaitAll()
        }

        val now = System.currentTimeMillis()
        val entities = scanned.map { item ->
            RouteScoreEntity(
                endpoint = item.endpoint,
                networkKey = networkKey,
                hourBucket = hourBucket,
                trustScore = item.trustScore,
                avgRttMs = item.avgRttMs,
                avgJitterMs = item.avgJitterMs,
                lossPercent = item.lossPercent,
                lastTestedAt = now,
            )
        }
        routeScoreDao.upsertAll(entities)

        scanned
            .sortedBy { it.score }
            .take(topCount)
    }

    suspend fun probeHost(ip: String): ProbeResult = withContext(Dispatchers.IO) {
        val icmpResult = runIcmpProbe(ip)
        if (icmpResult != null && icmpResult.lossPercent < 100.0) {
            return@withContext icmpResult
        }
        runTcpFallbackProbe(ip)
    }

    suspend fun raceDnsServers(domain: String = DNS_RACE_DOMAIN): List<DnsRaceResult> =
        withContext(Dispatchers.IO) {
            coroutineScope {
                DNS_CANDIDATES.map { (name, serverIp) ->
                    async(Dispatchers.IO) {
                        probeDnsUdp(name = name, serverIp = serverIp, domain = domain)
                    }
                }.awaitAll().sortedWith(
                    compareByDescending<DnsRaceResult> { it.reachable }
                        .thenBy { it.rttMs },
                )
            }
        }

    private fun runIcmpProbe(ip: String): ProbeResult? {
        var process: Process? = null
        return try {
            process = ProcessBuilder(
                "/system/bin/ping",
                "-c",
                PROBE_COUNT.toString(),
                "-i",
                "0.2",
                "-W",
                "1",
                "-w",
                "3",
                ip,
            ).redirectErrorStream(true).start()

            val output = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor(4L, java.util.concurrent.TimeUnit.SECONDS)

            val rtts = PING_TIME_REGEX.findAll(output)
                .mapNotNull { it.groupValues[1].toDoubleOrNull() }
                .toList()

            if (rtts.isEmpty()) {
                return null
            }

            val lossPercent = ((PROBE_COUNT - rtts.size).coerceAtLeast(0).toDouble() / PROBE_COUNT) * 100.0
            val avgRtt = rtts.average()
            val jitter = computeMeanAbsoluteDeviation(rtts, avgRtt)
            ProbeResult(
                host = ip,
                avgRttMs = avgRtt,
                avgJitterMs = jitter,
                lossPercent = lossPercent,
                method = ProbeMethod.ICMP,
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { process?.destroyForcibly() }
        }
    }

    private fun runTcpFallbackProbe(ip: String): ProbeResult {
        val rtts = mutableListOf<Double>()
        var failures = 0

        repeat(PROBE_COUNT) {
            val socket = Socket()
            val startNanos = System.nanoTime()
            try {
                socket.connect(InetSocketAddress(ip, TCP_FALLBACK_PORT), TCP_TIMEOUT_MS)
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0
                rtts += elapsedMs
            } catch (_: Exception) {
                failures++
            } finally {
                runCatching { socket.close() }
            }
        }

        val lossPercent = (failures.toDouble() / PROBE_COUNT) * 100.0
        if (rtts.isEmpty()) {
            return ProbeResult(
                host = ip,
                avgRttMs = UNREACHABLE_RTT_MS,
                avgJitterMs = UNREACHABLE_JITTER_MS,
                lossPercent = 100.0,
                method = ProbeMethod.TCP_443,
            )
        }

        val avgRtt = rtts.average()
        val jitter = computeMeanAbsoluteDeviation(rtts, avgRtt)
        return ProbeResult(
            host = ip,
            avgRttMs = avgRtt,
            avgJitterMs = jitter,
            lossPercent = lossPercent,
            method = ProbeMethod.TCP_443,
        )
    }

    private fun probeDnsUdp(name: String, serverIp: String, domain: String): DnsRaceResult {
        val txId = Random.nextInt(1, 0xFFFF)
        val query = buildDnsQueryPacket(domain = domain, transactionId = txId)
        val receiveBuffer = ByteArray(512)

        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = DNS_TIMEOUT_MS
                val address = InetAddress.getByName(serverIp)
                val sendPacket = DatagramPacket(query, query.size, address, DNS_PORT)
                val receivePacket = DatagramPacket(receiveBuffer, receiveBuffer.size)

                val startNanos = System.nanoTime()
                socket.send(sendPacket)
                socket.receive(receivePacket)
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0

                val respTxId = if (receivePacket.length >= 2) {
                    ((receiveBuffer[0].toInt() and 0xFF) shl 8) or (receiveBuffer[1].toInt() and 0xFF)
                } else {
                    -1
                }
                val valid = receivePacket.length >= 12 && respTxId == txId
                DnsRaceResult(
                    name = name,
                    serverIp = serverIp,
                    rttMs = if (valid) elapsedMs else UNREACHABLE_RTT_MS,
                    reachable = valid,
                )
            }
        } catch (_: Exception) {
            DnsRaceResult(
                name = name,
                serverIp = serverIp,
                rttMs = UNREACHABLE_RTT_MS,
                reachable = false,
            )
        }
    }

    companion object {
        const val MAX_CONCURRENT_PROBES = 8
        const val PROBE_COUNT = 4
        const val DEFAULT_TRUST_SCORE = 100
        const val TCP_FALLBACK_PORT = 443
        const val TCP_TIMEOUT_MS = 1000
        const val DNS_PORT = 53
        const val DNS_TIMEOUT_MS = 1500
        const val DNS_RACE_DOMAIN = "activision.com"
        const val UNREACHABLE_RTT_MS = 999.0
        const val UNREACHABLE_JITTER_MS = 250.0

        private val PING_TIME_REGEX = Regex("""time=([0-9]+(?:\.[0-9]+)?)\s*ms""")

        val WARP_SUBNET_PREFIXES = listOf(
            "162.159.192",
            "162.159.193",
            "162.159.195",
            "188.114.96",
            "188.114.97",
        )

        val CANDIDATE_UDP_PORTS = listOf(2408, 500, 1701, 4500)

        val DNS_CANDIDATES = listOf(
            "Cloudflare" to "1.1.1.1",
            "Google" to "8.8.8.8",
            "Quad9" to "9.9.9.9",
        )

        fun sampleCandidateEndpoints(random: Random = Random.Default): List<Pair<String, Int>> {
            val results = mutableListOf<Pair<String, Int>>()
            var portIndex = 0
            for (prefix in WARP_SUBNET_PREFIXES) {
                val chosenOctets = mutableSetOf<Int>()
                while (chosenOctets.size < 5) {
                    chosenOctets += random.nextInt(1, 255)
                }
                for (octet in chosenOctets) {
                    val port = CANDIDATE_UDP_PORTS[portIndex % CANDIDATE_UDP_PORTS.size]
                    portIndex++
                    results += "$prefix.$octet" to port
                }
            }
            return results
        }

        fun computeEndpointScore(
            avgRttMs: Double,
            avgJitterMs: Double,
            lossPercent: Double,
            historicalTrustScore: Int,
        ): Double {
            val clampedTrust = historicalTrustScore.coerceIn(0, 100)
            return avgRttMs + (2.5 * avgJitterMs) + (120.0 * lossPercent) - (0.3 * clampedTrust)
        }

        fun computeMeanAbsoluteDeviation(samples: List<Double>, mean: Double = samples.average()): Double {
            if (samples.size <= 1) return 0.0
            return samples.sumOf { abs(it - mean) } / samples.size
        }

        /**
         * Builds a minimal RFC 1035 DNS A-record query packet (standard query, RD=1, QTYPE=A, QCLASS=IN).
         */
        fun buildDnsQueryPacket(domain: String, transactionId: Int): ByteArray {
            val out = ByteArrayOutputStream(64)

            // Header (12 bytes)
            out.write((transactionId ushr 8) and 0xFF)
            out.write(transactionId and 0xFF)
            out.write(0x01) // Flags high byte: QR=0, Opcode=0, AA=0, TC=0, RD=1
            out.write(0x00) // Flags low byte: RA=0, Z=0, RCODE=0
            out.write(0x00)
            out.write(0x01) // QDCOUNT = 1
            out.write(0x00)
            out.write(0x00) // ANCOUNT = 0
            out.write(0x00)
            out.write(0x00) // NSCOUNT = 0
            out.write(0x00)
            out.write(0x00) // ARCOUNT = 0

            // Question QNAME
            val labels = domain.trim().trimEnd('.').split('.')
            for (label in labels) {
                if (label.isEmpty()) continue
                val bytes = label.toByteArray(Charsets.US_ASCII)
                require(bytes.size <= 63) { "DNS label exceeds 63 bytes: $label" }
                out.write(bytes.size)
                out.write(bytes)
            }
            out.write(0x00) // Root terminator

            // QTYPE = A (0x0001)
            out.write(0x00)
            out.write(0x01)

            // QCLASS = IN (0x0001)
            out.write(0x00)
            out.write(0x01)

            return out.toByteArray()
        }

        fun currentHourBucket(): Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY).coerceIn(0, 23)

        fun resolveNetworkKey(context: Context): String {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return "unknown"
            val activeNetwork = cm.activeNetwork ?: return "offline"
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return "unknown"

            return when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                    "wifi"
                }
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                    val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                    val carrier = tm?.networkOperatorName
                        ?.trim()
                        ?.lowercase()
                        ?.replace(Regex("[^a-z0-9_-]"), "_")
                        ?.takeIf { it.isNotBlank() }
                        ?: "cellular"
                    "cell:$carrier"
                }
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        }
    }
}
