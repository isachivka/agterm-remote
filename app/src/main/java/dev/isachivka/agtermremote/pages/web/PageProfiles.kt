// Adapted from agdroid (MIT, Copyright (c) 2026 Viktor Usachev). See THIRD_PARTY.md, entry "agdroid: HTML pages".
package dev.isachivka.agtermremote.pages.web

import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Where pages keep cookies and data. Pages opened with `--persistent` share one store that stays; every other page
 * has its own, emptied when the page leaves the phone. One the Mac serves on its own loopback never shares a store with
 * another address: all of them are 127.0.0.1 here, and a cookie does not tell ports apart.
 */
object PageProfiles {
    private const val SAVED = "agterm-persistent"
    private const val PAGE = "agterm-page-"
    private var swept = false

    val supported by lazy { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }

    /** Right after [view] is made, before it loads anything. [onMac] is the address of a page on the Mac's loopback. */
    fun attach(view: WebView, page: String, persistent: Boolean, onMac: String? = null): Profile? {
        if (!supported) return null
        val store = ProfileStore.getInstance()
        // the stores of pages an earlier process had: none of those pages is here any more
        if (!swept) {
            swept = true
            store.allProfileNames.filter { it.startsWith(PAGE) }.forEach { runCatching { store.deleteProfile(it) } }
        }
        val name = if (!persistent) PAGE + page else if (onMac == null) SAVED else "$SAVED-$onMac"
        val profile = store.getOrCreateProfile(name)
        WebViewCompat.setProfile(view, name)
        return profile
    }

    /**
     * The page is gone. A profile that was used cannot be deleted before the process ends, so it is emptied, and
     * [attach] deletes it next time. That is also what becomes of a page the app was killed with.
     */
    fun drop(page: String) {
        if (!supported) {
            // An old WebView has one store for all pages. Keeping nothing is the promise that can still be kept.
            CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
            return
        }
        val profile = ProfileStore.getInstance().getProfile(PAGE + page) ?: return
        // the cache and service workers too, where the WebView can
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) WebStorageCompat.deleteBrowsingData(profile.webStorage) {}
        profile.cookieManager.removeAllCookies(null)
        profile.webStorage.deleteAllData()
    }
}
