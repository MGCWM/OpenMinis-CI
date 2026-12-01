package com.openminis.app.browser

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import com.openminis.app.logging.AppLogger

/**
 * Decides what happens when a WebView navigates to a Google auth domain.
 * There are TWO different answers depending on who is browsing (fix35 —
 * the old single predicate `shouldRouteExternally` lied: the same `true`
 * meant opposite things at its call sites, see TRAPS #12):
 *
 *  - Agent browser ([isGoogleAuthFlow]): the navigation STAYS in the
 *    WebView; BrowserUseManager borrows the local entry proxy, because on
 *    networks where Google is unreachable the direct dial dies with a TLS
 *    reset (fix25→fix33). The URL must come back to the same WebView, so
 *    no Chrome hand-off happens here.
 *  - User browsing ([shouldHandOffToChrome]): the navigation is handed to
 *    a Chrome Custom Tab via [openInCustomTab]. Google disallows WebView
 *    sign-in for the user's own browsing; Custom Tabs run in the user's
 *    real Chrome process and share its cookie jar.
 *
 * Both predicates share the built-in default list ([GoogleAuthHosts]),
 * because Google blocks both paths. Custom additions are stored
 * SEPARATELY per predicate (fix34, [GoogleAuthConfig]) so a user-added
 * host only affects the path they added it for.
 */
object GoogleAuthRouter {
    private const val TAG = "GoogleAuthRouter"

    // Raw custom-list text, loaded by [init] and kept in sync by the
    // setters below. The predicates take no Context (their call sites are
    // WebView callbacks), so they read these caches.
    @Volatile
    private var proxyBorrowExtraRaw: String = ""

    @Volatile
    private var chromeHandoffExtraRaw: String = ""

    /** Load both custom lists from storage. Called once from MinisApp. */
    fun init(context: Context) {
        proxyBorrowExtraRaw = GoogleAuthConfig.proxyBorrowExtra(context)
        chromeHandoffExtraRaw = GoogleAuthConfig.chromeHandoffExtra(context)
    }

    /**
     * Agent path: true when [url] is on the Google-auth flow list
     * (defaults + proxy-borrow additions). True means "borrow the entry
     * proxy and stay in this WebView" — NOT "open externally".
     */
    fun isGoogleAuthFlow(url: String?): Boolean =
        GoogleAuthHosts.isAuthUrl(url, proxyBorrowExtraRaw)

    /**
     * User-browsing path: true when [url] should be handed off to Chrome
     * (defaults + Chrome hand-off additions).
     */
    fun shouldHandOffToChrome(url: String?): Boolean =
        GoogleAuthHosts.isAuthUrl(url, chromeHandoffExtraRaw)

    /** Current raw text of the proxy-borrow additions (for Settings UI). */
    fun proxyBorrowExtra(context: Context): String {
        proxyBorrowExtraRaw = GoogleAuthConfig.proxyBorrowExtra(context)
        return proxyBorrowExtraRaw
    }

    /** Current raw text of the Chrome hand-off additions (for Settings UI). */
    fun chromeHandoffExtra(context: Context): String {
        chromeHandoffExtraRaw = GoogleAuthConfig.chromeHandoffExtra(context)
        return chromeHandoffExtraRaw
    }

    fun setProxyBorrowExtra(context: Context, raw: String) {
        GoogleAuthConfig.setProxyBorrowExtra(context, raw)
        proxyBorrowExtraRaw = raw
    }

    fun setChromeHandoffExtra(context: Context, raw: String) {
        GoogleAuthConfig.setChromeHandoffExtra(context, raw)
        chromeHandoffExtraRaw = raw
    }

    /** "Restore defaults": clear both custom lists (defaults are built in). */
    fun clearExtras(context: Context) {
        GoogleAuthConfig.clearExtras(context)
        proxyBorrowExtraRaw = ""
        chromeHandoffExtraRaw = ""
    }

    /**
     * Launch [url] in a Custom Tab. Falls back to a plain ACTION_VIEW
     * Intent if Custom Tabs is unavailable on the device (e.g. no
     * Chrome / WebView-only ROM).
     *
     * [fix36] Do NOT use [CustomTabsIntent.launchUrl]: it startActivity()s
     * without FLAG_ACTIVITY_NEW_TASK, and our callers pass `view.context`
     * — a ContextThemeWrapper around the Compose AndroidView, not an
     * Activity — so launchUrl threw 100% of the time and every hand-off
     * silently degraded to a full-page ACTION_VIEW in the default
     * browser (acceptance 2026-12-01, P0-1; invisible on devices whose
     * default browser is Chrome, obvious where it is not). Build the
     * intent, add NEW_TASK ourselves, and start it directly. No
     * setPackage: the Custom Tab provider is the user's default browser,
     * whose session the hand-off is supposed to share.
     */
    fun openInCustomTab(context: Context, url: String) {
        val uri = Uri.parse(url)
        val customTabIntent = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .setUrlBarHidingEnabled(false)
            .build()
            .intent
            .setData(uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(customTabIntent) }.isSuccess) {
            AppLogger.info(TAG, "opened in Custom Tab: $url")
            return
        }
        AppLogger.warning(TAG, "Custom Tab launch failed, falling back to ACTION_VIEW")
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, uri)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}
