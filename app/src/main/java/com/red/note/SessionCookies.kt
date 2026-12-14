package com.red.note

import com.red.note.protocol.LoginCookieSnapshot
import okhttp3.Cookie
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

/** Stored inside the existing encrypted session. Browser snapshots have no scope metadata. */
internal object SessionCookies {
    private const val SCOPED = "scopedCookies"

    private fun entries(session: JSONObject): List<Cookie> {
        val saved = session.optJSONArray(SCOPED) ?: return emptyList()
        return List(saved.length()) { index ->
            val item = saved.getJSONObject(index)
            Cookie.Builder().apply {
                name(item.getString("name"))
                value(item.getString("value"))
                val host = item.getString("domain")
                if (item.getBoolean("hostOnly")) hostOnlyDomain(host) else domain(host)
                path(item.getString("path"))
                if (item.getBoolean("secure")) secure()
                if (item.optBoolean("httpOnly")) httpOnly()
                if (item.has("expiresAt")) expiresAt(item.getLong("expiresAt"))
            }.build()
        }
    }

    private fun encode(cookie: Cookie) = JSONObject().apply {
        put("name", cookie.name)
        put("value", cookie.value)
        put("domain", cookie.domain)
        put("hostOnly", cookie.hostOnly)
        put("path", cookie.path)
        put("secure", cookie.secure)
        put("httpOnly", cookie.httpOnly)
        if (cookie.persistent) put("expiresAt", cookie.expiresAt)
    }

    @Synchronized
    fun header(session: JSONObject, url: HttpUrl, now: Long = System.currentTimeMillis()): String {
        if (!url.isHttps) return ""
        val snapshots = session.optJSONObject("cookies") ?: return ""
        if (!snapshots.has(url.host)) return ""
        val matching = entries(session).filter { it.expiresAt > now && it.matches(url) }
            .sortedByDescending { it.path.length }
        return (matching.map { "${it.name}=${it.value}" } + snapshots.optString(url.host))
            .filter { it.isNotBlank() }.joinToString("; ")
    }

    @Synchronized
    fun update(session: JSONObject, url: HttpUrl, values: List<String>): Boolean {
        val snapshots = session.optJSONObject("cookies") ?: return false
        if (!url.isHttps || !snapshots.has(url.host)) return false
        val now = System.currentTimeMillis()
        val before = entries(session)
        val current = before.filterTo(mutableListOf()) { it.expiresAt > now }
        var changed = false
        for (value in values) {
            val cookie = Cookie.parse(url, value) ?: continue
            // Retire the flat copy permanently when its root cookie rotates or is revoked.
            // A narrower path cannot delete a same-name root cookie.
            if (cookie.path == "/") {
                for (host in snapshots.keys().asSequence().toList()) {
                    if (host != cookie.domain && (cookie.hostOnly || !host.endsWith(".${cookie.domain}"))) continue
                    val pieces = snapshots.optString(host).split(';')
                    val kept = pieces.filterNot { it.substringBefore('=').trim() == cookie.name }
                    if (kept.size != pieces.size) {
                        snapshots.put(host, kept.joinToString(";").trim())
                        changed = true
                    }
                }
            }
            val index = current.indexOfFirst {
                it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path
            }
            if (cookie.expiresAt <= now) {
                if (index >= 0) current.removeAt(index)
            } else if (index >= 0) current[index] = cookie else current.add(cookie)
        }
        if (before != current) {
            session.put(SCOPED, JSONArray().apply { current.forEach { put(encode(it)) } })
            changed = true
        }
        return changed
    }

    fun matchesBrowser(session: JSONObject, api: HttpUrl, browserHeader: String): Boolean {
        val a1 = session.optJSONObject("context")?.optString("a1").orEmpty()
        val expected = LoginCookieSnapshot.select(a1, header(session, api))
        val browser = LoginCookieSnapshot.select(a1, browserHeader)
        return expected.isNotEmpty() && browser.isNotEmpty() &&
            LoginCookieSnapshot.session(expected) == LoginCookieSnapshot.session(browser)
    }
}
