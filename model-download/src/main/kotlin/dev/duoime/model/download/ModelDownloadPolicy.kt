// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.model.download

import java.net.URI

/**
 * Outcome of validating a model artifact download or redirect URL.
 */
public sealed interface ModelDownloadUrlValidation {
    public data class Valid(public val uri: URI) : ModelDownloadUrlValidation

    public data class Invalid(public val reason: String) : ModelDownloadUrlValidation
}

/**
 * Strict HTTPS-only URL & redirect policy for verified model downloads.
 *
 * Cleartext `http://` is ALWAYS forbidden in production. Only internal test hooks may opt into
 * loopback `http://127.0.0.1` / `http://localhost` for local `HttpServer` verification.
 */
public object ModelDownloadPolicy {
    private const val MAX_URL_LENGTH: Int = 2_048
    private const val MAX_PORT: Int = 65_535

    public fun validateUrl(rawUrl: String): ModelDownloadUrlValidation =
        validateUrlInternal(rawUrl, allowLocalHttpForTesting = false)

    public fun resolveRedirect(currentUri: URI, locationHeader: String): ModelDownloadUrlValidation =
        resolveRedirectInternal(currentUri, locationHeader, allowLocalHttpForTesting = false)

    internal fun validateUrlInternal(
        rawUrl: String,
        allowLocalHttpForTesting: Boolean = false
    ): ModelDownloadUrlValidation {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ModelDownloadUrlValidation.Invalid("URL is blank")
        if (trimmed.length > MAX_URL_LENGTH) return ModelDownloadUrlValidation.Invalid("URL exceeds max length")
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) {
            return ModelDownloadUrlValidation.Invalid("URL contains control characters")
        }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return ModelDownloadUrlValidation.Invalid("Malformed URL")
        }
        return validateParsedUri(uri, allowLocalHttpForTesting)
    }

    internal fun resolveRedirectInternal(
        currentUri: URI,
        locationHeader: String,
        allowLocalHttpForTesting: Boolean = false
    ): ModelDownloadUrlValidation {
        val loc = locationHeader.trim()
        if (loc.isEmpty()) return ModelDownloadUrlValidation.Invalid("Empty redirect Location header")
        val resolved = try {
            currentUri.resolve(loc)
        } catch (_: Exception) {
            return ModelDownloadUrlValidation.Invalid("Malformed redirect Location header")
        }
        // Never downgrade an HTTPS request to cleartext HTTP even in test mode.
        val allowHttp = allowLocalHttpForTesting && currentUri.scheme.equals("http", ignoreCase = true)
        return validateParsedUri(resolved, allowHttp)
    }

    private fun validateParsedUri(uri: URI, allowLocalHttpForTesting: Boolean): ModelDownloadUrlValidation {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            return ModelDownloadUrlValidation.Invalid("Only HTTPS URLs are allowed for model downloads")
        }
        if (uri.userInfo != null || uri.rawUserInfo != null) {
            return ModelDownloadUrlValidation.Invalid("Embedded URL credentials are forbidden")
        }
        val host = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase().orEmpty()
        if (host.isEmpty()) return ModelDownloadUrlValidation.Invalid("URL is missing a host")
        if (uri.port != -1 && uri.port !in 1..MAX_PORT) {
            return ModelDownloadUrlValidation.Invalid("URL port is out of range")
        }
        if (scheme == "http") {
            val isLoopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
            if (!allowLocalHttpForTesting || !isLoopback) {
                return ModelDownloadUrlValidation.Invalid(
                    "Cleartext HTTP is blocked for model downloads (HTTPS required)"
                )
            }
        }
        return ModelDownloadUrlValidation.Valid(uri)
    }
}
