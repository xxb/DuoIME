// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.online

import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceEndpointPolicyAndWavTest {

    private fun ipv4(a: Int, b: Int, c: Int, d: Int): String = listOf(a, b, c, d).joinToString(".")

    private fun ipv6(vararg parts: String): String = parts.joinToString(":")

    private fun withCreds(scheme: String, creds: String, hostAndPath: String): String = "$scheme://$creds@$hostAndPath"

    @Test
    fun policyEnforcesHttpsDefaultAndLocalNetworkOnlyHttpOptIn() {
        assertTrue(VoiceEndpointPolicy.validateBaseUrl("https://api.openai.com/v1") is VoiceEndpointValidation.Valid)
        assertTrue(VoiceEndpointPolicy.validateBaseUrl("http://127.0.0.1:8000/v1") is VoiceEndpointValidation.Invalid)

        val allowedLanUrls = listOf(
            "http://localhost:8000/v1",
            "http://127.0.0.1:8000/v1",
            "http://${ipv4(10, 0, 0, 42)}:8080/v1",
            "http://${ipv4(172, 16, 5, 9)}/v1",
            "http://${ipv4(172, 31, 255, 1)}/v1",
            "http://${ipv4(192, 168, 1, 100)}:8000/v1",
            "http://${ipv4(100, 64, 0, 1)}:8000/v1",
            "http://${ipv4(100, 127, 255, 254)}:8000/v1",
            "http://local-box.local:8080/v1",
            "http://[::1]:8000/v1",
            "http://[${ipv6("fd12", "3456", "789a", "", "1")}]:8000/v1",
            "http://[${ipv6("fe80", "", "1")}]:8000/v1",
            "http://[${ipv6("", "", "ffff", ipv4(192, 168, 1, 10))}]:8000/v1"
        )
        for (url in allowedLanUrls) {
            val res = VoiceEndpointPolicy.validateBaseUrl(url, allowLocalHttp = true)
            assertTrue("Expected LAN HTTP allowed for $url, got $res", res is VoiceEndpointValidation.Valid)
            assertTrue((res as VoiceEndpointValidation.Valid).isCleartextHttp)
        }

        val blockedUrls = listOf(
            "http://api.openai.com/v1",
            "http://${ipv4(8, 8, 8, 8)}/v1",
            "http://${ipv4(172, 32, 0, 1)}/v1",
            "http://${ipv4(100, 128, 0, 1)}/v1",
            "http://${ipv4(169, 254, 169, 254)}/latest",
            "http://.local:8000/v1",
            "http://.localhost:8000/v1",
            "http://foo..local:8000/v1",
            "ftp://${ipv4(192, 168, 1, 1)}/file",
            "file:///etc/passwd",
            withCreds("https", "demo:secret", "api.openai.com/v1"),
            withCreds("http", "demo:pass", "127.0.0.1:8000/v1"),
            "https://api.openai.com/v1?foo=bar"
        )
        for (url in blockedUrls) {
            val res = VoiceEndpointPolicy.validateBaseUrl(url, allowLocalHttp = true)
            assertTrue("Expected blocked URL for $url, got $res", res is VoiceEndpointValidation.Invalid)
        }

        // Degenerate local hostnames and malformed/public IPv6 literals must be rejected directly
        assertFalse(VoiceEndpointPolicy.isLocalNetworkHost(".local"))
        assertFalse(VoiceEndpointPolicy.isLocalNetworkHost(".localhost"))
        assertFalse(VoiceEndpointPolicy.isLocalNetworkHost("foo..local"))
        assertFalse(VoiceEndpointPolicy.isLocalNetworkHost("fe80::1::2"))
        assertFalse(VoiceEndpointPolicy.isLocalNetworkHost(ipv6("", "", "ffff", ipv4(8, 8, 8, 8))))

        // Resolved IP verification blocks .local hostname resolving to a public IP (DNS rebinding)
        // and pins verified local IPv4 / IPv6 addresses to eliminate a second DNS lookup (TOCTOU)
        val publicAddr = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val localAddr = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val rfc1918Addr = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 50))
        val ulaIpv6Addr = InetAddress.getByAddress(
            byteArrayOf(0xFD.toByte(), 0x12, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)
        )
        assertNotNull(
            VoiceEndpointPolicy.verifyResolvedLocalHttpHost("sneaky.local") { arrayOf(localAddr, publicAddr) }
        )
        assertNull(
            VoiceEndpointPolicy.verifyResolvedLocalHttpHost("box.local") { arrayOf(localAddr, rfc1918Addr) }
        )

        val pinnedV4 = VoiceEndpointPolicy.resolveAndPinLocalHttpUri(
            URI("http://box.local:8080/v1/audio/transcriptions?fmt=json")
        ) { arrayOf(rfc1918Addr) }
        assertTrue("Expected IPv4 pinned URI, got $pinnedV4", pinnedV4 is LocalHttpResolution.Verified)
        val v4 = pinnedV4 as LocalHttpResolution.Verified
        assertEquals(
            "http://${ipv4(192, 168, 1, 50)}:8080/v1/audio/transcriptions?fmt=json",
            v4.pinnedUri.toASCIIString()
        )
        assertEquals("box.local:8080", v4.hostHeader)

        val pinnedV6 = VoiceEndpointPolicy.resolveAndPinLocalHttpUri(
            URI("http://v6box.local:9000/v1/models")
        ) { arrayOf(ulaIpv6Addr) }
        assertTrue("Expected IPv6 pinned URI, got $pinnedV6", pinnedV6 is LocalHttpResolution.Verified)
        val v6 = pinnedV6 as LocalHttpResolution.Verified
        assertTrue(v6.pinnedUri.host!!.startsWith("[") && v6.pinnedUri.host!!.endsWith("]"))
        assertEquals(9000, v6.pinnedUri.port)
        assertEquals("/v1/models", v6.pinnedUri.rawPath)
        assertEquals("v6box.local:9000", v6.hostHeader)

        val blockedMixed = VoiceEndpointPolicy.resolveAndPinLocalHttpUri(
            URI("http://rebind.local:8000/v1")
        ) { arrayOf(localAddr, publicAddr) }
        assertTrue("Mixed local+public DNS resolution must be blocked", blockedMixed is LocalHttpResolution.Blocked)

        // HTTPS -> HTTP downgrade redirect MUST be rejected even when allowLocalHttp = true
        val downgrade = VoiceEndpointPolicy.resolveRedirectTarget(
            currentUri = URI("https://api.openai.com/v1/audio/transcriptions"),
            locationHeader = "http://127.0.0.1:8000/v1/audio/transcriptions",
            allowLocalHttp = true
        )
        assertTrue(
            "Expected HTTPS->HTTP downgrade blocked, got $downgrade",
            downgrade is VoiceEndpointValidation.Invalid
        )
    }

    @Test
    fun sameOriginChecksSchemeHostAndEffectivePort() {
        assertTrue(
            VoiceEndpointPolicy.sameOrigin(
                URI("https://api.openai.com/v1/audio"),
                URI("https://api.openai.com:443/v2/audio")
            )
        )
        assertFalse(
            VoiceEndpointPolicy.sameOrigin(
                URI("https://api.openai.com/v1"),
                URI("https://cdn.other.example/v1")
            )
        )
        assertFalse(
            VoiceEndpointPolicy.sameOrigin(
                URI("http://127.0.0.1:8000/v1"),
                URI("http://127.0.0.1:8001/v1")
            )
        )
        assertFalse(
            VoiceEndpointPolicy.sameOrigin(
                URI("https://127.0.0.1/v1"),
                URI("http://127.0.0.1/v1")
            )
        )
    }

    @Test
    fun wavEncoderProducesValid44ByteRiffWaveHeaderAndLittleEndianPcm16() {
        val pcm = shortArrayOf(0, 1000, -1000, Short.MAX_VALUE, Short.MIN_VALUE)
        val wav = WavEncoder.encodePcm16Mono(pcm, sampleRateHz = 16_000)

        assertEquals(44 + pcm.size * 2, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size * 2, bb.getInt(4))
        assertEquals(16, bb.getInt(16))
        assertEquals(1.toShort(), bb.getShort(20)) // PCM
        assertEquals(1.toShort(), bb.getShort(22)) // mono
        assertEquals(16_000, bb.getInt(24))
        assertEquals(32_000, bb.getInt(28))
        assertEquals(2.toShort(), bb.getShort(32))
        assertEquals(16.toShort(), bb.getShort(34))
        assertEquals(pcm.size * 2, bb.getInt(40))

        for (i in pcm.indices) {
            assertEquals(pcm[i], bb.getShort(44 + i * 2))
        }
    }
}
