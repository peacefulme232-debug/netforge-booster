package com.netforge.booster

import com.netforge.booster.net.EndpointScanner
import com.netforge.booster.net.WarpAccountManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetForgePhase2UnitTest {

    @Test
    fun endpointScoringFormula_computesExpectedScoreAndRanksCleanerRoutesFirst() {
        // score = avgRttMs + (2.5 * avgJitterMs) + (120.0 * lossPercent) - (0.3 * historicalTrustScore)
        val cleanScore = EndpointScanner.computeEndpointScore(
            avgRttMs = 24.0,
            avgJitterMs = 2.0,
            lossPercent = 0.0,
            historicalTrustScore = 100,
        )
        // 24.0 + 5.0 + 0.0 - 30.0 = -1.0
        assertEquals(-1.0, cleanScore, 0.0001)

        val jitteryScore = EndpointScanner.computeEndpointScore(
            avgRttMs = 20.0,
            avgJitterMs = 15.0,
            lossPercent = 0.0,
            historicalTrustScore = 100,
        )
        // 20.0 + 37.5 + 0.0 - 30.0 = 27.5
        assertEquals(27.5, jitteryScore, 0.0001)

        val lossyScore = EndpointScanner.computeEndpointScore(
            avgRttMs = 18.0,
            avgJitterMs = 1.0,
            lossPercent = 25.0,
            historicalTrustScore = 80,
        )
        // 18.0 + 2.5 + 3000.0 - 24.0 = 2996.5
        assertEquals(2996.5, lossyScore, 0.0001)

        assertTrue(cleanScore < jitteryScore)
        assertTrue(jitteryScore < lossyScore)
    }

    @Test
    fun endpointSampler_samples25EndpointsEvenlyAcrossFiveSubnets() {
        val samples = EndpointScanner.sampleCandidateEndpoints()
        assertEquals(25, samples.size)

        for (prefix in EndpointScanner.WARP_SUBNET_PREFIXES) {
            val count = samples.count { (ip, _) -> ip.startsWith("$prefix.") }
            assertEquals("Expected 5 hosts in $prefix.0/24", 5, count)
        }

        val allowedPorts = EndpointScanner.CANDIDATE_UDP_PORTS.toSet()
        assertTrue(samples.all { (_, port) -> port in allowedPorts })
    }

    @Test
    fun dnsQueryPacketBuilder_encodesValidRfc1035ARecordQuery() {
        val txId = 0x4A2F
        val packet = EndpointScanner.buildDnsQueryPacket("activision.com", txId)

        // Header: 12 bytes
        // QNAME: [10]activision[3]com[0] = 1 + 10 + 1 + 3 + 1 = 16 bytes
        // QTYPE (2) + QCLASS (2) = 4 bytes -> Total = 32 bytes
        assertEquals(32, packet.size)

        // Transaction ID
        assertEquals(0x4A, packet[0].toInt() and 0xFF)
        assertEquals(0x2F, packet[1].toInt() and 0xFF)
        // Flags: RD = 1 (0x0100)
        assertEquals(0x01, packet[2].toInt() and 0xFF)
        assertEquals(0x00, packet[3].toInt() and 0xFF)
        // QDCOUNT = 1
        assertEquals(0x00, packet[4].toInt() and 0xFF)
        assertEquals(0x01, packet[5].toInt() and 0xFF)

        // First label length = 10 ("activision")
        assertEquals(10, packet[12].toInt() and 0xFF)
        assertEquals("activision", String(packet, 13, 10, Charsets.US_ASCII))
        // Second label length = 3 ("com")
        assertEquals(3, packet[23].toInt() and 0xFF)
        assertEquals("com", String(packet, 24, 3, Charsets.US_ASCII))
        // Root null terminator
        assertEquals(0, packet[27].toInt() and 0xFF)

        // QTYPE = A (1), QCLASS = IN (1)
        assertEquals(0x00, packet[28].toInt() and 0xFF)
        assertEquals(0x01, packet[29].toInt() and 0xFF)
        assertEquals(0x00, packet[30].toInt() and 0xFF)
        assertEquals(0x01, packet[31].toInt() and 0xFF)
    }

    @Test
    fun warpRegistrationJsonParser_extractsProfileFieldsAndIgnoresUnknownKeys() {
        val sampleResponse = """
            {
              "id": "warp-device-123",
              "token": "secret-token-abc",
              "account": { "account_type": "free", "warp_plus": false },
              "config": {
                "client_id": "base64clientid==",
                "peers": [
                  {
                    "public_key": "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=",
                    "endpoint": {
                      "v4": "162.159.192.1:2408",
                      "v6": "[2606:4700:d0::a29f:c001]:2408",
                      "host": "engage.cloudflareclient.com:2408"
                    }
                  }
                ],
                "interface": {
                  "addresses": {
                    "v4": "172.16.0.2/32",
                    "v6": "2606:4700:110:8a36::2/128"
                  }
                }
              }
            }
        """.trimIndent()

        val profile = WarpAccountManager.parseWarpRegistrationJson(
            jsonString = sampleResponse,
            privateKey = "priv-key-base64",
            publicKey = "pub-key-base64",
        )

        assertEquals("warp-device-123", profile.accountId)
        assertEquals("secret-token-abc", profile.accessToken)
        assertEquals("priv-key-base64", profile.privateKey)
        assertEquals("pub-key-base64", profile.publicKey)
        assertEquals("172.16.0.2", profile.clientV4)
        assertEquals("2606:4700:110:8a36::2", profile.clientV6)
        assertEquals("bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=", profile.peerPublicKey)
        assertEquals("engage.cloudflareclient.com", profile.defaultEndpointHost)
        assertEquals(2408, profile.defaultEndpointPort)
    }
}
