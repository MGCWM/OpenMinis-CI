package com.openminis.app.network

import android.webkit.HttpAuthHandler
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.openminis.app.logging.AppLogger
import java.util.concurrent.Executor

/**
 * [T-net-android-phase3] The "Browser" scope for the app's WebViews, via
 * androidx.webkit ProxyController - the counterpart of iOS setting
 * WKWebsiteDataStore.proxyConfigurations.
 *
 * The override is process-wide (every WebView in the app), as iOS's shared
 * data store is. It points at the local entry's HTTP front: Chromium cannot
 * authenticate to a SOCKS proxy, but answers an HTTP proxy's 407 through
 * WebViewClient.onReceivedHttpAuthRequest, which every WebViewClient in the
 * app forwards to [answerAuth]. Loopback is never proxied.
 *
 * Zero regression: ProxyController is not touched at all unless a route
 * needs it, and the override is cleared the moment it no longer does
 * (route back to direct, entry down, Restore Direct Connections). A WebView
 * without PROXY_OVERRIDE support stays direct and Settings says so.
 */
object WebViewNetworkProxy {

    private const val TAG = "Network"
    /** realm the entry's HTTP front sends in its challenge (nethub/httpentry.go). */
    private const val REALM = "Minis"

    /** [fix31] How many times one page may be re-challenged before we stop. */
    private const val MAX_AUTH_ATTEMPTS = 3

    /** [fix31] TRUE-rejection counter keyed by "pageHost|realm" — only a
     * challenge that comes back after credentials were already supplied
     * ([HttpAuthHandler.useHttpAuthUsernamePassword] == false: Chromium
     * WebView returns true iff this is the first challenge attempt for
     * the connection) counts. The first
     * 407 on every fresh proxy connection is the normal handshake, not a
     * rejection; counting it (the old code) burned the budget on
     * successful auths and permanently cancelled a busy page. Cleared per
     * page and whenever the borrowed/applied scope or credentials change. */
    private val authAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private val direct = Executor { it.run() }

    @Volatile
    private var applied: String? = null

    /** Credentials for the current override, read by [answerAuth]. */
    @Volatile
    private var credentials: Pair<String, String>? = null

    /** [audit-29] Swap credentials; a scope/tag/password change is a new
     * auth identity, so the rejection budget resets with it — rejections
     * earned against the old endpoint must not cancel the new one. */
    private fun updateCredentials(next: Pair<String, String>?) {
        if (credentials != next) {
            credentials = next
            resetAuthAttempts()
        }
    }

    fun isSupported(): Boolean =
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }.getOrDefault(false)

    /** Called on every runtime publish (NetworkHub registers it). */
    fun apply(snapshot: NetworkRuntime.Snapshot) {
        // [fix26] A Google-auth borrow owns the override for the duration of
        // an OAuth flow; a runtime publish must not yank it mid-login (that
        // would re-break accounts.google.com while the user is on the consent
        // screen). endGoogleAuthOverride() releases it and re-applies.
        // [fix27] The publish is not LOST though — remember it so
        // endGoogleAuthOverride applies the LATEST snapshot, not whatever the
        // runtime happened to hold at the moment the borrow ends (which could
        // be a route the user already changed away from).
        if (googleAuthBorrow) {
            // [audit-19] A publish that invalidates the borrowed endpoint
            // (Restore Direct / forceDirect, entry down or restarted on a
            // new port/password, borrowed scope re-routed Direct) must not
            // sit in pending while the WebView keeps dialing a dead port:
            // re-borrow from the new snapshot, or force-end the borrow and
            // apply the snapshot now.
            if (borrowStillValid(snapshot)) {
                pendingAfterBorrow = snapshot
                return
            }
            if (installBorrow(snapshot)) {
                pendingAfterBorrow = snapshot
                AppLogger.info(TAG, "[Net][Browser] Google auth borrow re-armed on new endpoint")
                return
            }
            AppLogger.info(TAG, "[Net][Browser] Google auth borrow target gone; ending borrow and applying route")
            googleAuthBorrow = false
            borrowedTag = null
            googleAuthOwners.clear()
            pendingAfterBorrow = null
            // fall through: apply this snapshot as the route
        }
        pendingAfterBorrow = null
        val ep = snapshot.endpoint(NetworkScope.BROWSER.tag)
        val hp = ep?.httpPort
        val want = hp?.let { "127.0.0.1:$it" }
        if (want == applied) {
            updateCredentials(if (ep != null && hp != null) ep.tag to ep.password else null)
            return
        }
        if (!isSupported()) {
            if (want != null) AppLogger.warning(TAG, "[Net][Browser] this WebView has no PROXY_OVERRIDE: the browser stays direct")
            return
        }
        try {
            if (want == null) {
                updateCredentials(null)
                ProxyController.getInstance().clearProxyOverride(direct) {}
                AppLogger.info(TAG, "[Net][Browser] WebView -> direct (override cleared)")
            } else {
                updateCredentials(ep!!.tag to ep.password)
                val config = ProxyConfig.Builder()
                    .addProxyRule("http://$want")
                    .addBypassRule("localhost")
                    .addBypassRule("127.0.0.1")
                    .addBypassRule("[::1]")
                    .build()
                ProxyController.getInstance().setProxyOverride(config, direct) {}
                AppLogger.info(TAG, "[Net][Browser] WebView -> local entry $want (tag=${ep.tag})")
            }
            if (applied != want) resetAuthAttempts()  // [audit-29] new endpoint, fresh budget
            applied = want
        } catch (t: Throwable) {
            // Never let a WebView quirk take the app down; the browser then
            // keeps whatever it had (direct, if nothing was ever set).
            AppLogger.error(TAG, "[Net][Browser] proxy override failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * [fix26] Google sign-in rescue. accounts.google.com (and friends) die
     * with a TLS reset when the WebView dials direct, on networks where the
     * path to Google is blocked at the TLS layer. The Go-side entry is alive
     * and reaches Google (the shell proves it daily), so while a Google auth
     * flow is in progress we temporarily point the WebView at the entry's
     * HTTP front.
     *
     * Scope choice matters: the 407 username IS the routing tag, and a tag
     * routed Direct makes the entry itself dial direct — the same dead path.
     * So we take the browser scope's endpoint when it has one, and otherwise
     * borrow the first scope whose route actually leaves through the entry
     * (shell is the one the sandbox proves reaches Google). If every scope is
     * direct there is nothing to borrow; we log and stay direct.
     *
     * endGoogleAuthOverride() restores whatever apply(snapshot) last wanted.
     */
    @Volatile
    private var googleAuthBorrow: Boolean = false

    /** [fix30] Owner-token based borrow. Each caller (BrowserUseManager) uses
     * its identityHashCode as the token. Only an owner that actually began
     * a borrow can end it, and the override is released when the last owner
     * releases. Replaces fix29's bare counter, which underflowed when a
     * non-borrower called end and did not count the first borrower at all. */
    private val googleAuthOwners = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    /** [audit-19] Scope tag the active borrow's endpoint came from, so a
     * publish can tell whether that endpoint still exists unchanged. */
    @Volatile
    private var borrowedTag: String? = null

    /** [fix27] The most recent snapshot a publish delivered while a borrow was
     * active; endGoogleAuthOverride applies this instead of re-reading the
     * runtime, so a route change mid-login is not lost. */
    @Volatile
    private var pendingAfterBorrow: NetworkRuntime.Snapshot? = null

    fun beginGoogleAuthOverride(owner: Int) {
        if (owner in googleAuthOwners) return  // already held by this owner
        if (googleAuthBorrow) {
            // Someone else holds it; join the owner set (the borrow is
            // already installed, so joining cannot fail).
            googleAuthOwners.add(owner)
            return
        }
        // [audit-17] The owner joins the set only AFTER the borrow is
        // actually installed. The old code added first, so a failed begin
        // (no borrowable scope / unsupported / setProxyOverride threw)
        // left the owner in the set forever: that owner could never retry
        // ("already held") and its phantom hold blocked every other
        // owner's end from releasing the override.
        if (installBorrow(NetworkRuntime.snapshot)) {
            googleAuthOwners.add(owner)
            resetAuthAttempts()  // [fix31] fresh budget per login
        }
    }

    /** Whether the installed borrow's endpoint survives [snapshot] as-is:
     * same scope still non-Direct with the same http port and password. */
    private fun borrowStillValid(snapshot: NetworkRuntime.Snapshot): Boolean {
        val tag = borrowedTag ?: return false
        if (snapshot.route(tag) == NetworkRoute.Direct) return false
        val ep = snapshot.endpoint(tag) ?: return false
        val hp = ep.httpPort ?: return false
        return "127.0.0.1:$hp" == applied && credentials == (ep.tag to ep.password)
    }

    /**
     * Install (or re-install) the borrow override from [snapshot]. Returns
     * true only when the override is in place and [googleAuthBorrow] is
     * set; on any failure nothing is marked held.
     */
    private fun installBorrow(snapshot: NetworkRuntime.Snapshot): Boolean {
        val snap = snapshot
        // [fix28] The endpoint() call does NOT mean "this scope leaves through
        // an upstream": when Tailscale is enabled even a Direct-routed scope
        // gets an endpoint (so tailnet destinations can be split off), and
        // such a scope would make the entry dial the same dead direct path
        // to Google that the WebView just failed on. So a scope only counts
        // as borrowable when its RESOLVED route is not plain Direct.
        // Preference: the browser scope if it qualifies, else the first
        // non-Direct scope (shell is the one the sandbox proves works).
        val borrowable = NetworkScope.entries.filter { scope ->
            snap.endpoint(scope.tag) != null &&
                snap.route(scope.tag) != NetworkRoute.Direct
        }
        val ep = borrowable.firstOrNull { it == NetworkScope.BROWSER }?.let { snap.endpoint(it.tag) }
            ?: borrowable.firstOrNull()?.let { snap.endpoint(it.tag) }
        if (ep == null || ep.httpPort == null) {
            AppLogger.info(TAG, "[Net][Browser] Google auth borrow: no non-Direct routed scope; staying direct")
            return false
        }
        val want = "127.0.0.1:${ep.httpPort}"
        if (want == applied) {
            // Same endpoint is already installed — but the 407 username is
            // the routing tag, so it must match the scope we just borrowed
            // from even when the address did not change.
            updateCredentials(ep.tag to ep.password)
            borrowedTag = ep.tag
            googleAuthBorrow = true
            return true
        }
        if (!isSupported()) {
            AppLogger.warning(TAG, "[Net][Browser] PROXY_OVERRIDE unsupported; Google auth stays direct")
            return false
        }
        return try {
            val config = ProxyConfig.Builder()
                .addProxyRule("http://$want")
                .addBypassRule("localhost")
                .addBypassRule("127.0.0.1")
                .addBypassRule("[::1]")
                .build()
            ProxyController.getInstance().setProxyOverride(config, direct) {}
            if (applied != want) resetAuthAttempts()  // [audit-29] borrowed scope/endpoint changed
            applied = want
            updateCredentials(ep.tag to ep.password)
            borrowedTag = ep.tag
            googleAuthBorrow = true
            AppLogger.info(TAG, "[Net][Browser] Google auth borrow: WebView -> local entry $want (tag=${ep.tag})")
            true
        } catch (t: Throwable) {
            AppLogger.error(TAG, "[Net][Browser] Google auth borrow failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    fun endGoogleAuthOverride(owner: Int) {
        if (!googleAuthOwners.remove(owner)) return  // this owner never held it
        if (googleAuthOwners.isNotEmpty()) return    // others still borrowing
        googleAuthBorrow = false
        borrowedTag = null
        AppLogger.info(TAG, "[Net][Browser] Google auth borrow ended; restoring route")
        // [fix27] Prefer the latest snapshot a publish delivered mid-borrow;
        // fall back to the live runtime snapshot otherwise.
        apply(pendingAfterBorrow ?: NetworkRuntime.snapshot)
        pendingAfterBorrow = null
    }

    /**
     * For WebViewClient.onReceivedHttpAuthRequest: answers the local entry's
     * proxy challenge and returns true; false for any other site's auth
     * request, which the caller handles as before.
     *
     * [fix31] Challenges are capped. If the entry keeps rejecting the same
     * credential the browser would otherwise loop 407 -> proceed -> 407
     * forever (fix30 review, Q2): nothing in the app layer ever stopped it.
     * After [MAX_AUTH_ATTEMPTS] rejections for one page we cancel the handler
     * instead, which surfaces a normal auth-failure page.
     */
    fun answerAuth(handler: HttpAuthHandler, host: String?, realm: String?, pageUrl: String?): Boolean {
        val c = credentials ?: return false
        if (realm != REALM) return false
        // The challenge must come from the entry endpoint we installed,
        // port included. Any other loopback service a page can reach
        // could otherwise forge realm=Minis and collect the entry
        // password (public page -> local service subresource).
        val ep = applied ?: return false
        val port = ep.substringAfterLast(':')
        // [fix60] WebView 138 reports the proxy challenge host WITHOUT
        // the port ("127.0.0.1"): requiring host:port rejected every
        // auth and broke all WebView egress (ERR_TUNNEL_CONNECTION_FAILED,
        // device report 2026-12-29). Bare loopback is accepted; the
        // loopback-page guard below still blocks local-page forgery.
        if (host != ep && host != "localhost:$port" && host != "127.0.0.1" && host != "localhost") {
            AppLogger.info(TAG, "[Net][Browser] proxy auth challenge from unexpected host=$host (applied=$ep); refusing")
            return false
        }
        // Loopback pages bypass the proxy, so a challenge while one is shown
        // comes from a local server, not the entry: never hand it the password.
        val pageHost = pageUrl?.let { runCatching { android.net.Uri.parse(it).host }.getOrNull() }
        if (pageHost == "127.0.0.1" || pageHost == "localhost" || pageHost == "::1") return false

        // [audit-29] Only a re-challenge after credentials were supplied
        // is a rejection. Chromium WebView's useHttpAuthUsernamePassword
        // returns true iff this is the FIRST challenge attempt for the
        // connection (ChromeHttpAuthHandler note); false means the
        // credentials we already supplied were rejected and the entry is
        // asking again. A first challenge is the normal 407 handshake
        // every fresh proxy connection performs — the old code counted
        // those too, so >3 successful auths for one page host exhausted
        // the budget and the WebView got permanently cancelled.
        if (!handler.useHttpAuthUsernamePassword()) {
            val key = (pageHost ?: host ?: "?") + "|" + realm
            val n = authAttempts.merge(key, 1, Int::plus) ?: 1
            if (n > MAX_AUTH_ATTEMPTS) {
                AppLogger.info(
                    TAG,
                    "[Net][Browser] proxy auth rejected ${n}x for $key; cancelling instead of looping",
                )
                runCatching { handler.cancel() }
                return true
            }
            // Retry with the CURRENT credentials: a rejection can mean the
            // entry restarted (new password) after this connection began.
        }
        handler.proceed(c.first, c.second)
        return true
    }

    /** [fix31] A new top-level page (or a fresh borrow) starts a new budget. */
    fun resetAuthAttempts() {
        if (authAttempts.isNotEmpty()) authAttempts.clear()
    }
}
