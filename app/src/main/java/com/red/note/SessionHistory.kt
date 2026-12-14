package com.red.note

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Only fixed labels and numeric status codes belong here, never server text or request data. */
internal class SessionHistory(context: Context, private val clock: () -> Long = System::currentTimeMillis) {
    private val prefs = context.getSharedPreferences("session_history", Context.MODE_PRIVATE)

    @Synchronized
    fun record(
        stage: String,
        method: String,
        http: Int? = null,
        verifyType: String? = null,
        businessCode: Int? = null,
    ) {
        if (stage !in stages) return
        val now = clock()
        val events = read(now)
        if (stage == RECOVERED && events.isEmpty()) return
        val event = Event(
            now, stage, method.takeIf { it in methods } ?: "other",
            http?.takeIf { it in 100..599 }, verifyType?.takeIf { it.matches(typeCode) }, businessCode,
        )
        // Collapse bursts, but a failure after recovery is a new incident.
        for (old in events.asReversed()) {
            if (now - old.time >= 60_000 || (old.stage == RECOVERED) != (stage == RECOVERED)) break
            if (old.copy(time = now) == event) return
        }
        if (events.size == LIMIT) events.removeAt(1) // Keep the earliest evidence.
        events.add(event)
        save(events)
    }

    @Synchronized
    fun lines(): List<String> {
        val format = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
        return read(clock()).asReversed().map { event ->
            buildString {
                append(format.format(Date(event.time)))
                append(" · ${methods.getValue(event.method)} · ${stages.getValue(event.stage)}")
                event.http?.let { append(" · HTTP $it") }
                event.type?.let { append(" · verifytype $it") }
                event.business?.let { append(" · 业务码 $it") }
            }
        }
    }

    @Synchronized
    fun clear() = prefs.edit().remove("events").apply()

    private data class Event(
        val time: Long, val stage: String, val method: String,
        val http: Int?, val type: String?, val business: Int?,
    )

    private fun save(events: List<Event>) {
        val text = events.joinToString("\n") {
            "${it.time}|${it.stage}|${it.method}|${it.http ?: ""}|${it.type ?: ""}|${it.business ?: ""}"
        }
        prefs.edit().putString("events", text).apply()
    }

    private fun read(now: Long): MutableList<Event> {
        val saved = prefs.getString("events", null)?.lines() ?: return mutableListOf()
        val events = mutableListOf<Event>()
        for (line in saved.take(LIMIT)) {
            val fields = line.split('|')
            if (fields.size != 6 || fields[1] !in stages || fields[2] !in methods) continue
            val time = fields[0].toLongOrNull() ?: continue
            if (time !in (now - WEEK)..now) continue
            events.add(Event(
                time, fields[1], fields[2], fields[3].toIntOrNull()?.takeIf { it in 100..599 },
                fields[4].takeIf { it.matches(typeCode) }, fields[5].toIntOrNull(),
            ))
        }
        if (events.isEmpty()) clear() else if (events.size != saved.size) save(events)
        return events
    }

    private companion object {
        const val WEEK = 7 * 24 * 60 * 60 * 1000L
        const val LIMIT = 12
        const val RECOVERED = "recovered"
        val typeCode = Regex("[0-9]{1,6}")
        val stages = mapOf(
            "login" to "登录校验未通过", "signature" to "网页环境异常", "verification" to "需要安全验证",
            "business" to "业务异常", "storageRead" to "会话读取失败", "storageWrite" to "会话保存失败",
            "local" to "本地会话异常", "missing" to "缺少登录凭据", RECOVERED to "已恢复",
            "network" to "网络异常", "http" to "请求失败", "guest" to "返回游客身份", "mismatch" to "账号不一致",
        )
        val methods = mapOf(
            "session" to "本地会话", "login" to "网页登录", "userMe" to "登录核验", "other" to "其他请求",
            "home" to "推荐", "homeCategories" to "推荐分类", "detail" to "笔记详情", "comments" to "评论",
            "subComments" to "回复", "userPosts" to "个人笔记", "collections" to "收藏", "likedNotes" to "点赞",
            "boards" to "专辑列表", "boardNotes" to "专辑笔记", "boardInfo" to "专辑详情",
            "saveBoard" to "保存专辑", "deleteBoard" to "删除专辑", "profile" to "个人主页",
            "selfInfo" to "个人资料", "hover" to "用户名片", "unread" to "未读计数", "mentions" to "提及",
            "likes" to "互动通知", "connections" to "关注通知", "privateChats" to "私信",
            "followUser" to "关注", "readMessages" to "标记已读", "likeNote" to "笔记点赞", "collectNote" to "笔记收藏",
            "postComment" to "发表评论", "likeComment" to "评论点赞", "deleteComment" to "删除评论",
            "search" to "搜索", "suggestions" to "搜索建议", "searchFilters" to "筛选",
            "searchUsers" to "用户搜索", "searchHistory" to "搜索历史", "ask" to "问答",
        )
    }
}
