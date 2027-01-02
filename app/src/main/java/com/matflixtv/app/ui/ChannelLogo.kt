package com.matflixtv.app.ui

import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.res.stringResource
import com.matflixtv.app.R

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.tv.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import com.matflixtv.app.data.db.ChannelEntity
import com.matflixtv.app.data.logos.shownLogos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.matflixtv.app.data.settings.LogoKind

/** Appearance > Channel numbers, provided once at the root. */
val LocalShowNumbers = androidx.compose.runtime.staticCompositionLocalOf { false }
/** Settings › Channels & categories › Hold to jump (#35). */
val LocalRailHoldJump = androidx.compose.runtime.staticCompositionLocalOf { true }
/** #203: the channel count beside each category name. */
val LocalShowCategoryCounts = androidx.compose.runtime.staticCompositionLocalOf { true }
/** #188: the hold-key hint texts in the guides and category lists. */
val LocalShowNavHints = androidx.compose.runtime.staticCompositionLocalOf { true }
/** #129: the rail's hold jump is on Left/Right; their short presses then act on release. */
val LocalRailHoldSides = androidx.compose.runtime.staticCompositionLocalOf { false }

/** Appearance › Title size: multiply a title's sp by this (font scale itself stays pinned to 1.0). */
val LocalTitleScale = androidx.compose.runtime.staticCompositionLocalOf { 1f }
/** Appearance › Movies & Series › Title size: the same for movie and series titles. */
val LocalVodTitleScale = androidx.compose.runtime.staticCompositionLocalOf { 1f }
/** Movies & Series › Remove title prefixes: display-only prefix stripping on movie/series titles. */
val LocalRemoveVodTitlePrefixes = androidx.compose.runtime.staticCompositionLocalOf { false }
/** Provider IDs belonging to Matflix TV IPTV playlists (for display-only quality prefix removal). */
val LocalMatflixProviderIds = androidx.compose.runtime.staticCompositionLocalOf<Set<Long>> { emptySet() }
/** Movies & Series › TMDB ratings: the user's key while it's on (the score line on posters), else null. */
val LocalTmdbKey = androidx.compose.runtime.staticCompositionLocalOf<String?> { null }

/** Display-only title for a movie or series, respecting [LocalRemoveVodTitlePrefixes] and Matflix TV quality prefix removal without mutating stored data. */
@Composable
fun com.matflixtv.app.ui.vod.VodItem.displayTitle(): String = displayTitleOf(this)

@Composable
fun displayTitleOf(item: com.matflixtv.app.ui.vod.VodItem): String =
    com.matflixtv.app.data.catalogue.cleanVodDisplayTitle(
        raw = item.name,
        removePrefixes = LocalRemoveVodTitlePrefixes.current,
        removeQualityPrefixes = item.providerId in LocalMatflixProviderIds.current,
    )

/** Appearance › Live TV › Channel logo size (#80). */
/** Pause at each end of a scrolling description (Appearance › Live TV). */
val LocalDescScrollMs = androidx.compose.runtime.staticCompositionLocalOf { 3_000L }
val LocalLogoScale = androidx.compose.runtime.staticCompositionLocalOf { 1f }

/** Playback › Catch-up; off hides every catch-up control (clock icons, past programmes, Restart, held Left). */
var catchUpOn by androidx.compose.runtime.mutableStateOf(true)
/** Channels › Automatically link catch-up sources: cached map of channelId -> linked donor archiveDays (empty when off). */
var linkedCatchUpDays by androidx.compose.runtime.mutableStateOf<Map<Long, Int>>(emptyMap())
/** Native provider archive days when available, else linked donor archive days when automatic linking is enabled. */
val com.matflixtv.app.data.db.ChannelEntity.effectiveArchiveDays: Int?
    get() = archiveDays?.takeIf { it > 0 } ?: linkedCatchUpDays[id]?.takeIf { it > 0 }
val com.matflixtv.app.data.db.ChannelEntity.hasCatchUp get() = catchUpOn && effectiveArchiveDays != null

/** A header's logo, [width] x [height] at the Medium size; [maxScale]: how much bigger its header has room for. */
@Composable
fun HeaderLogo(ch: ChannelEntity, source: List<LogoKind>, width: androidx.compose.ui.unit.Dp, height: androidx.compose.ui.unit.Dp, maxScale: Float = Float.MAX_VALUE, fontSize: TextUnit = 16.sp) {
    val k = logoScale(LocalLogoScale.current, maxScale)
    ChannelLogo(ch, source, Modifier.size(width * k, height * k).padding(4.dp), fontSize)
}

/** [size] as far as [room] allows: a header with less room shrinks the steps, so Large is still between Medium and X-Large. */
internal fun logoScale(size: Float, room: Float) =
    1f + (size - 1f) * ((room - 1f) / (com.matflixtv.app.data.settings.LogoSize.XLARGE.scale - 1f)).coerceIn(0f, 1f)

/** The channel's logo per the Channel logos setting; the number tile while loading, on error and when there is none. */
@Composable
fun ChannelLogo(ch: ChannelEntity, source: List<LogoKind>, modifier: Modifier = Modifier, fontSize: TextUnit = 16.sp,
    /** Shown instead of the number tile while loading or on error. */ fallback: (@Composable () -> Unit)? = null) {
    val tile = fallback ?: @Composable {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text((ch.customNumber ?: ch.number)?.toString()?.takeIf { LocalShowNumbers.current } ?: stringResource(R.string.live_logo_tv), fontSize = fontSize, fontWeight = FontWeight.Bold, color = Color.White)
        }
    }
    val urls = shownLogos(ch, source)
    var tried by remember(urls) { mutableIntStateOf(0) } // failed loads so far: e.g. tv-logos unreachable → playlist logo
    val url = urls.getOrNull(tried)
    if (url == null) Box(modifier) { tile() }
    else SubcomposeAsyncImage(url, null, modifier, contentScale = ContentScale.Fit, loading = { tile() }, error = { tile() },
        onError = { if (tried < urls.size) tried++ })
}
