package com.openminis.app.browser

import java.net.URI

/**
 * [fix34] Pure matching logic for the Google-auth domain lists — no Android
 * dependencies, identical to the verified isolated probe
 * `scripts/collab/probes/p34-google-auth-hosts.kt` (46/46 assertions).
 *
 * Semantics (DECISIONS D8):
 *  1. Effective list = built-in defaults ∪ user custom entries. Custom
 *     entries can only ADD hosts, never remove a default — a mistyped list
 *     must not break Google OAuth (the TLS-reset failure fix25 fixed).
 *  2. Custom input is free text: comma/semicolon/whitespace/newline
 *     separated; whole URLs, `*.` prefixes, ports, paths and trailing dots
 *     are normalized away.
 *  3. Matching is the long-standing rule: host == entry, or host ends with
 *     ".entry" (subdomains match).
 *
 * Guardrails (found by probe round p34x, do not remove):
 *  - Entries must contain a dot. A single label like "com" would suffix-match
 *    every .com site into the auth path.
 *  - ASCII only. URI.host returns punycode (xn--…), so a raw non-ASCII entry
 *    would silently never match.
 */
object GoogleAuthHosts {
    val DEFAULT_HOSTS = listOf(
        "accounts.google.com",
        "signin.google.com",
        "myaccount.google.com",
        "oauth2.googleapis.com",
        "accounts.youtube.com",
        // [fix26] The OAuth dance hops across these too (consent screens,
        // JS/CSS origins, recaptcha). All Google-owned, all refused by the
        // same TLS reset on a direct connection.
        "www.google.com",
        "ssl.google.com",
        "www.gstatic.com",
        "www.recaptcha.net",
        "clients2.google.com",
        "play.google.com",
    )

    /** Normalize one entry; null when invalid. */
    fun normalizeEntry(raw: String?): String? {
        var s = raw?.trim()?.lowercase() ?: return null
        if (s.isEmpty()) return null
        // A pasted URL contributes only its host part.
        val scheme = s.indexOf("://")
        if (scheme >= 0) s = s.substring(scheme + 3)
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        s = s.substringBefore(':') // drop port
        if (s.startsWith("*.")) s = s.substring(2)
        s = s.trim('.') // leading dot / FQDN trailing dot
        if (s.isEmpty() || s.contains(' ') || s.contains("..")) return null
        // Guardrail 1: at least two labels (see class doc).
        if (!s.contains('.')) return null
        // Guardrail 2: ASCII only (see class doc).
        if (s.any { it.code > 127 }) return null
        val labels = s.split('.')
        if (labels.any {
                it.isEmpty() || !it.all { c -> c.isLetterOrDigit() || c == '-' } ||
                    it.startsWith('-') || it.endsWith('-')
            }
        ) return null
        return s
    }

    /** Free text -> normalized list (deduped, order preserved). */
    fun parseCustom(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',', ';', ' ', '\t', '\n', '\r')
            .mapNotNull { normalizeEntry(it) }
            .distinct()
    }

    /** Effective list = defaults ∪ custom (deduped, order preserved). */
    fun effectiveHosts(customRaw: String?): List<String> =
        (DEFAULT_HOSTS + parseCustom(customRaw)).distinct()

    /** Host of [url], normalized; null when unparseable. Bare hosts accepted. */
    fun extractHost(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val byUri = runCatching { URI(url.trim()).host }.getOrNull()
        return normalizeEntry(byUri ?: url)
    }

    fun hostMatches(host: String, hosts: List<String>): Boolean =
        hosts.any { host == it || host.endsWith(".$it") }

    /** True when [url]'s host is on the effective list for [customRaw]. */
    fun isAuthUrl(url: String?, customRaw: String?): Boolean {
        val host = extractHost(url) ?: return false
        return hostMatches(host, effectiveHosts(customRaw))
    }
}
