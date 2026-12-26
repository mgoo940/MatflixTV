package com.matflixtv.app.ui.live

import androidx.compose.ui.res.stringResource
import com.matflixtv.app.R

import androidx.compose.ui.graphics.drawscope.clipPath
import com.matflixtv.app.ui.theme.LocalGlassBackdrop
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.ThemeColors

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.BlendMode
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import com.matflixtv.app.data.settings.LogoKind
import com.matflixtv.app.data.settings.HeaderSize
import kotlinx.coroutines.flow.first
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.repo.GuideProgramme
import com.matflixtv.app.ui.clockTime
import com.matflixtv.app.ui.duration

private val keptLock = Any()
private val kept = ArrayDeque<Pair<List<Any>, java.lang.ref.SoftReference<List<ImageBitmap>>>>()

/** [make]'s pictures, kept for the next time the same [key] is asked for: drawing the gradients again froze the guide for
 *  about half a second on each return from full screen (Thomson, 20 Dec). Main thread only; never draw on the result. */
internal fun keptBitmaps(key: List<Any>, make: () -> List<ImageBitmap>): List<ImageBitmap> {
    val cached = synchronized(keptLock) { kept.firstOrNull { it.first == key }?.second?.get() }
    val made = cached ?: make()
    synchronized(keptLock) {
        kept.removeAll { it.first == key }
        kept.addFirst(key to java.lang.ref.SoftReference(made))
        while (kept.size > KEPT) kept.removeLast()
    }
    return made
}

/** Releases cached preview backdrop bitmaps under memory pressure. */
internal fun clearKeptBitmaps() = synchronized(keptLock) { kept.clear() }

/** Count of cached preview backdrop entries for diagnostics. */
internal fun keptBitmapCount(): Int = synchronized(keptLock) { kept.size }

private const val KEPT = 3 // a full-screen one is 8 MB

/** Delay before showing the live preview loading overlay so fast channel switches stay seamless. */
internal const val PREVIEW_LOADER_DELAY_MS = 2_000L

/**
 * Pure decision rule for whether a live preview window should dim the frozen previous frame and
 * show the subtle loading indicator. Never fires before [PREVIEW_LOADER_DELAY_MS], never flashes
 * during preview <-> fullscreen transfers of an already-rendered stream, and clears immediately on
 * first video frame, audio-only radio detection, terminal error, or stop.
 */
internal fun shouldShowPreviewLoader(
    state: com.matflixtv.app.player.PreviewLoadState,
    delayElapsed: Boolean,
    visible: Boolean,
    heldForFullScreen: Boolean,
    previewingUrl: String?,
): Boolean {
    if (!visible || heldForFullScreen || !delayElapsed) return false
    if (!state.active || state.firstFrameRendered || state.isRadio || state.failed) return false
    if (previewingUrl != null && state.url != null && previewingUrl != state.url) return false
    return true
}

/** Draws the guide background as it appears at [origin] of a [screen]-sized backdrop, into a bitmap of [size]. */
internal fun backgroundBitmap(colors: ThemeColors, density: androidx.compose.ui.unit.Density, size: Size, origin: Offset, screenSize: Size): ImageBitmap =
    if (origin != Offset.Zero) drawBackground(colors, density, size, origin, screenSize)
    else keptBitmaps(listOf("background", colors, size, screenSize)) { listOf(drawBackground(colors, density, size, origin, screenSize)) }[0]

private fun drawBackground(colors: ThemeColors, density: androidx.compose.ui.unit.Density, size: Size, origin: Offset, screenSize: Size): ImageBitmap {
    val screen = if (screenSize.width > 0f && screenSize.height > 0f) screenSize else size // not measured yet on the first frame
    val img = ImageBitmap(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1))
    CanvasDrawScope().draw(density, androidx.compose.ui.unit.LayoutDirection.Ltr, androidx.compose.ui.graphics.Canvas(img), size) {
        translate(-origin.x, -origin.y) {
            drawRect(Brush.linearGradient(colors.bg, end = Offset(screen.width, screen.height)), size = screen)
            drawRect(Brush.radialGradient(listOf(Color(0x5978A0FF), Color.Transparent), center = Offset(screen.width * .85f, screen.height * .1f), radius = screen.width * .68f), size = screen)
        }
    }
    return img
}

/** The full-screen player still shows the stream over the guide (#78): the preview must not take it yet. */
val LocalHoldPreview = androidx.compose.runtime.compositionLocalOf { false }

/** FADE blends the picture into the background (Glass); NONE is a plain box (Plus); RIM a glass edge (Liquid Glass). */
enum class PreviewEdge { FADE, NONE, RIM }

@Composable
fun Preview(vm: LiveViewModel, visible: Boolean, screen: Size, modifier: Modifier, edge: PreviewEdge = PreviewEdge.FADE,
            /** A flat page's colour (TV Friend), for the corners or the fade: the gradient would show as a lighter square. */ flatBg: Color? = null,
            /** The LIVE tag's distance from the top and right edges (the defaults suit the big Glass preview). */ liveTop: androidx.compose.ui.unit.Dp = 62.dp, liveEnd: androidx.compose.ui.unit.Dp = 45.dp) {
    var origin by remember { mutableStateOf(Offset.Zero) }
    val colors = LocalTheme.current.colors
    Box(modifier.size(530.dp, 300.dp).onGloballyPositioned { origin = it.positionInRoot() }) {
        val holdForFullScreen = LocalHoldPreview.current
        // SurfaceView (PlayerView default): video goes to a hardware overlay, so playing it doesn't redraw the UI.
        if (visible && !holdForFullScreen) {
            val radio = vm.player.formats.collectAsState().value.radio
            AndroidView(
                factory = { ctx -> PlayerView(ctx).apply {
                    useController = false
                    setKeepContentOnPlayerReset(false)
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT // the video surface isn't clipped to the box: zoom would spill a 4:3 picture outside it
                    vm.player.attach(this)
                } },
                // See-through, so the last picture stays up during a channel change; black on radio, or a TV channel's last picture stays under its sound.
                update = { it.setShutterBackgroundColor(if (radio) android.graphics.Color.BLACK else android.graphics.Color.TRANSPARENT) },
                onRelease = { vm.player.detach(it) },
                modifier = Modifier.fillMaxSize(),
            )
        }
        // Delayed live preview loading indicator: preserves seamless switching for the first 2 seconds, then dims the
        // frozen previous frame and shows a non-focusable loading overlay until the first video frame renders.
        val loadState by vm.player.previewLoadState.collectAsState()
        val previewChannel by vm.previewingChannel.collectAsState()
        val previewPlayingUrl by vm.player.playingUrl.collectAsState()
        var loaderDelayElapsed by remember { mutableStateOf(false) }
        androidx.compose.runtime.LaunchedEffect(loadState.generation, loadState.url, loadState.active) {
            loaderDelayElapsed = false
            if (loadState.active && !loadState.firstFrameRendered && !loadState.isRadio && !loadState.failed) {
                kotlinx.coroutines.delay(PREVIEW_LOADER_DELAY_MS)
                loaderDelayElapsed = true
            }
        }
        val showPreviewLoader = shouldShowPreviewLoader(
            state = loadState,
            delayElapsed = loaderDelayElapsed,
            visible = visible,
            heldForFullScreen = holdForFullScreen,
            previewingUrl = previewPlayingUrl,
        )
        if (showPreviewLoader) {
            val strip by vm.strip.collectAsState()
            val channelLabel = previewChannel?.let { com.matflixtv.app.data.catalogue.displayName(it.name, it.customName, strip) }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xA6000000)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 20.dp),
                ) {
                    com.matflixtv.app.ui.Spinner(size = 24.dp, color = Color.White)
                    Text(
                        text = stringResource(R.string.live_preview_loading),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!channelLabel.isNullOrBlank()) {
                        Text(
                            text = channelLabel,
                            fontSize = 12.sp,
                            color = Color(0xCCFFFFFF),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        // Fade the picture into the background (mockup: left and bottom edges) by drawing the matching patch of
        // background over it with a transparency gradient. Static, so it's rasterised once.
        // RIM: the video surface can't be clipped, so the backdrop is painted over the four corners outside the
        // rounded frame (one cached bitmap), then the glass edge. Celestial Glass (no backdrop) paints its gradient there.
        val backdrop = LocalGlassBackdrop.current
        if (edge == PreviewEdge.RIM) Box(Modifier.fillMaxSize().drawWithCache {
            val bg = if (backdrop == null && flatBg == null) backgroundBitmap(colors, this, size, origin, screen) else null
            val r = 16.dp.toPx()
            val frame = androidx.compose.ui.graphics.Path().apply { addRoundRect(androidx.compose.ui.geometry.RoundRect(0f, 0f, size.width, size.height, r, r)) }
            val corners = ImageBitmap(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1))
            CanvasDrawScope().draw(this, layoutDirection, androidx.compose.ui.graphics.Canvas(corners), size) {
                clipPath(frame, androidx.compose.ui.graphics.ClipOp.Difference) {
                    if (flatBg != null) drawRect(flatBg) else if (bg != null) drawImage(bg) else translate(-origin.x, -origin.y) { drawImage(backdrop!!.sharp) }
                }
            }
            onDrawBehind { drawImage(corners) }
        }.border(1.dp, Brush.linearGradient(listOf(Color(0xB3FFFFFF), Color(0x26FFFFFF))), RoundedCornerShape(16.dp)))
        if (edge == PreviewEdge.FADE) Box(Modifier.fillMaxSize().drawWithCache {
            if (screen == Size.Zero) return@drawWithCache onDrawBehind {} // not measured yet: it would all be drawn twice
            val (left, bottom) = keptBitmaps(listOfNotNull("fade", colors, size, origin, screen, flatBg)) {
                val bg = if (flatBg == null) drawBackground(colors, this, size, origin, screen) else null
                val left = ImageBitmap(size.width.toInt(), size.height.toInt())
                CanvasDrawScope().draw(this, layoutDirection, androidx.compose.ui.graphics.Canvas(left), size) {
                    if (bg != null) drawImage(bg) else drawRect(flatBg!!)
                    drawRect(Brush.horizontalGradient(0f to Color.Black, .45f to Color.Transparent), blendMode = BlendMode.DstIn)
                }
                val bottom = ImageBitmap(size.width.toInt(), size.height.toInt())
                CanvasDrawScope().draw(this, layoutDirection, androidx.compose.ui.graphics.Canvas(bottom), size) {
                    if (bg != null) drawImage(bg) else drawRect(flatBg!!)
                    drawRect(Brush.verticalGradient(.6f to Color.Transparent, 1f to Color.Black), blendMode = BlendMode.DstIn)
                }
                listOf(left, bottom)
            }
            onDrawBehind { drawImage(left); drawImage(bottom) }
        })
        // Not over catch-up (#140: it keeps playing here after Back).
        if (previewChannel != null && vm.settings.collectAsState().value.showLiveBadge) Row(
            Modifier.align(Alignment.TopEnd).padding(top = liveTop, end = liveEnd).clip(RoundedCornerShape(10.dp)) // below the line under the clock: playlist name, ping (it sat over it)
                .background(Color(0x59000000)).padding(horizontal = 7.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(5.dp).clip(CircleShape).background(Color(0xFFFF3B3B)))
            Text(stringResource(R.string.live_badge_live), fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
        }
    }
}

/** A header title too long for its space scrolls, at most [MARQUEE_TIMES] times (#61), so the screen doesn't keep redrawing.
 *  Keyed on the text: each new title gets its own scrolls. */
@Composable
private fun HeaderTitle(text: String, fontSize: androidx.compose.ui.unit.TextUnit, modifier: Modifier, fontWeight: FontWeight? = null) = androidx.compose.runtime.key(text) {
    Text(text, fontSize = fontSize, fontWeight = fontWeight, color = Color.White, maxLines = 1,
        overflow = androidx.compose.ui.text.style.TextOverflow.Clip,
        modifier = modifier.marquee(MARQUEE_TIMES))
}

@Composable
fun Hero(ch: ChannelEntity?, name: String, progs: List<GuideProgramme>, now: Long, logoSource: List<LogoKind>, badges: List<String>, modifier: Modifier,
         size: HeaderSize = HeaderSize.LARGE, /** The highlighted programme's time (a later one after Right). */ at: Long = now,
         /** Celestial Glass: title, meta line and description stacked across the hero's width (Sky Glass style). */ sky: Boolean = false,
         /** The channel name beside a logo that stands alone (#20); small headers already have the title there. */ showName: Boolean = false,
         /** Sky: description lines when the caller has more room than the header size gives (TV Friend). */ descLines: Int? = null) {
    if (ch == null) return
    val cur = progs.firstOrNull { it.start <= at && at < it.stop }
    val later = cur != null && cur.start > now
    val aired = cur != null && cur.stop <= now // catch-up: a past programme highlighted
    // Medium/Small: the description sits to the right of the title instead of under it, where it wouldn't fit.
    val beside = size != HeaderSize.LARGE && !sky
    // The header's title follows Header size (Large header = large title); Title size scales the rows.
    val ts = com.matflixtv.app.data.settings.TitleSize.valueOf(size.name).scale
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(24.dp)) { Column(if (beside) Modifier.width(300.dp) else Modifier) {
        // Sky, Small: a smaller logo so logo row, meta line and one description line fit the small header.
        val logo = @Composable {
            // The header's height is fixed: Medium has room for Large, Small for no more.
            val max = when (size) { HeaderSize.LARGE -> Float.MAX_VALUE; HeaderSize.MEDIUM -> 1.35f; HeaderSize.SMALL -> 1f }
            if (sky && size == HeaderSize.SMALL) com.matflixtv.app.ui.HeaderLogo(ch, logoSource, 50.dp, 36.dp, max) else com.matflixtv.app.ui.HeaderLogo(ch, logoSource, 60.dp, 43.dp, max)
        }
        // Small header: logo beside a smaller title, so the hero fits in ~75dp.
        // Sky, Medium: the same, so the description fits under the meta line.
        if (size == HeaderSize.SMALL || sky && size == HeaderSize.MEDIUM) Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(bottom = if (sky && size == HeaderSize.SMALL) 2.dp else 5.dp)) {
            logo()
            HeaderTitle(cur?.title ?: name, fontSize = 31.sp * ts, modifier = Modifier.padding(start = 12.dp))
        } else {
            if (showName) Row(verticalAlignment = Alignment.CenterVertically) {
                logo()
                HeaderTitle(name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 12.dp))
            } else logo()
            HeaderTitle(cur?.title ?: name, fontSize = 31.sp * ts, modifier = Modifier.padding(top = 9.dp, bottom = 5.dp))
        }
        // Flow: in a narrow hero (TV Friend with the categories docked) the badges go under the times instead of cutting them.
        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(3.dp),
            itemVerticalAlignment = Alignment.CenterVertically) {
            if (cur?.fromName == true) Unit // its title is the channel name: no made-up day-long times under it
            else if (cur != null) {
                Text(duration(cur.stop - cur.start).let { dur ->
                    val at = clockTime(cur.start)
                    if (later) stringResource(R.string.live_hero_starts_at, dur, at) else if (aired) stringResource(R.string.live_hero_aired_at, dur, at) else stringResource(R.string.live_hero_started_at, dur, at)
                } +
                    (if (aired && com.matflixtv.app.ui.dayDate(cur.start) != com.matflixtv.app.ui.dayDate(now)) " · ${com.matflixtv.app.ui.dayDate(cur.start)}" else "") + if (badges.isNotEmpty()) " ·" else "",
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                // One line: a long name must not wrap "No guide information" down over the timeline.
                Text(name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                Text(stringResource(R.string.live_no_guide_info), fontSize = 13.sp, color = LocalTheme.current.colors.muted, maxLines = 1, softWrap = false)
            }
            badges.forEach { b ->
                Text(b, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1, softWrap = false,
                    modifier = Modifier.border(1.dp, Color(0xB3FFFFFF), RoundedCornerShape(3.dp)).padding(horizontal = 4.dp, vertical = 1.dp))
            }
        }
        if (size == HeaderSize.LARGE || sky) cur?.desc?.let {
            com.matflixtv.app.ui.ScrollingText(it, fontSize = 14.sp, lineHeight = 19.sp, color = Color(0xFFEAF0FF),
                maxLines = if (!sky) (if (com.matflixtv.app.ui.LocalLogoScale.current > 1.35f) 2 else 3) else descLines ?: if (size == HeaderSize.SMALL) 1 else 2,
                modifier = Modifier.padding(top = if (sky && size != HeaderSize.LARGE) 2.dp else 7.dp))
        }
        if (cur != null && !cur.fromName && !later && !aired && size != HeaderSize.SMALL) {
            val f = ((now - cur.start).toFloat() / (cur.stop - cur.start)).coerceIn(0f, 1f)
            Box(Modifier.padding(top = 9.dp).size(210.dp, 2.5.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x24FFFFFF))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(f).background(Color.White))
            }
        }
    }
        if (beside) cur?.desc?.let {
            com.matflixtv.app.ui.ScrollingText(it, fontSize = 14.sp, lineHeight = 19.sp, color = Color(0xFFEAF0FF), maxLines = if (size == HeaderSize.SMALL) 3 else 6,
                modifier = Modifier.weight(1f).padding(top = 4.dp))
        }
    }
}

/** The hero's programmes: from the listed category's map, or (#186) loaded on their own for a focused channel from another category. */
@Composable
fun heroProgrammes(vm: LiveViewModel, ch: ChannelEntity?, programmes: Map<Long, List<GuideProgramme>>, listed: List<ChannelEntity>): List<GuideProgramme> {
    val outside = ch != null && listed.none { it.id == ch.id }
    val own = androidx.compose.runtime.produceState<List<GuideProgramme>?>(null, ch?.id, outside) {
        value = if (outside && ch != null) vm.windowProgrammes(ch) else null
    }.value
    val now = if (outside) own else programmes[ch?.id]
    // #226: while a category change reloads them, keep showing this channel's last programmes (no "no guide information" flash).
    val last = androidx.compose.runtime.remember { arrayOfNulls<Pair<Long, List<GuideProgramme>>>(1) }
    if (ch != null && !now.isNullOrEmpty()) last[0] = ch.id to now
    return now?.takeIf { it.isNotEmpty() } ?: last[0]?.takeIf { it.first == ch?.id }?.second.orEmpty()
}
