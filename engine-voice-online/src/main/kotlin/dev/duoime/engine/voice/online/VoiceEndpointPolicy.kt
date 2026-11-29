// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.online

import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/**
 * Outcome of validating a user-configured or redirected HTTP(S) voice endpoint URL.
 */
public sealed interface VoiceEndpointValidation {
    public data class Valid(
        public val uri: URI,
        public val isCleartextHttp: Boolean
    ) : VoiceEndpointValidation

    public data class Invalid(public val reason: String) : VoiceEndpointValidation
}

/**
 * Fail-closed URL policy governing all network requests in `:engine-voice-online`:
 *
 * - Default mode (`allowLocalHttp = false`): permits **`https://` ONLY**.
 * - Opt-in LAN mode (`allowLocalHttp = true`): permits `http://` ONLY for loopback (`localhost`,
 *   IPv4 loopback /8, `::1`), RFC1918 private networks (Class A /8, Class B /12, Class C /16),
 *   RFC6598 Tailscale CGNAT (/10), `.local` mDNS hosts, and IPv6 ULA (`0xFC/7`) / link-local
 *   (`0xFE80/10`). Public `http://` hosts are ALWAYS rejected.
 * - Rejects non-HTTP(S) schemes, missing hosts, invalid ports, and embedded credentials
 *   (`user:pass@host`) unconditionally.
 * - Never performs DNS lookups during host classification (literal IP/suffix checks only).
 */
public object VoiceEndpointPolicy {
    private const val MAX_URL_LENGTH: Int = 2_048
    private const val MAX_PORT: Int = 65_535
    private const val HTTP_DEFAULT_PORT: Int = 80
    private const val HTTPS_DEFAULT_PORT: Int = 443
    private val IPV6_LITERAL_REGEX: Regex = Regex("""^[0-9a-fA-F:.]+$""")

    public fun validateBaseUrl(rawUrl: String, allowLocalHttp: Boolean = false): VoiceEndpointValidation {
        val result = validateRequestUrl(rawUrl, allowLocalHttp)
        if (result !is VoiceEndpointValidation.Valid) return result
        if (result.uri.rawQuery != null || result.uri.rawFragment != null) {
            return VoiceEndpointValidation.Invalid("Base URL must not include query or fragment")
        }
        return result
    }

    public fun validateRequestUrl(rawUrl: String, allowLocalHttp: Boolean = false): VoiceEndpointValidation {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return VoiceEndpointValidation.Invalid("URL is blank")
        if (trimmed.length > MAX_URL_LENGTH) return VoiceEndpointValidation.Invalid("URL exceeds max length")
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) {
            return VoiceEndpointValidation.Invalid("URL contains control characters")
        }

        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return VoiceEndpointValidation.Invalid("Malformed URL")
        }
        return validateParsedUri(uri, allowLocalHttp)
    }

    public fun resolveApiEndpoint(
        baseUrl: String,
        relativePath: String,
        allowLocalHttp: Boolean = false
    ): VoiceEndpointValidation {
        val base = validateBaseUrl(baseUrl, allowLocalHttp)
        if (base !is VoiceEndpointValidation.Valid) return base
        val cleanBase = base.uri.toASCIIString().trimEnd('/')
        val cleanRel = relativePath.trim().trimStart('/')
        if (cleanRel.isEmpty()) return base
        return validateRequestUrl("$cleanBase/$cleanRel", allowLocalHttp)
    }

    /**
     * Resolves an HTTP `Location` redirect header relative to [currentUri] and validates the
     * target against [allowLocalHttp]. Never permits downgrading an `https://` origin to
     * cleartext `http://`, even when [allowLocalHttp] is enabled.
     */
    public fun resolveRedirectTarget(
        currentUri: URI,
        locationHeader: String,
        allowLocalHttp: Boolean
    ): VoiceEndpointValidation {
        val loc = locationHeader.trim()
        if (loc.isEmpty()) return VoiceEndpointValidation.Invalid("Empty redirect Location header")
        val resolved = try {
            currentUri.resolve(loc)
        } catch (_: Exception) {
            return VoiceEndpointValidation.Invalid("Malformed redirect Location header")
        }
        val effectiveAllowLocalHttp = allowLocalHttp && currentUri.scheme.equals("http", ignoreCase = true)
        return validateParsedUri(resolved, effectiveAllowLocalHttp)
    }

    /**
     * Returns `true` iff [a] and [b] share the exact same scheme, host, and effective port
     * (used to prevent forwarding `Authorization` headers across redirect origin changes).
     */
    public fun sameOrigin(a: URI, b: URI): Boolean {
        val schemeA = a.scheme?.lowercase() ?: return false
        val schemeB = b.scheme?.lowercase() ?: return false
        val hostA = normalizeHost(a.host ?: return false)
        val hostB = normalizeHost(b.host ?: return false)
        return schemeA == schemeB && hostA == hostB && effectivePort(a) == effectivePort(b)
    }

    public fun isLocalNetworkHost(rawHost: String): Boolean {
        val host = normalizeHost(rawHost)
        if (host.isEmpty()) return false
        if (host == "localhost" || hasValidLocalSuffix(host, ".localhost") || hasValidLocalSuffix(host, ".local")) {
            return true
        }
        val ipv4 = parseIpv4OctetsOrNull(host)
        if (ipv4 != null) return isLocalIpv4(ipv4)
        if (host.contains(':')) return isLocalIpv6Literal(host)
        return false
    }

    private fun hasValidLocalSuffix(host: String, suffix: String): Boolean = host.endsWith(suffix) &&
        host.length > suffix.length &&
        !host.startsWith('.') &&
        !host.contains("..")

    private fun validateParsedUri(uri: URI, allowLocalHttp: Boolean): VoiceEndpointValidation {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return VoiceEndpointValidation.Invalid("Only HTTPS (or opt-in local HTTP) URLs are supported")
        }
        if (uri.userInfo != null || uri.rawUserInfo != null) {
            return VoiceEndpointValidation.Invalid("Embedded URL credentials are forbidden")
        }
        val host = uri.host?.trim().orEmpty()
        if (host.isEmpty()) {
            return VoiceEndpointValidation.Invalid("URL is missing a host")
        }
        if (uri.port != -1 && uri.port !in 1..MAX_PORT) {
            return VoiceEndpointValidation.Invalid("URL port is out of range")
        }
        val isHttp = scheme == "http"
        if (isHttp && (!allowLocalHttp || !isLocalNetworkHost(host))) {
            return VoiceEndpointValidation.Invalid(
                if (allowLocalHttp) {
                    "Cleartext HTTP is blocked for public host '$host' (HTTPS required)"
                } else {
                    "HTTPS is required (enable local-network HTTP for LAN / Tailscale hosts)"
                }
            )
        }
        return VoiceEndpointValidation.Valid(uri = uri, isCleartextHttp = isHttp)
    }

    private fun effectivePort(uri: URI): Int {
        if (uri.port > 0) return uri.port
        return when (uri.scheme?.lowercase()) {
            "http" -> HTTP_DEFAULT_PORT
            "https" -> HTTPS_DEFAULT_PORT
            else -> -1
        }
    }

    private fun normalizeHost(rawHost: String): String {
        val stripped = rawHost.trim().removePrefix("[").removeSuffix("]").trimEnd('.')
        return stripped.lowercase()
    }

    private fun parseIpv4OctetsOrNull(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val v = part.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            octets[i] = v
        }
        return octets
    }

    private fun isLocalIpv4(octets: IntArray): Boolean {
        val a = octets[0]
        val b = octets[1]
        return when {
            a == 127 -> true // IPv4 loopback /8
            a == 10 -> true // RFC1918 Class A /8
            a == 172 && b in 16..31 -> true // RFC1918 Class B /12
            a == 192 && b == 168 -> true // RFC1918 Class C /16
            a == 100 && b in 64..127 -> true // RFC6598 Tailscale CGNAT /10
            else -> false
        }
    }

    private fun isLocalIpv6Literal(host: String): Boolean {
        val withoutZone = host.substringBefore('%')
        if (!IPV6_LITERAL_REGEX.matches(withoutZone)) return false
        val addr = runCatching { InetAddress.getByName("[$withoutZone]") }.getOrNull() ?: return false
        val bytes = addr.address
        if (bytes.size == 4) {
            // IPv4-mapped IPv6 address decoded by InetAddress to 4-byte IPv4 octets
            val octets = IntArray(4) { idx -> bytes[idx].toInt() and 0xFF }
            return isLocalIpv4(octets)
        }
        if (addr !is Inet6Address || bytes.size != 16) return false
        if (addr.isLoopbackAddress) return true
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val isUla = (b0 and 0xFE) == 0xFC // Unique Local Address (RFC4193)
        val isLinkLocal = b0 == 0xFE && (b1 and 0xC0) == 0x80 // Link-Local Unicast (RFC4291)
        return isUla || isLinkLocal
    }
}
