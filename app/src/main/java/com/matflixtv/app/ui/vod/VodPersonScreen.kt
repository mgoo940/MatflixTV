package com.matflixtv.app.ui.vod

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.tv.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.matflixtv.app.R
import com.matflixtv.app.data.addons.CreditRole
import com.matflixtv.app.data.addons.TmdbPerson
import com.matflixtv.app.ui.FocusBox
import com.matflixtv.app.ui.theme.LocalTheme
import com.matflixtv.app.ui.theme.themeBackground

/** Circular portrait card used in the Cast & Crew row on Movie and Series detail screens. */
@Composable
internal fun PersonCreditCard(
    person: TmdbPerson,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val roleLabel = when (person.role) {
        CreditRole.DIRECTOR -> stringResource(R.string.vod_role_director)
        CreditRole.PRODUCER -> stringResource(R.string.vod_role_producer)
        CreditRole.CAST -> person.subtitle
    }
    FocusBox(
        onClick = onClick,
        onFocused = {},
        modifier = modifier
            .width(104.dp)
            .testTag("vod_person_card_${person.id}"),
    ) { focused ->
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .graphicsLayer {
                        val s = if (focused) 1.08f else 1f
                        scaleX = s
                        scaleY = s
                    }
                    .border(2.dp, if (focused) Color.White else Color.Transparent, CircleShape)
                    .padding(3.dp)
                    .size(76.dp)
                    .clip(CircleShape)
                    .background(LocalTheme.current.colors.vodCard),
            ) {
                Text(
                    text = personInitials(person.name),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LocalTheme.current.colors.muted,
                )
                person.profileUrl?.let { url ->
                    AsyncImage(
                        model = url,
                        contentDescription = person.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Spacer(Modifier.height(7.dp))
            Text(
                text = person.name,
                fontSize = 11.5.sp,
                fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Medium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            if (!roleLabel.isNullOrBlank()) {
                Text(
                    text = roleLabel,
                    fontSize = 10.sp,
                    color = LocalTheme.current.colors.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** Cast, director & producer filmography page showing matching playable titles from enabled playlists. */
@Composable
fun VodPersonScreen(
    vm: VodViewModel,
    person: TmdbPerson,
    onOpen: (VodItem) -> Unit,
) {
    val state by vm.personState.collectAsState()
    val firstPoster = remember(person.id) { FocusRequester() }
    val retryFocus = remember(person.id) { FocusRequester() }

    LaunchedEffect(person.id) {
        vm.loadPerson(person)
    }

    androidx.compose.runtime.DisposableEffect(person.id) {
        onDispose { vm.cancelPersonLoad(person.id) }
    }

    val current = state?.takeIf { it.person.id == person.id }
    val status = current?.status ?: PersonFilmographyStatus.LOADING
    val starring = current?.starring.orEmpty()
    val directedProduced = current?.directedProduced.orEmpty()
    val hasAny = starring.isNotEmpty() || directedProduced.isNotEmpty()

    LaunchedEffect(person.id, status, hasAny) {
        when (status) {
            PersonFilmographyStatus.LOADED -> if (hasAny) {
                withFrameNanos { }
                runCatching { firstPoster.requestFocus() }
            }
            PersonFilmographyStatus.ERROR -> {
                withFrameNanos { }
                runCatching { retryFocus.requestFocus() }
            }
            else -> Unit
        }
    }

    val roleHeading = when (person.role) {
        CreditRole.DIRECTOR -> stringResource(R.string.vod_role_director)
        CreditRole.PRODUCER -> stringResource(R.string.vod_role_producer)
        CreditRole.CAST -> person.subtitle
    }

    Box(
        Modifier
            .fillMaxSize()
            .themeBackground(LocalTheme.current.colors.vodBg)
            .testTag("vod_person_screen"),
    ) {
        LazyColumn(
            contentPadding = PaddingValues(top = 48.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "header") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 50.dp),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(92.dp)
                            .clip(CircleShape)
                            .background(LocalTheme.current.colors.vodCard)
                            .border(1.5.dp, Color(0x33FFFFFF), CircleShape),
                    ) {
                        Text(
                            text = personInitials(person.name),
                            fontSize = 26.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = LocalTheme.current.colors.muted,
                        )
                        person.profileUrl?.let { url ->
                            AsyncImage(
                                model = url,
                                contentDescription = person.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    Spacer(Modifier.width(20.dp))
                    Column {
                        Text(
                            text = person.name,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!roleHeading.isNullOrBlank()) {
                            Text(
                                text = roleHeading,
                                fontSize = 13.sp,
                                color = LocalTheme.current.colors.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                }
            }

            when (status) {
                PersonFilmographyStatus.LOADING -> {
                    item(key = "loading") {
                        Text(
                            text = stringResource(R.string.vod_person_loading),
                            fontSize = 13.sp,
                            color = LocalTheme.current.colors.muted,
                            modifier = Modifier
                                .padding(horizontal = 50.dp)
                                .testTag("vod_person_loading"),
                        )
                    }
                }
                PersonFilmographyStatus.ERROR -> {
                    item(key = "error") {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier
                                .padding(horizontal = 50.dp)
                                .testTag("vod_person_error"),
                        ) {
                            Text(
                                text = stringResource(R.string.vod_person_error),
                                fontSize = 14.sp,
                                color = LocalTheme.current.colors.muted,
                            )
                            Btn(
                                text = stringResource(R.string.vod_person_retry),
                                modifier = Modifier
                                    .focusRequester(retryFocus)
                                    .testTag("vod_person_retry_button"),
                            ) {
                                vm.loadPerson(person, forceRetry = true)
                            }
                        }
                    }
                }
                PersonFilmographyStatus.EMPTY -> {
                    item(key = "empty") {
                        Text(
                            text = stringResource(R.string.vod_person_no_matches),
                            fontSize = 14.sp,
                            color = LocalTheme.current.colors.muted,
                            modifier = Modifier
                                .padding(horizontal = 50.dp)
                                .testTag("vod_person_empty"),
                        )
                    }
                }
                PersonFilmographyStatus.LOADED -> {
                    if (starring.isNotEmpty()) {
                        item(key = "starring") {
                            PersonTitleRow(
                                title = stringResource(R.string.vod_person_starring),
                                items = starring,
                                firstRequester = firstPoster,
                                rowTag = "vod_person_starring_row",
                                onOpen = onOpen,
                            )
                        }
                    }
                    if (directedProduced.isNotEmpty()) {
                        item(key = "directed_produced") {
                            PersonTitleRow(
                                title = stringResource(R.string.vod_person_directed_produced),
                                items = directedProduced,
                                firstRequester = if (starring.isEmpty()) firstPoster else null,
                                rowTag = "vod_person_crew_row",
                                onOpen = onOpen,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PersonTitleRow(
    title: String,
    items: List<VodItem>,
    firstRequester: FocusRequester?,
    rowTag: String,
    onOpen: (VodItem) -> Unit,
) {
    Column(Modifier.testTag(rowTag)) {
        Text(
            text = title,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
            modifier = Modifier.padding(start = 50.dp, bottom = 6.dp),
        )
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(11.dp),
            contentPadding = PaddingValues(start = 50.dp, end = 50.dp, top = 6.dp, bottom = 6.dp),
        ) {
            itemsIndexed(items, key = { _, m -> "${m.kind}:${m.providerId}:${m.id}" }) { idx, m ->
                Poster(
                    item = m,
                    onFocused = {},
                    onClick = { onOpen(m) },
                    modifier = if (idx == 0 && firstRequester != null) Modifier.focusRequester(firstRequester) else Modifier,
                )
            }
        }
    }
}

private fun personInitials(name: String): String {
    val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
        parts.isEmpty() -> "?"
        parts.size == 1 -> parts[0].take(2).uppercase()
        else -> "${parts.first().first()}${parts.last().first()}".uppercase()
    }
}
