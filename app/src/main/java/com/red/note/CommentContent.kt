package com.red.note

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.json.JSONObject

internal fun commentTimeMillis(time: Long): Long =
    if (time < 100_000_000_000L) time.coerceAtLeast(0) * 1000 else time

internal fun publicationMeta(raw: JSONObject): String {
    val value = raw.optString("time").toDoubleOrNull()
    var date = ""
    if (value != null && value.isFinite() && value > 0 && value < 8640000000000000) {
        val calendar =
            java.util.Calendar.getInstance().apply {
                timeInMillis = (if (value < 100000000000) value * 1000 else value).toLong()
            }
        val year = calendar.get(java.util.Calendar.YEAR)
        date =
            (if (year == java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)) ""
            else "${year}年") +
                "${calendar.get(java.util.Calendar.MONTH)+1}月${calendar.get(java.util.Calendar.DAY_OF_MONTH)}日"
    }
    return listOf(date, raw.optString("ip_location").replace(Regex("^IP属地[:：]\\s*"), "").trim())
        .filter(String::isNotEmpty)
        .joinToString("  ")
}

@Composable
internal fun CommentRow(
    state: RedState,
    note: Note,
    initial: JSONObject,
    child: Boolean = false,
    reply: (String, String) -> Unit,
    gallery: (Page.Gallery) -> Unit,
    profile: (Map<String, Any?>) -> Unit = {},
    deleted: (String) -> Unit = {},
) {
    val id = initial.optString("id")
    val key = "${note.id}:$id"
    val comment = state.commentValues[key] ?: initial
    if (key in state.deletedComments) return
    val user = comment.optJSONObject("user_info") ?: JSONObject()
    val name = user.optString("nickname").ifEmpty { "用户" }
    val userId = user.optString("user_id").ifEmpty { user.optString("userid") }
    var busy by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun mutate(method: String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val liked = !comment.optBoolean("liked")
                state.call(method, note.args + mapOf("commentId" to id, "value" to liked))
                if (method == "deleteComment") {
                    state.deletedComments.add(key)
                    deleted(id)
                } else {
                    val result = JSONObject(comment.toString()).put("liked", liked)
                    comment.optString("like_count").toIntOrNull()?.let {
                        result.put(
                            "like_count",
                            (it + if (liked) 1 else -1).coerceAtLeast(0).toString(),
                        )
                    }
                    state.commentValues[key] = result
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                state.message = e.message.orEmpty()
            } finally {
                busy = false
            }
        }
    }
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = tapAction { reply(id, name) })
            .padding(
                start = if (child) 68.dp else 16.dp,
                end = 16.dp,
                top = if (child) 10.dp else 12.dp,
                bottom = if (child) 0.dp else 10.dp,
            )
    ) {
        val avatarSize = if (child) 30.dp else 40.dp
        Box(
            Modifier.size(avatarSize)
                .clip(CircleShape)
                .semantics { contentDescription = "$name 的头像" }
                .clickable(enabled = userId.isNotEmpty(), onClickLabel = "查看主页") {
                    profile(
                        mapOf(
                            "id" to userId,
                            "token" to user.optString("xsec_token"),
                            "source" to "pc_note",
                        )
                    )
                }
        ) {
            Avatar(user, avatarSize)
        }
        Spacer(Modifier.width(if (child) 8.dp else 12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name,
                    Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (userId.isNotEmpty() && userId == note.userId) {
                    Spacer(Modifier.width(6.dp))
                    CommentAuthorBadge()
                }
            }
            Spacer(Modifier.height(if (child) 3.dp else 6.dp))
            RichText(
                comment.optString("content"),
                style =
                    MaterialTheme.typography.bodyLarge.copy(
                        fontSize = if (child) 14.sp else 15.sp,
                        lineHeight = if (child) 20.5.sp else 22.sp,
                    ),
            )
            if (!child || comment.has("pictures")) {
                val pictures =
                    remember(comment) {
                        comment.rows("pictures").filter { imageUrl(it).isNotEmpty() }
                    }
                val header = LocalGalleryHeader.current
                val hostBackdrop = LocalGlassBackdrop.current
                val anchors = remember(initial) { mutableMapOf<Int, androidx.compose.ui.layout.LayoutCoordinates>() }
                pictures.forEachIndexed { index, pic ->
                    val original = originalImageUrl(pic)
                    var image by remember(pic) { mutableStateOf<ImageBitmap?>(null) }
                    var visible by remember(pic) { mutableStateOf(false) }
                    LaunchedEffect(original, visible) {
                        if (visible && !state.hdrImages.containsKey(original)) {
                            delay(250)
                            state.inspectHdr(original)
                        }
                    }
                    Box(
                        Modifier.padding(top = 8.dp)
                            .size(120.dp, 100.dp)
                            .onGloballyPositioned {
                                anchors[index] = it
                                visible = it.boundsInWindow().height >= it.size.height * .5f
                            }
                            .hideGallerySource(initial, index)
                            .clickable {
                                val frozen = anchors.mapValues { it.value.imageAnchor(header, crop = true) }
                                gallery(
                                    Page.Gallery(
                                        pictures.map(::originalImageUrl),
                                        index,
                                        name,
                                        previews = pictures.map(::imageUrl),
                                        heroScope = initial,
                                        flight = GalleryFlight(image, frozen::get, index, sourceBackdrop = hostBackdrop),
                                    )
                                )
                            }
                    ) {
                        Picture(
                            imageUrl(pic),
                            "评论图片 ${index+1}",
                            Modifier.fillMaxSize(),
                            onImageReady = { image = it },
                        )
                        if (state.hdrImages[original] == true)
                            InlineHdrBadge(Modifier.align(Alignment.BottomEnd).padding(4.dp))
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val rawTime = comment.optString("create_time").toLongOrNull() ?: 0
                val milliseconds = commentTimeMillis(rawTime)
                val days = (System.currentTimeMillis() - milliseconds) / 86400000
                val time =
                    if (rawTime > 0 && days in 7..29) "${days}天前" else notificationTime(rawTime)
                Text(
                    listOf(
                            time,
                            comment
                                .optString("ip_location")
                                .replace(Regex("^IP属地[:：]\\s*"), "")
                                .trim(),
                        )
                        .filter(String::isNotEmpty)
                        .joinToString("  "),
                    Modifier.weight(1f),
                    maxLines = 1,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = tapAction { reply(id, name) },
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Text("回复", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (
                    !child && state.userId.isNotEmpty() && user.optString("user_id") == state.userId
                )
                    TextButton(
                        enabled = !busy,
                        onClick = tapAction { confirmDelete = true },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) {
                        Text("删除", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                TextButton(
                    enabled = !busy,
                    onClick = tapAction { mutate("likeComment") },
                    contentPadding = PaddingValues(horizontal = 6.dp),
                ) {
                    Glyph(
                        if (comment.optBoolean("liked")) "favorite_rounded"
                        else "favorite_border_rounded",
                        if (child) "点赞回复" else "点赞评论",
                        19.dp,
                        if (comment.optBoolean("liked")) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        comment.optString("like_count"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    if (confirmDelete)
        AppAlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除这条评论？") },
            confirmButton = {
                Button(
                    enabled = !busy,
                    onClick =
                        tapAction {
                            confirmDelete = false
                            mutate("deleteComment")
                        },
                ) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = tapAction { confirmDelete = false }) { Text("取消") }
            },
        )
}

@Composable
private fun CommentAuthorBadge() {
    Text(
        "作者",
        Modifier.background(Color(0xFFFF2442), RoundedCornerShape(4.dp))
            .padding(horizontal = 4.dp, vertical = 1.dp),
        color = Color.White,
        fontSize = 10.sp,
        lineHeight = 11.sp,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
internal fun RepliesPage(
    state: RedState,
    note: Note,
    rootId: String,
    back: () -> Unit,
    gallery: (Page.Gallery) -> Unit,
    profile: (Map<String, Any?>) -> Unit,
    replies: (Note, String) -> Unit,
) {
    var refresh by remember { mutableIntStateOf(0) }
    var editorRevision by remember { mutableIntStateOf(0) }
    var editor by remember { mutableStateOf<Pair<String, String>?>(null) }
    Box(Modifier.fillMaxSize()) {
        Column {
            PageBar("回复", back)
            key(refresh) {
                JsonList(state, "subComments", note.args + ("rootId" to rootId), "comments") { row
                    ->
                    if ("${note.id}:${row.optString("id")}" !in state.deletedComments)
                        Column {
                            CommentRow(
                                state,
                                note,
                                row,
                                reply = { id, name ->
                                    editorRevision++
                                    editor = id to name
                                },
                                gallery = gallery,
                                profile = profile,
                                deleted = { state.adjustComments(note, -1) },
                            )
                            val children = row.rows("sub_comments").take(3)
                            children.forEach { child ->
                                CommentRow(
                                    state,
                                    note,
                                    child,
                                    child = true,
                                    reply = { id, name ->
                                        editorRevision++
                                        editor = id to name
                                    },
                                    gallery = gallery,
                                    profile = profile,
                                )
                            }
                            val count = row.optInt("sub_comment_count", children.size)
                            if (count > children.size)
                                CommentExpansion(count) { replies(note, row.optString("id")) }
                        }
                }
            }
        }
        editor?.let { (id, name) ->
            key(editorRevision) {
                CommentEditor(
                    state,
                    note,
                    id,
                    name,
                    { editor = null },
                    {
                        state.adjustComments(note, 1)
                        state.jsonLists.remove(
                            "subComments:${JSONObject(note.args+("rootId" to rootId))}"
                        )
                        refresh++
                    },
                )
            }
        }
    }
}

@Composable
internal fun CommentExpansion(count: Int, expand: () -> Unit) {
    TextButton(
        onClick = tapAction(expand),
        modifier = Modifier.padding(start = 68.dp),
        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
    ) {
        Box(Modifier.width(24.dp).height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
        Spacer(Modifier.width(8.dp))
        Text("展开${count}条回复", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun SubCommentsSheet(
    state: RedState,
    note: Note,
    root: JSONObject,
    refreshKey: Int,
    dismiss: () -> Unit,
    onReply: (String, String) -> Unit,
    gallery: (Page.Gallery) -> Unit,
    profile: (Map<String, Any?>) -> Unit,
) {
    val rootId = root.optString("id")
    val rootAuthor = root.optJSONObject("user_info")?.optString("nickname").orEmpty().ifEmpty { "这条评论" }
    val count = root.optInt("sub_comment_count")
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val progress = remember { androidx.compose.animation.core.Animatable(0f) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var closing by remember { mutableStateOf(false) }
    val dismissThresholdPx = with(androidx.compose.ui.platform.LocalDensity.current) { 80.dp.toPx() }
    val latestDismiss by rememberUpdatedState(dismiss)
    fun requestDismiss() {
        if (closing) return
        closing = true
        scope.launch {
            progress.animateTo(0f, androidx.compose.animation.core.tween(180))
            latestDismiss()
        }
    }
    LaunchedEffect(Unit) {
        progress.animateTo(
            1f,
            androidx.compose.animation.core.tween(220, easing = androidx.compose.animation.core.FastOutSlowInEasing),
        )
    }
    androidx.activity.compose.BackHandler(enabled = !closing) { requestDismiss() }
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = 0.42f * progress.value))
                .clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null,
                    onClick = { requestDismiss() },
                )
        )
        Surface(
            modifier = Modifier.align(Alignment.BottomCenter)
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .fillMaxHeight(0.82f)
                .graphicsLayer {
                    translationY = (1f - progress.value) * size.height + dragOffset.coerceAtLeast(0f)
                },
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            color = colors.surface,
            shadowElevation = 8.dp,
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth()
                        .pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onDragEnd = {
                                    if (dragOffset > dismissThresholdPx) requestDismiss()
                                    else scope.launch {
                                        androidx.compose.animation.core.animate(dragOffset, 0f) { v, _ -> dragOffset = v }
                                    }
                                },
                                onDragCancel = {
                                    scope.launch {
                                        androidx.compose.animation.core.animate(dragOffset, 0f) { v, _ -> dragOffset = v }
                                    }
                                },
                                onVerticalDrag = { _, delta ->
                                    dragOffset = (dragOffset + delta).coerceAtLeast(0f)
                                },
                            )
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (count > 0) "$count 条回复" else "回复",
                        Modifier.weight(1f),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    GlyphButton("close", "关闭", action = { requestDismiss() })
                }
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.4f))
                Box(Modifier.weight(1f)) {
                    key(refreshKey) {
                        JsonList(state, "subComments", note.args + ("rootId" to rootId), "comments") { row ->
                            if ("${note.id}:${row.optString("id")}" !in state.deletedComments) {
                                Column {
                                    CommentRow(
                                        state,
                                        note,
                                        row,
                                        child = false,
                                        reply = onReply,
                                        gallery = gallery,
                                        profile = profile,
                                        deleted = { state.adjustComments(note, -1) },
                                    )
                                    HorizontalDivider(
                                        Modifier.padding(start = 68.dp, end = 16.dp),
                                        color = colors.outlineVariant.copy(alpha = 0.35f),
                                    )
                                }
                            }
                        }
                    }
                }
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.4f))
                Row(
                    Modifier.fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        Modifier.weight(1f)
                            .height(42.dp)
                            .clickable(onClick = tapAction { onReply(rootId, rootAuthor) }),
                        shape = RoundedCornerShape(21.dp),
                        color = colors.surfaceContainerHigh,
                    ) {
                        Row(
                            Modifier.fillMaxSize().padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "回复 $rootAuthor...",
                                Modifier.weight(1f),
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = colors.onSurfaceVariant,
                            )
                            Glyph("edit_outlined", null, 18.dp, colors.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}
