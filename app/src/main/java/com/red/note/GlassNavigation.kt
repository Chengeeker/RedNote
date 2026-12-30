@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.red.note

import android.graphics.Bitmap
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.*
import kotlinx.coroutines.*
import dev.chengeeker.glass.currentGlass

internal class GlassBackdrop(val layer: GraphicsLayer, private val parent: GlassBackdrop? = null) {
    var coordinates: LayoutCoordinates? = null
    internal var galleryFlight by mutableStateOf<(DrawScope.() -> Unit)?>(null)
    internal var galleryScrimProvider by mutableStateOf<(() -> Float)?>(null)
    internal val galleryScrim: Float get() = galleryScrimProvider?.invoke() ?: 0f
    var revision = 0L
        set(value) {
            field = value
            parent?.let { it.revision++ }
        }

    var origin = Offset.Zero
}

internal fun Modifier.recordGlassBackdrop(backdrop: GlassBackdrop?): Modifier =
    if (backdrop == null) this else onGloballyPositioned {
        backdrop.origin = it.positionInRoot()
        backdrop.coordinates = it
    }
        .drawWithContent {
            val flight = backdrop.galleryFlight
            backdrop.layer.record {
                this@drawWithContent.drawContent()
                flight?.invoke(this)
            }
            drawLayer(backdrop.layer)
            backdrop.revision++
        }

internal val LocalGlassBackdrop = staticCompositionLocalOf<GlassBackdrop?> { null }

@Composable
internal fun navigationGlassMotion(
    selected: Int,
    touching: Boolean,
    dragging: Boolean,
    target: Float,
    longPressed: Boolean,
): Pair<Float, Float> {
    val held = touching && dragging
    val water = touching && longPressed
    val lens by
        animateFloatAsState(
            if (held) target else selected.toFloat(),
            glassSpring(if (held) 150 else 350, if (held) .14f else .15f),
            label = "glass-position",
        )
    val press by
        animateFloatAsState(
            if (water) 1f else 0f,
            if (water) glassSpring(300, .15f) else tween(240, easing = FastOutSlowInEasing),
            label = "glass-thickness",
        )
    return lens to press.coerceIn(0f, 1f)
}

@Composable
internal fun GlassNavigation(state: RedState, selected: Int, choose: (Int) -> Unit) {
    val backdrop = LocalGlassBackdrop.current ?: return
    val translucent = state.preferences.bool("translucentNavigationGlass", false)
    val context = LocalContext.current
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val owner = LocalLifecycleOwner.current
    val gpu = android.os.Build.VERSION.SDK_INT >= 33
    val view = remember(gpu) { if (gpu) null else QweaNavigationView(context) }
    val crop = rememberGraphicsLayer()
    val labelsLayer = rememberGraphicsLayer()
    val selectedLayer = rememberGraphicsLayer()
    val sceneColor = LocalScaffoldColor.current
    val selectedColor = MaterialTheme.colorScheme.primary
    val unselectedColor =
        if (sceneColor.luminance() < .5f) Color.White
        else MaterialTheme.colorScheme.onSurfaceVariant
    val appFontScale = LocalAppFontScale.current
    val systemFontScale = LocalSystemDensity.current?.fontScale
    var failed by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    var position by remember { mutableStateOf(Offset.Zero) }
    var dimensions by remember { mutableStateOf(IntSize.Zero) }
    var touching by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var longPressed by remember { mutableStateOf(false) }
    var target by remember { mutableFloatStateOf(selected.toFloat()) }
    val (lens, press) = navigationGlassMotion(selected, touching, dragging, target, longPressed)
    val dark = MaterialTheme.colorScheme.surface.luminance() < .5f
    val rootView = LocalView.current
    val onChoose by rememberUpdatedState(choose)
    val currentSelected by rememberUpdatedState(selected)
    val latest by rememberUpdatedState(listOf(lens, press, if (dark) 1f else 0f))
    val labelNames = listOf("发现", "消息", "我的")
    val icons = listOf("home_outlined", "chat_bubble_outline_rounded", "person_outline")
    val activeIcons = listOf("home_rounded", "chat_bubble_rounded", "person_rounded")
    if (view != null) {
        val optics by rememberUpdatedState(currentGlass())
        DisposableEffect(view) {
            view.failure = {
                failed = true
                state.message = "液态玻璃渲染失败：$it"
            }
            onDispose { view.close() }
        }
        LaunchedEffect(
            view,
            backdrop,
            position,
            dimensions,
            failed,
            sceneColor,
            selectedColor,
            unselectedColor,
            appFontScale,
            systemFontScale,
            translucent,
        ) {
            var lastFrame = 0L
            var previousOptics = optics
            var previousLens = latest[0]
            var previousVelocity = 0f
            var previousRevision = -1L
            var previousValues = emptyList<Float>()
            var previousOrigin = Offset.Unspecified
            var generation = -1
            var lastRead = 0L
            while (isActive && !failed) {
                val frame = withFrameNanos { it }
                val lensVelocity =
                    if (lastFrame == 0L) 0f
                    else (latest[0] - previousLens) * 1_000_000_000f / (frame - lastFrame)
                lastFrame = frame
                previousLens = latest[0]
                if (
                    !view.ready ||
                        dimensions.width == 0 ||
                        labelsLayer.size != dimensions ||
                        selectedLayer.size != dimensions ||
                        !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                )
                    continue
                val values = latest
                val currentGeneration = view.surfaceGeneration
                val origin = backdrop.origin
                val readLabels = currentGeneration != generation
                val readBackground =
                    readLabels ||
                        previousOrigin != origin ||
                        (previousRevision != backdrop.revision && frame - lastRead >= 32_000_000L)
                val custom = optics
                if (!readBackground && previousValues == values && previousVelocity == lensVelocity && custom == previousOptics)
                    continue
                val revision = backdrop.revision
                var background: Bitmap? = null
                var labels: Bitmap? = null
                var activeLabels: Bitmap? = null
                try {
                    if (readBackground) {
                        val sampled =
                            IntSize((dimensions.width + 1) / 2, (dimensions.height + 1) / 2)
                        crop.record(density, direction, sampled) {
                            drawRect(sceneColor)
                            scale(
                                sampled.width.toFloat() / dimensions.width,
                                sampled.height.toFloat() / dimensions.height,
                                Offset.Zero,
                            ) {
                                translate(-position.x + origin.x, -position.y + origin.y) {
                                    drawLayer(backdrop.layer)
                                }
                            }
                        }
                        lastRead = frame
                        background = crop.readGlassBitmap()
                    }
                    if (readLabels) {
                        labels = labelsLayer.readGlassBitmap()
                        activeLabels = selectedLayer.readGlassBitmap()
                    }
                    val done = CompletableDeferred<Boolean>()
                    view.render(
                        background,
                        labels,
                        values[0],
                        values[1],
                        values[2] > 0,
                        density.density,
                        lensVelocity = lensVelocity,
                        selectedLabels = activeLabels,
                        generation = currentGeneration,
                        translucent = translucent || custom != null,
                        custom = custom,
                    ) {
                        done.complete(it)
                    }
                    background = null
                    labels = null
                    activeLabels = null
                    if (done.await()) {
                        visible = true
                        generation = currentGeneration
                        if (readBackground) {
                            previousRevision = revision
                            previousOrigin = origin
                        }
                        previousVelocity = lensVelocity
                        previousOptics = custom
                        previousValues = values
                    } else {
                        generation = -1
                        visible = false
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    failed = true
                    state.message = "液态玻璃背景读取失败"
                } finally {
                    background?.recycle()
                    labels?.recycle()
                    activeLabels?.recycle()
                }
            }
        }
    }
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .padding(
                bottom =
                    maxOf(
                        21.dp,
                        with(density) { WindowInsets.navigationBars.getBottom(density).toDp() },
                    )
            ),
        contentAlignment = Alignment.Center,
    ) {
        val barWidth =
            maxOf(216.dp, minOf(440.dp, maxWidth - 40.dp) * .6f).coerceAtMost(maxWidth - 40.dp)
        Box(Modifier.width(barWidth).height(56.dp)) {
            Box(
                Modifier.requiredSize(barWidth + 40.dp, 86.dp)
                    .align(Alignment.Center)
                    .onGloballyPositioned {
                        position = it.positionInRoot()
                        dimensions = it.size
                    }
            ) {
                if (!dark && (gpu || visible && !failed))
                    Box(
                        Modifier.align(Alignment.Center)
                            .size(barWidth, 56.dp)
                            .glassEdgeShadow(
                                GlassShadow(4.4f, 1.1f, Color.Black.copy(alpha = .033f)),
                                GlassShadow(1.1f, .55f, Color.Black.copy(alpha = .011f)),
                            )
                    )
                if (gpu)
                    BackdropNavigation(
                        backdrop,
                        labelsLayer,
                        selectedLayer,
                        translucent,
                        lens,
                        press,
                        dark,
                        sceneColor,
                        Modifier.fillMaxSize(),
                    )
                else if (view != null)
                    AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
                if (!gpu && (!visible || failed))
                    Surface(
                        Modifier.align(Alignment.Center).size(barWidth, 56.dp),
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border =
                            BorderStroke(
                                if (dark) .75.dp else 1.dp,
                                if (dark) Color.White.copy(alpha = .28f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = .4f),
                            ),
                    ) {}
                GlassTabLabels(barWidth, labelNames, icons, unselectedColor, labelsLayer)
                GlassTabLabels(barWidth, labelNames, activeIcons, selectedColor, selectedLayer)
                if (!gpu && (!visible || failed)) {
                    Box(
                        Modifier.fillMaxSize().drawWithContent {
                            val slot = (barWidth - 8.dp).toPx() / 3
                            val left = (24.dp).toPx() + selected * slot
                            drawRoundRect(
                                (if (dark) Color.White else Color.Black).copy(
                                    alpha = if (translucent && !dark) .08f else 38f / 255
                                ),
                                topLeft = Offset(left, (19.dp).toPx()),
                                size = androidx.compose.ui.geometry.Size(slot, 48.dp.toPx()),
                                cornerRadius =
                                    androidx.compose.ui.geometry.CornerRadius(24.dp.toPx()),
                            )
                            clipRect(right = left) { drawLayer(labelsLayer) }
                            clipRect(left = left + slot) { drawLayer(labelsLayer) }
                            clipRect(left = left, right = left + slot) { drawLayer(selectedLayer) }
                        }
                    )
                }
            }
            Row(
                Modifier.fillMaxSize().pointerInput(density.density) {
                    coroutineScope {
                        val gestureScope = this
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val tracker = VelocityTracker()
                            tracker.addPosition(down.uptimeMillis, down.position)
                            var vertical = false
                            var cancelled = false
                            touching = true
                            dragging = false
                            longPressed = false
                            target = (down.position.x / size.width * 3 - .5f).coerceIn(0f, 2f)
                            val hold = gestureScope.launch {
                                delay(220)
                                longPressed = true
                                dragging = true
                                if (state.preferences.bool("haptics", true))
                                    rootView.performHapticFeedback(
                                        android.view.HapticFeedbackConstants.LONG_PRESS
                                    )
                            }
                            down.consume()
                            try {
                                var releasedAt = down.position
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                    if (change == null || change.isConsumed ||
                                        event.changes.any { it.id != down.id && it.pressed }) {
                                        cancelled = true
                                        break
                                    }
                                    tracker.addPosition(change.uptimeMillis, change.position)
                                    val delta = change.position - down.position
                                    if (delta.getDistance() > 18 * density.density) {
                                        hold.cancel()
                                        if (abs(delta.x) > abs(delta.y)) dragging = true
                                        else if (!dragging) vertical = true
                                    }
                                    if (!vertical)
                                        target = (change.position.x / size.width * 3 - .5f).coerceIn(0f, 2f)
                                    releasedAt = change.position
                                    change.consume()
                                    if (!change.pressed) break
                                }
                                if (!cancelled && !vertical) {
                                    val speed = tracker.calculateVelocity().x / density.density
                                    val slot = floor(releasedAt.x / size.width * 3).toInt().coerceIn(0, 2)
                                    val selectedNow = currentSelected
                                    val chosen =
                                        if (dragging && abs(speed) >= 800 && slot == selectedNow)
                                            (selectedNow + if (speed > 0) 1 else -1).coerceIn(0, 2)
                                        else slot
                                    if (!dragging || chosen != selectedNow) {
                                        if (state.preferences.bool("haptics", true))
                                            rootView.performHapticFeedback(
                                                android.view.HapticFeedbackConstants.CLOCK_TICK
                                            )
                                        onChoose(chosen)
                                    }
                                }
                            } finally {
                                hold.cancel()
                                touching = false
                                dragging = false
                                longPressed = false
                            }
                        }
                    }
                }
            ) {
                labelNames.forEachIndexed { i, label ->
                    Box(
                        Modifier.weight(1f).fillMaxHeight().semantics {
                            contentDescription = label
                            role = Role.Tab
                            this.selected = selected == i
                            onClick {
                                onChoose(i)
                                true
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun GlassTabLabels(
    barWidth: Dp,
    names: List<String>,
    icons: List<String>,
    color: Color,
    layer: GraphicsLayer,
) {
    Box(
        Modifier.fillMaxSize()
            .drawWithContent { layer.record { this@drawWithContent.drawContent() } }
            .clearAndSetSemantics {}
    ) {
        Row(Modifier.align(Alignment.Center).size(barWidth, 56.dp).padding(horizontal = 4.dp)) {
            names.forEachIndexed { index, name ->
                Column(
                    Modifier.weight(1f).fillMaxHeight(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Glyph(icons[index], null, 24.dp, color)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        name,
                        fontSize = 10.5.sp,
                        lineHeight = 11.55.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                        color = color,
                    )
                }
            }
        }
    }
}

internal suspend fun GraphicsLayer.readGlassBitmap(): Bitmap {
    val bitmap = toImageBitmap().asAndroidBitmap()
    if (bitmap.config == Bitmap.Config.ARGB_8888) return bitmap
    return try {
        withContext(Dispatchers.Default) {
            checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
        }
    } finally {
        bitmap.recycle()
    }
}
