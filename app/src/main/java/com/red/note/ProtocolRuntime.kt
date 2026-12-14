package com.red.note

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import com.red.note.protocol.RapSigner
import com.red.note.protocol.WebSigner
import com.red.note.protocol.LoginCookieSnapshot
import com.red.note.protocol.VerificationPageUrl
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class ApiFailure(
    val kind: String,
    override val message: String,
    val verificationUrl: String? = null,
    val http: Int? = null,
    val verifyType: String? = null,
    val businessCode: Int? = null,
    val stage: String = kind,
) : Exception(message)

internal fun webAccessFailure(http: Int, verifyType: String?, verificationUrl: String, signedIn: Boolean): ApiFailure? {
    val (kind, message) = when {
        http == 401 && signedIn -> "login" to "服务端未接受当前网页登录，请重新登录"
        http == 406 -> "signature" to "当前网页请求未被接受，请稍后重试"
        http != 461 && http != 471 -> return null
        verifyType == "301" -> "login" to "服务端要求重新网页登录"
        verifyType == "302" -> "signature" to "服务端要求刷新网页访问环境"
        verificationUrl.isEmpty() -> "verification" to "此请求触发了安全检查，服务端暂未提供可用验证入口"
        else -> "verification" to "此请求触发了安全检查，请完成官方验证后重试"
    }
    val type = verifyType?.takeIf { it.matches(Regex("[0-9]{1,6}")) }
    val status = if (type == null) "HTTP $http" else "HTTP $http / verifytype $type"
    return ApiFailure(kind, "$message（$status）", verificationUrl.takeIf { kind == "verification" && it.isNotEmpty() }, http, type)
}

internal class ProtocolRuntime(context: Context) {
    private val appContext = context.applicationContext
    val worker = Executors.newSingleThreadExecutor()
    private val vault = SessionVault(context.applicationContext)
    private val main = Handler(Looper.getMainLooper())
    private val random = SecureRandom()
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    private var loaded = false
    @Volatile var active: JSONObject? = null
        private set
    @Volatile var guestSession: JSONObject? = null
        private set
    private var storageWarning: String? = null
    private var lastRequest: Map<String, Any?>? = null
    private var readFailed = false
    @Volatile private var guard = SessionGuard()
    private val history = SessionHistory(appContext)

    @Synchronized
    fun load() {
        if (loaded) return
        readVault()
        loaded = true
        if (active == null && !readFailed) {
            guestSession = GuestSessionManager.load(appContext)
            if (guestSession == null) GuestSessionManager.ensure(appContext) { s -> guestSession = s }
        }
    }

    private fun readVault() {
        try {
            active = vault.load()
            guard.restore(active)
            if (readFailed && active != null) history.record("recovered", "session")
            readFailed = false
            storageWarning = null
        } catch (_: Exception) {
            readFailed = true
            storageWarning = "无法读取本地登录信息，可重试读取或重新网页登录"
            history.record("storageRead", "session")
        }
    }

    fun mediaIdentity(): Pair<String,String> { val session=active?:guestSession;return session?.optString("region").orEmpty() to session?.optString("ua").orEmpty() }

    fun status(): Map<String, Any?> {
        load()
        val isLoggedIn = active != null
        val state = active ?: guestSession
        return mapOf(
            "loggedIn" to isLoggedIn,
            "guestReady" to (state != null),
            "user" to active?.optJSONObject("user")?.toMap(),
            "region" to (state?.optString("region") ?: "xhs"),
            "mediaUserAgent" to state?.optString("ua"),
            "sdk" to state?.optJSONObject("context")?.optString("sdk"),
            "webBuild" to state?.optJSONObject("context")?.optString("webBuild"),
            "warning" to storageWarning,
            "readFailed" to readFailed,
            "loginRequired" to (guard.invalid != null || active?.let { !hasIdentityCookie(it) } == true),
            "verifiedAt" to guard.verifiedAt,
            "history" to history.lines(),
            "lastRequest" to lastRequest,
            "systemFontWeight" to if (android.os.Build.VERSION.SDK_INT >= 31)
                appContext.resources.configuration.fontWeightAdjustment.takeIf { it != Int.MAX_VALUE } ?: 0 else 0
        )
    }

    private val identityPath = "/api/sns/web/v2/user/me"

    private fun identityUrl(session: JSONObject): String {
        val host = if (session.optString("region") == "rednote") "webapi.rednote.com" else "edith.xiaohongshu.com"
        return "https://$host$identityPath"
    }

    fun canUseBrowser(session: JSONObject) =
        active === session && guard.invalid == null && hasIdentityCookie(session)

    private fun hasIdentityCookie(session: JSONObject): Boolean {
        val header = SessionCookies.header(session, identityUrl(session).toHttpUrl())
        return LoginCookieSnapshot.select(session.optJSONObject("context")?.optString("a1").orEmpty(), header).isNotEmpty()
    }

    private fun identity(session: JSONObject, expected: String?, updates: MutableList<String>): JSONObject {
        val user = request(session, identityPath, false, rap = false, identityCookies = updates)
        validateIdentity(user, expected)
        if (!hasIdentityCookie(session))
            throw ApiFailure("login", "网页登录凭据已失效，请重新登录", stage = "missing")
        return user
    }

    private fun report(method: String, e: ApiFailure) {
        history.record(e.stage, method, e.http, e.verifyType, e.businessCode)
        if (method != "login") guard.failed(method, e, SystemClock.elapsedRealtime())
    }

    private fun checkSession() {
        if (readFailed) readVault()
        if (readFailed) throw ApiFailure("storageRead", storageWarning.orEmpty())
        val current = active ?: return
        // A probe can rotate credentials. Don't associate another account's cookies with this account.
        val probe = JSONObject(current.toString())
        val updates = mutableListOf<String>()
        val url = identityUrl(current)
        try {
            identity(probe, current.getJSONObject("user").accountId(), updates)
            val wasRestricted = guard.persistRestriction(current, false)
            guard.verified(System.currentTimeMillis())
            if (guard.recovered("userMe")) history.record("recovered", "userMe")
            if (updates.isNotEmpty()) updateCookies(current, url, updates)
            if (wasRestricted || storageWarning != null) saveCurrent(current)
        } catch (failure: ApiFailure) {
            report("userMe", failure)
            // Respect real deletions on errors. An unverified response cannot install a new login.
            val revoked = updates.filter {
                val cookie = Cookie.parse(url.toHttpUrl(), it)
                cookie != null && cookie.expiresAt <= System.currentTimeMillis()
            }
            val restricted = guard.invalid != null && guard.persistRestriction(current, true)
            if (revoked.isNotEmpty()) updateCookies(current, url, revoked)
            if (restricted) saveCurrent(current)
            throw failure
        }
    }

    fun accept(candidate: JSONObject, requireCurrentAccount: Boolean = false, cancelled: () -> Boolean = { false }) {
        load()
        if (cancelled()) return
        val previous = active?.optJSONObject("user")?.accountId()
        val updates = mutableListOf<String>()
        val before = SessionCookies.header(candidate, identityUrl(candidate).toHttpUrl())
        val user = try {
            identity(candidate, previous.takeIf { requireCurrentAccount }, updates)
        } catch (e: ApiFailure) {
            if (!cancelled()) report("login", e)
            throw e
        }
        if (cancelled()) return
        candidate.put("user", user)
        try {
            vault.save(candidate)
        } catch (_: Exception) {
            history.record("storageWrite", "login")
            throw ApiFailure("storageWrite", "新登录信息未能保存，原会话保持不变，请重试")
        }
        active = candidate
        if (updates.isNotEmpty()) syncBrowser(candidate, identityUrl(candidate), updates, before)
        if (previous != null && previous != user.accountId()) history.clear()
        else history.record("recovered", "login")
        guard = SessionGuard().apply { verified(System.currentTimeMillis()) }
        readFailed = false
        storageWarning = null
    }

    fun logout() {
        vault.clear()
        active = null
        guard = SessionGuard()
        history.clear()
        readFailed = false
        storageWarning = null
        lastRequest = null
        GuestSessionManager.ensure(appContext) { s -> guestSession = s }
    }

    fun invoke(method: String, args: Map<*, *>): Any? {
        load()
        if (method == "session") return status()
        if (method == "logout") { logout(); return null }
        if (method == "checkSession") { checkSession(); return null }
        if (guard.pause(method, SystemClock.elapsedRealtime())) throw ApiFailure("paused", "已暂停自动加载")
        if (readFailed) throw ApiFailure("storageRead", "无法读取登录信息，请到“账号与连接”重试读取")
        guard.invalid?.let { throw it }
        return try {
            val result = execute(method, args)
            if (guard.recovered(method)) history.record("recovered", method)
            result
        } catch (e: ApiFailure) {
            if (active == null) throw e
            if (e.kind in setOf("login", "signature", "verification", "business")) report(method, e)
            if (e.http == 401 && e.verifyType == null)
                throw guard.resolveUnauthorized(SystemClock.elapsedRealtime(), ::checkSession)
            throw e
        }
    }

    private fun execute(method: String, args: Map<*, *>): Any? {
        val guestAllowed = method in setOf(
            "home", "homeCategories", "search", "detail", "comments", "subComments",
            "suggestions", "searchFilters", "ask"
        )
        if (!guestAllowed && active == null) {
            throw ApiFailure("login", "该操作需要登录小红书账号")
        }

        var session = active ?: guestSession
        if (session == null) {
            session = GuestSessionManager.load(appContext)
            if (session != null) {
                guestSession = session
            } else {
                GuestSessionManager.ensure(appContext) { s -> guestSession = s }
                throw ApiFailure("guest_initializing", "正在初始化小红书访问环境，请稍候再试…")
            }
        }

        val a = JSONObject(args)
        val formats = JSONArray(listOf("jpg", "webp", "avif"))
        fun required(key: String): String = a.optString(key).also { require(it.isNotBlank() && it.length <= 8192) { "缺少有效的$key" } }
        val result = when(method) {
            "homeCategories" -> request(session, "/api/sns/web/v1/homefeed/category", false, rap = false)
            "home" -> request(session, "/api/sns/web/v1/homefeed", true, JSONObject()
                .put("cursor_score", a.optString("cursor")).put("num", 43).put("refresh_type", 1).put("note_index", 0)
                .put("unread_begin_note_id", "").put("unread_end_note_id", "").put("unread_note_count", 0)
                .put("category", a.optString("category", "homefeed_recommend").also {
                    require(it.matches(Regex("[A-Za-z0-9_.-]{1,100}"))) { "推荐分类无效" }
                }).put("search_key", "").put("need_num", 18)
                .put("image_formats", formats).put("need_filter_image", false))
            "search" -> {
                val keyword = required("keyword")
                require(keyword.length <= 200) { "搜索词过长" }
                val sort = a.optString("sort", "general")
                val noteType = a.optInt("noteType", 0).coerceIn(0, 2)
                require(sort in setOf("general", "time_descending", "popularity_descending", "comment_descending", "collect_descending")) { "排序方式无效" }
                val filters = JSONArray()
                listOf("sort_type" to sort, "filter_note_type" to when(noteType) { 1 -> "视频笔记"; 2 -> "普通笔记"; else -> "不限" },
                    "filter_note_time" to "不限", "filter_note_range" to "不限", "filter_pos_distance" to "不限").forEach { (type, value) ->
                    filters.put(JSONObject().put("tags", JSONArray(listOf(value))).put("type", type))
                }
                request(session, "/api/sns/web/v2/search/notes", true, JSONObject().put("keyword", keyword)
                    .put("page", a.optInt("page", 1).coerceIn(1, 1000)).put("page_size", 20).put("search_id", required("searchId"))
                    .put("sort", sort).put("note_type", a.optInt("noteType", 0).coerceIn(0, 2)).put("ext_flags", JSONArray()).put("filters", filters)
                    .put("geo", "").put("image_formats", formats).put("message_id", "sending").put("session_id", a.optString("sessionId")),
                    search = true, commonMns = false)
            }
            "detail" -> request(session, "/api/sns/web/v1/feed", true, JSONObject().put("source_note_id", required("id"))
                .put("image_formats", formats).put("extra", JSONObject().put("need_body_topic", "1"))
                .put("xsec_source", a.optString("source", "pc_feed")).put("xsec_token", required("token")))
            "comments" -> request(session, "/api/sns/web/v2/comment/page", false, query = linkedMapOf(
                "note_id" to required("id"), "cursor" to a.optString("cursor"), "top_comment_id" to "",
                "image_formats" to "jpg,webp,avif", "xsec_token" to required("token")), rap = false, commonMns = true)
            "subComments" -> request(session, "/api/sns/web/v2/comment/sub/page", false, query = linkedMapOf(
                "note_id" to required("id"), "root_comment_id" to required("rootId"), "num" to "10",
                "cursor" to a.optString("cursor"), "image_formats" to "jpg,webp,avif", "top_comment_id" to "",
                "xsec_token" to required("token")), rap = false, commonMns = true)
            "userPosts", "collections", "likedNotes" -> {
                val user = session.getJSONObject("user")
                val uid = if (method != "userPosts") user.optString("user_id", user.optString("userid")) else required("id")
                val path = when(method) { "collections" -> "/api/sns/web/v2/note/collect/page"; "likedNotes" -> "/api/sns/web/v1/note/like/page"; else -> "/api/sns/web/v1/user_posted" }
                request(session, path, false, query = linkedMapOf("num" to "30", "cursor" to a.optString("cursor"), "user_id" to uid,
                    "image_formats" to "jpg,webp,avif", "xsec_token" to a.optString("token"), "xsec_source" to a.optString("source")),
                    rap = method == "userPosts", commonMns = true)
            }
            "boards" -> request(session, "/api/sns/web/v1/board/user", false, query = linkedMapOf(
                "user_id" to session.getJSONObject("user").let { it.optString("user_id", it.optString("userid")) },
                "num" to "15", "page" to a.optInt("page", 1).coerceIn(1, 1000).toString()), rap = false)
            "boardNotes" -> request(session, "/api/sns/web/v1/board/note", false, query = linkedMapOf(
                "board_id" to required("id"), "num" to "30", "cursor" to a.optString("cursor"),
                "image_formats" to "jpg,webp,avif"), rap = false)
            "boardInfo" -> {
                val id = required("id")
                require(id.matches(Regex("[a-fA-F0-9]{24}"))) { "专辑ID无效" }
                request(session, "/api/sns/web/v1/board/$id", false, query = linkedMapOf("image_formats" to "jpg,webp,avif"), rap = false)
            }
            "saveBoard" -> {
                val name = required("name").trim()
                val desc = a.optString("desc")
                val id = a.optString("id")
                require(name.isNotEmpty() && name.codePointCount(0, name.length)<=12 && desc.codePointCount(0, desc.length)<=1000) { "专辑名称或简介长度无效" }
                require(id.isEmpty() || id.matches(Regex("[a-fA-F0-9]{24}"))) { "专辑ID无效" }
                val body = JSONObject().put("name", name).put("desc", desc).put("privacy", if(a.optBoolean("private")) 1 else 0)
                if(id.isNotEmpty())body.put("boardid", id)
                request(session, "/api/sns/web/v1/board", true, body, rap = false, httpMethod = if(id.isEmpty()) "POST" else "PUT")
            }
            "deleteBoard" -> request(session, "/api/sns/web/v1/board", false,
                query = linkedMapOf("board_id" to required("id")), rap = false, httpMethod = "DELETE")
            "profile" -> request(session, "/api/sns/web/v1/user/otherinfo", false, query = linkedMapOf(
                "target_user_id" to required("id"), "xsec_token" to a.optString("token"), "xsec_source" to a.optString("source", "pc_note")),
                rap = false, commonMns = true)
            "selfInfo" -> request(session, "/api/sns/web/v1/user/selfinfo", false, rap = false)
            "hover" -> request(session, "/api/sns/web/v1/user/hover_card", false, query = linkedMapOf("target_user_id" to required("id"), "image_formats" to "jpg,webp,avif", "xsec_source" to "pc_note", "xsec_token" to a.optString("token")), rap = false)
            "unread" -> request(session, "/api/sns/web/unread_count", false, rap = false)
            "mentions", "likes", "connections" -> request(session, when (method) {
                "mentions" -> "/api/sns/web/v1/you/mentions"
                "connections" -> "/api/sns/web/v1/you/connections"
                else -> "/api/sns/web/v1/you/likes"
            }, false, query = linkedMapOf("num" to "20", "cursor" to a.optString("cursor")), rap = false)
            "privateChats" -> {
                val page = a.optInt("page", 0)
                require(page in 0..10000) { "私信页码无效" }
                request(session, "/api/im/web/v3/chats", false, query = linkedMapOf(
                    "limit" to "100", "complete" to "true", "page" to page.toString(), "source" to "pc"
                ), rap = false, commonMns = false)
            }
            "followUser" -> request(session, "/api/sns/web/v1/user/follow", true,
                JSONObject().put("target_user_id", required("id")), rap = false)
            "readMessages" -> {
                val type = required("type")
                require(type in setOf("mentions", "likes", "comment", "like", "at")) { "消息类型无效" }
                request(session, "/api/sns/web/v1/message/read", true, JSONObject().put("type", type), rap = false)
            }
            "likeNote" -> request(session, if (a.optBoolean("value")) "/api/sns/web/v1/note/like" else "/api/sns/web/v1/note/dislike", true, JSONObject().put("note_oid", required("id")), rap = false)
            "collectNote" -> {
                val collect = a.optBoolean("value")
                request(session, if (collect) "/api/sns/web/v1/note/collect" else "/api/sns/web/v1/note/uncollect", true,
                    JSONObject().put(if (collect) "note_id" else "note_ids", required("id")), rap = false)
            }
            "postComment" -> {
                val content = required("content")
                require(content.length <= 2000) { "评论内容过长" }
                val body = JSONObject().put("note_id", required("id")).put("content", content).put("at_users", JSONArray())
                if (a.optString("targetId").isNotEmpty()) body.put("target_comment_id", a.optString("targetId"))
                request(session, "/api/sns/web/v1/comment/post", true, body)
            }
            "likeComment", "deleteComment" -> request(session, when {
                method == "deleteComment" -> "/api/sns/web/v1/comment/delete"
                a.optBoolean("value") -> "/api/sns/web/v1/comment/like"
                else -> "/api/sns/web/v1/comment/dislike"
            }, true, JSONObject().put("note_id", required("id")).put("comment_id", required("commentId")), rap = false)
            "suggestions" -> request(session, "/api/sns/web/v1/search/recommend", false, query = mapOf("keyword" to required("keyword")), rap = false)
            "searchFilters" -> request(session, "/api/sns/web/v1/search/filter", false, query = linkedMapOf("keyword" to required("keyword"), "search_id" to required("searchId")), rap = false)
            "searchUsers" -> request(session, "/api/sns/web/v1/search/usersearch", true, JSONObject().put("search_user_request", JSONObject()
                .put("keyword", required("keyword")).put("search_id", required("searchId")).put("page", a.optInt("page", 1).coerceIn(1, 1000))
                .put("page_size", 15).put("biz_type", "web_search_user").put("request_id", a.optString("requestId"))), rap = false, commonMns = false)
            "searchHistory" -> request(session, "/api/sns/web/search/history/sync", true, JSONObject().put("client_time", System.currentTimeMillis()).put("ops", JSONArray()), rap = false, search = true, commonMns = false)
            "ask" -> {
                val searchRequest = JSONObject().put("keyword", required("keyword")).put("page", 1).put("page_size", 20)
                    .put("search_id", required("searchId")).put("sort", "general").put("note_type", 0)
                    .put("ext_flags", JSONArray()).put("geo", "").put("image_formats", formats).put("message_id", "sending")
                request(session, "/api/sns/web/v1/dqa/instant", true, JSONObject().put("search_request", searchRequest), rap = false, search = true, commonMns = false)
            }
            else -> throw ApiFailure("unsupported", "不支持的操作")
        }

        return result.toMap()
    }

    private fun request(session: JSONObject, path: String, post: Boolean, body: JSONObject? = null,
        query: Map<String, String> = emptyMap(), rap: Boolean = true, search: Boolean = false, commonMns: Boolean = true, identityCookies: MutableList<String>? = null, httpMethod: String? = null): JSONObject {
        val abroad = session.optString("region") == "rednote"
        val origin = if (abroad) "https://www.rednote.com" else "https://www.xiaohongshu.com"
        val host = if (abroad) "https://webapi.rednote.com" else if (search) "https://so.xiaohongshu.com" else "https://edith.xiaohongshu.com"
        val queryString = query.entries.joinToString("&") { "${it.key}=${WebSigner.queryEncode(it.value)}" }
        val url = (host + path + (if (queryString.isEmpty()) "" else "?$queryString")).toHttpUrl()
        val serialized = body?.toString() ?: ""
        val content = if (post) path + serialized else url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
        val ctx = BrowserContext.signer(session.getJSONObject("context"))
        val ua = session.getString("ua")
        if (!BrowserContext.compatible(ua, ctx.platform))
            throw ApiFailure("login", "本机保存的网页登录环境不一致，请重新登录（本地会话检查）", stage = "local")

        val cookie = SessionCookies.header(session, url)
        if (session !== guestSession && LoginCookieSnapshot.select(ctx.a1, cookie).isEmpty())
            throw ApiFailure("login", "此请求缺少有效的网页登录凭据，请检查登录状态", stage = "missing")
        val a1 = cookie.split(';').map { it.trim().split('=', limit = 2) }.firstOrNull { it.size == 2 && it[0] == "a1" }?.get(1)
        if (a1 != ctx.a1)
            throw ApiFailure("login", "本机保存的网页登录凭据不一致，请重新登录（本地凭据检查）", stage = "local")

        val time = System.currentTimeMillis()
        val uid = session.optJSONObject("user")?.let { it.optString("user_id", it.optString("userid")) }.orEmpty()
        val direction = if (uid.isNotBlank() && path !in setOf(
                "/api/sns/web/v2/comment/page", "/api/sns/web/v2/comment/sub/page", "/api/sns/web/v1/user/otherinfo",
                "/api/sns/web/v1/user/hover_card", "/api/sns/web/v1/search/filter", "/api/sns/web/v1/search/recommend",
                "/api/sns/web/v1/user/selfinfo"
            )) WebSigner.direction(uid) else (random.nextInt(91) + 10).toString()

        val headers = WebSigner.headers(ctx, path, content, !post, commonMns, time, random.nextInt(), direction)
        headers["x-b3-traceid"] = randomHex(8)
        headers["x-xray-traceid"] = randomHex(16)
        if (rap) headers["x-rap-param"] = RapSigner.sign(host + content, time, direction, ctx, ByteArray(37).also(random::nextBytes))

        val builder = Request.Builder().url(url).header("User-Agent", ua).header("Accept", "application/json, text/plain, */*")
            .header("Origin", origin).header("Referer", "$origin/").header("Cookie", cookie)
        session.optString("requestedWith").takeIf { it.isNotBlank() }?.let { builder.header("X-Requested-With", it) }
        headers.forEach { (k, v) -> builder.header(k, v) }
        if (post) builder.method(httpMethod ?: "POST", serialized.toRequestBody("application/json;charset=UTF-8".toMediaType()))
        else if (httpMethod == "DELETE") builder.delete()

        val start = System.nanoTime()
        try {
            val requestClient = if(post || httpMethod != null) client.newBuilder().retryOnConnectionFailure(false).build() else client
            requestClient.newCall(builder.build()).execute().use { response ->
                lastRequest = mapOf("path" to path.replace(Regex("/board/[^/]+$"), "/board/…"), "http" to response.code, "elapsedMs" to (System.nanoTime() - start) / 1000000,
                    "time" to time)
                val setCookies = response.headers.values("Set-Cookie")
                if (setCookies.isNotEmpty()) {
                    if (identityCookies != null) {
                        identityCookies.addAll(setCookies)
                        SessionCookies.update(session, url, setCookies)
                    } else updateCookies(session, url.toString(), setCookies)
                }

                val verifyType = response.header("verifytype")
                val verificationUrl = VerificationPageUrl.build(origin, response.code,
                    response.header("verifyuuid").orEmpty(), verifyType.orEmpty(),
                    response.header("x-biz").orEmpty(), response.header("verifymsg").orEmpty())
                webAccessFailure(response.code, verifyType, verificationUrl, signedIn = session === active || path == identityPath)?.let { failure ->
                    if (response.code != 401 && session === guestSession) {
                        // 游客会话过期，清除并重新获取
                        GuestSessionManager.clear(appContext)
                        GuestSessionManager.ensure(appContext) { s -> guestSession = s }
                    }
                    throw failure
                }
                if (!response.isSuccessful) throw ApiFailure("http", "请求失败（HTTP ${response.code}）", http = response.code)

                val buffer = ByteArrayOutputStream()
                response.body.byteStream().use { stream ->
                    val chunk = ByteArray(8192)
                    while (true) {
                        val count = stream.read(chunk)
                        if (count < 0) break
                        if (buffer.size() + count > 4 * 1024 * 1024) throw ApiFailure("response", "响应内容过大")
                        buffer.write(chunk, 0, count)
                    }
                }
                val bytes = buffer.toByteArray()
                val json = try { JSONObject(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { throw ApiFailure("response", "服务器没有返回有效的 JSON") }
                val code = json.optInt("code", json.optInt("result", -1))
                if (!json.optBoolean("success", code == 0) || (path.startsWith("/api/sns/web/v1/board") && code != 0)) {
                    val message = json.optString("msg", "服务暂不可用")
                    val reportedCode = json.optString("code").toIntOrNull() ?: json.optString("result").toIntOrNull()
                    throw ApiFailure("business", if (reportedCode == null) message else "$message（业务码 $reportedCode）",
                        http = response.code, businessCode = reportedCode)
                }
                return json.optJSONObject("data") ?: JSONObject()
            }
        } catch (e: IOException) {
            throw ApiFailure("network", "网络请求失败，请检查网络后重试")
        }
    }

    private fun saveCurrent(session: JSONObject) {
        try {
            vault.save(session)
            if (storageWarning != null) history.record("recovered", "session")
            storageWarning = null
        } catch (_: Exception) {
            storageWarning = "会话更新未保存，退出应用后可能需要重新登录"
            history.record("storageWrite", "session")
        }
    }

    private fun updateCookies(session: JSONObject, urlText: String, values: List<String>) {
        if (SessionCookies.update(session, urlText.toHttpUrl(), values) && session === active) saveCurrent(session)
        syncBrowser(session, urlText, values)
    }

    private fun syncBrowser(session: JSONObject, urlText: String, values: List<String>, before: String? = null) {
        main.post {
            if (session !== (active ?: guestSession)) return@post
            val manager = CookieManager.getInstance()
            if (before != null) {
                val browser = manager.getCookie(urlText).orEmpty()
                val a1 = session.optJSONObject("context")?.optString("a1").orEmpty()
                if (LoginCookieSnapshot.select(a1, browser).isEmpty() ||
                    LoginCookieSnapshot.session(browser) != LoginCookieSnapshot.session(before)) return@post
            }
            var remaining = values.size
            values.forEach { manager.setCookie(urlText, it) {
                if (--remaining == 0) manager.flush()
            } }
        }
    }

    private fun randomHex(bytes: Int) = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    companion object {
        @Volatile private var instance: ProtocolRuntime? = null
        fun get(context: Context): ProtocolRuntime = instance ?: synchronized(this) { instance ?: ProtocolRuntime(context).also { instance = it } }
    }
}

internal fun JSONObject.toMap(): Map<String, Any?> = keys().asSequence().associateWith { key -> jsonValue(get(key)) }
private fun jsonValue(value: Any?): Any? = when(value) {
    JSONObject.NULL -> null
    is JSONObject -> value.toMap()
    is JSONArray -> (0 until value.length()).map { jsonValue(value.get(it)) }
    else -> value
}
