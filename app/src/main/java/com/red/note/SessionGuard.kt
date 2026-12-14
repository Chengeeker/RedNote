package com.red.note

import org.json.JSONObject

internal fun JSONObject.accountId() = optString("user_id").ifBlank { optString("userid") }

/** The identity endpoint is the only probe. Neither a successful feed nor one failed request proves identity. */
internal fun validateIdentity(user: JSONObject, expectedId: String? = null) {
    if (user.optBoolean("guest", false))
        throw ApiFailure("login", "网页当前为游客，请重新登录", stage = "guest")
    if (!user.has("guest") || user.optBoolean("guest", true) || user.accountId().isBlank())
        throw ApiFailure("response", "暂时无法确认网页账号，请稍后重试")
    if (expectedId != null && user.accountId() != expectedId)
        throw ApiFailure("login", "网页账号与当前账号不一致，请使用原账号登录", stage = "mismatch")
}

/** Accessed on ProtocolRuntime's single request worker. Never retries the original operation. */
internal class SessionGuard {
    var verifiedAt = 0L
        private set
    @Volatile var invalid: ApiFailure? = null
        private set
    private var nextProbe = 0L
    private var resumeOptional = 0L
    private val pending = mutableSetOf<String>()

    fun restore(session: JSONObject?) {
        if (session?.optBoolean("identityRejected") == true) {
            invalid = ApiFailure("login", "上次账号核验未通过，请检查登录状态或重新登录")
            pending.add("userMe")
        }
    }

    fun persistRestriction(session: JSONObject, rejected: Boolean): Boolean {
        if (session.optBoolean("identityRejected") == rejected) return false
        if (rejected) session.put("identityRejected", true) else session.remove("identityRejected")
        return true
    }

    fun verified(now: Long) {
        verifiedAt = now
        invalid = null
    }

    fun failed(method: String, error: ApiFailure, now: Long) {
        if (error.kind in setOf("login", "verification", "signature")) {
            resumeOptional = now + 60_000
            if (error.kind == "login") verifiedAt = 0L
        }
        if (method == "userMe") {
            verifiedAt = 0L
            if (error.kind == "login") invalid = error
        }
        pending.add(method)
    }

    fun recovered(method: String): Boolean {
        val removed = pending.remove(method)
        if (pending.isEmpty()) resumeOptional = 0L
        return removed
    }

    fun pause(method: String, now: Long) =
        (invalid != null || now < resumeOptional) &&
            method in setOf("suggestions", "searchHistory", "unread")

    fun resolveUnauthorized(now: Long, probe: () -> Unit): ApiFailure {
        invalid?.let { return it }
        if (now < nextProbe)
            return ApiFailure("http", "请求未获授权（HTTP 401），可在“账号与连接”检查登录状态")
        nextProbe = now + 60_000
        return try {
            probe()
            ApiFailure("http", "当前账号仍已登录，此请求未获授权（HTTP 401）")
        } catch (failure: ApiFailure) {
            when (failure.kind) {
                "login", "verification", "signature" -> failure
                else -> ApiFailure("http", "请求未获授权（HTTP 401），暂时无法核实登录状态，请稍后重试")
            }
        }
    }
}
