package com.openminis.app.browser

import android.content.Context

/**
 * [fix34] Persistence for the two Google-auth custom domain lists.
 *
 * Stored as raw free-text strings in the same SharedPreferences file as
 * [com.openminis.app.network.NetworkSettingsStore] (PREFS = "minis_network",
 * MODE_PRIVATE), following its pattern. The keys are part of the on-disk
 * contract (DECISIONS D8): renaming one orphans what the user configured.
 *
 * The two lists are separate on purpose (fix35): one drives the agent
 * browser's proxy borrow, the other drives the user-facing Chrome hand-off.
 */
object GoogleAuthConfig {
    private const val PREFS = "minis_network"

    /** Extra hosts for the agent path (proxy borrow), raw user text. */
    const val KEY_PROXY_BORROW_EXTRA = "google_auth.proxy_borrow_extra_hosts"

    /** Extra hosts for the user-browsing path (Chrome hand-off), raw user text. */
    const val KEY_CHROME_HANDOFF_EXTRA = "google_auth.chrome_handoff_extra_hosts"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun proxyBorrowExtra(context: Context): String =
        prefs(context).getString(KEY_PROXY_BORROW_EXTRA, null).orEmpty()

    fun chromeHandoffExtra(context: Context): String =
        prefs(context).getString(KEY_CHROME_HANDOFF_EXTRA, null).orEmpty()

    fun setProxyBorrowExtra(context: Context, raw: String) {
        prefs(context).edit().putString(KEY_PROXY_BORROW_EXTRA, raw).apply()
    }

    fun setChromeHandoffExtra(context: Context, raw: String) {
        prefs(context).edit().putString(KEY_CHROME_HANDOFF_EXTRA, raw).apply()
    }

    /** "Restore defaults": drop both custom lists; built-in defaults remain. */
    fun clearExtras(context: Context) {
        prefs(context).edit()
            .remove(KEY_PROXY_BORROW_EXTRA)
            .remove(KEY_CHROME_HANDOFF_EXTRA)
            .apply()
    }
}
