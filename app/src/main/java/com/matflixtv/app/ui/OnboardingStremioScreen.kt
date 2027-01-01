package com.matflixtv.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.matflixtv.app.R
import com.matflixtv.app.ui.settings.ServerFlowStepBody
import com.matflixtv.app.ui.settings.ServerLibrariesSelector
import com.matflixtv.app.ui.settings.ServerStep
import com.matflixtv.app.ui.settings.SettingRow
import com.matflixtv.app.ui.settings.StremioAddFlow
import com.matflixtv.app.ui.settings.serverStepHeader
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.style.TextAlign
import com.matflixtv.app.ui.subscription.SubGreen
import com.matflixtv.app.ui.subscription.SubGreenTint
import com.matflixtv.app.ui.theme.LocalTheme

/**
 * Optional initial-setup step positioned after Languages/Countries and Favourites,
 * immediately before entering Matflix TV.
 *
 * Reuses [StremioAddFlow] directly so automatic Matflix TV Stremio authentication, QR code linking,
 * device code linking, email/password sign-in, add-on discovery, catalogue selection, and secure
 * account persistence behave identically to Settings › Media Servers › Stremio.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun OnboardingStremioScreen(
    flow: StremioAddFlow,
    onLinked: () -> Unit,
    onSkip: () -> Unit,
    autoLinkPlaylistId: Long? = null,
    autoLinkConsent: Boolean = false,
) {
    val step by flow.step.collectAsState()
    val autoLinkFailed by flow.autoLinkFailed.collectAsState()
    val colors = LocalTheme.current.colors
    val scope = rememberCoroutineScope()
    val linkFocus = remember { FocusRequester() }
    val skipFocus = remember { FocusRequester() }
    val stepFirstFocus = remember { FocusRequester() }
    val continueFocus = remember { FocusRequester() }
    val autoNextFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }
    var onSkipButton by remember { mutableStateOf(false) }
    var autoAttempted by rememberSaveable(autoLinkPlaylistId) { mutableStateOf(false) }

    // Attempt automatic Matflix TV Stremio authentication at most once per onboarding session when consented.
    LaunchedEffect(autoLinkPlaylistId, autoLinkConsent) {
        if (autoLinkConsent && autoLinkPlaylistId != null && !autoAttempted && flow.step.value == null) {
            autoAttempted = true
            flow.startAutoLink(autoLinkPlaylistId)
        }
    }

    // Cancel any active linking/polling request if the user leaves this screen (except while committing/importing).
    DisposableEffect(flow) {
        onDispose {
            val cur = flow.step.value
            if (cur !is ServerStep.Adding && cur !is ServerStep.SettingUpStremio) flow.cancel()
        }
    }

    // Complete onboarding automatically once Stremio linking and sync succeed.
    LaunchedEffect(step) {
        if (step is ServerStep.Done) {
            flow.cancel()
            onLinked()
        }
    }

    // Focus management: AutoConnected focuses Next; intro focuses "Link Stremio account"; Libraries focuses bottom-right Continue;
    // other linking steps focus their primary control or Cancel.
    LaunchedEffect(step?.javaClass) {
        if (step is ServerStep.AutoConnecting || step is ServerStep.SettingUpStremio) return@LaunchedEffect
        val target = when (step) {
            null -> linkFocus
            is ServerStep.AutoConnected -> autoNextFocus
            is ServerStep.Libraries -> continueFocus
            is ServerStep.Code, is ServerStep.SignIn, is ServerStep.ConfirmReconnect, is ServerStep.ConfirmAccountReplace, is ServerStep.Failed -> stepFirstFocus
            is ServerStep.Working, is ServerStep.Adding -> cancelFocus
            else -> cancelFocus
        }
        for (i in 0 until 8) {
            withFrameNanos { }
            if (runCatching { target.requestFocus() }.isSuccess) return@LaunchedEffect
        }
        runCatching { cancelFocus.requestFocus() }
    }

    fun stay(then: () -> Unit) {
        runCatching { cancelFocus.requestFocus() }
        then()
    }

    fun skipNow() {
        val current = flow.step.value
        if (current !is ServerStep.Adding && current !is ServerStep.SettingUpStremio) {
            val alreadyLinked = current is ServerStep.Libraries && current.provider.id != 0L
            flow.cancel()
            if (alreadyLinked) onLinked() else onSkip()
        }
    }

    BackHandler {
        val current = flow.step.value
        when {
            current is ServerStep.Adding || current is ServerStep.SettingUpStremio -> Unit // avoid interrupting an in-progress provider commit/sync
            current is ServerStep.AutoConnecting -> flow.cancel() // allow leaving slow auto-connect to manual options
            current is ServerStep.AutoConnected -> flow.proceedFromAutoConnected()
            current is ServerStep.Libraries && current.provider.id != 0L -> onLinked()
            current != null -> flow.cancel() // stop polling immediately and return to intro choice
            onSkipButton -> onSkip()
            else -> runCatching { skipFocus.requestFocus() }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 48.dp, vertical = 28.dp),
    ) {
        // Heading keeps LOGO_ROOM on the right so nothing ever overlaps SetupLogo().
        Column(Modifier.padding(end = LOGO_ROOM)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.pl_stremio_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color.White,
                    modifier = Modifier.testTag("onboarding_stremio_title"),
                )
                Box(
                    Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.accent.copy(alpha = 0.22f))
                        .border(1.dp, colors.accent.copy(alpha = 0.70f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 3.dp)
                        .testTag("onboarding_stremio_optional_badge"),
                ) {
                    Text(
                        stringResource(R.string.pl_stremio_optional),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                }
            }
            Text(
                stringResource(R.string.pl_stremio_expl),
                fontSize = 14.sp,
                color = colors.muted,
                modifier = Modifier.widthIn(max = 760.dp).padding(top = 4.dp),
            )
        }

        val current = step
        if (current is ServerStep.AutoConnecting || current is ServerStep.SettingUpStremio) {
            val isSettingUp = current is ServerStep.SettingUpStremio
            StremioStatusLoadingCard(
                title = stringResource(if (isSettingUp) R.string.pl_stremio_setting_up_title else R.string.pl_stremio_auto_connecting_title),
                body = stringResource(if (isSettingUp) R.string.pl_stremio_setting_up_body else R.string.pl_stremio_auto_connecting_body),
                containerTag = if (isSettingUp) "onboarding_stremio_setting_up" else "onboarding_stremio_auto_connecting",
                titleTag = if (isSettingUp) "onboarding_stremio_setting_up_title" else "onboarding_stremio_auto_connecting_title",
                bodyTag = if (isSettingUp) "onboarding_stremio_setting_up_body" else "onboarding_stremio_auto_connecting_body",
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        } else if (current is ServerStep.AutoConnected) {
            StremioConnectedConfirmationCard(
                partialNotice = current.partialNotice,
                isMatflixPremium = current.isMatflixPremium,
                nextFocus = autoNextFocus,
                onNext = { flow.proceedFromAutoConnected() },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        } else if (current == null) {
            if (autoLinkFailed) {
                Box(
                    modifier = Modifier
                        .padding(top = 16.dp)
                        .widthIn(max = 760.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x22FFFFFF))
                        .border(1.dp, Color(0x38FFFFFF), RoundedCornerShape(10.dp))
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .testTag("onboarding_stremio_auto_failed_notice"),
                ) {
                    Text(
                        text = stringResource(R.string.pl_stremio_auto_failed_notice),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = Color(0xE6FFFFFF),
                    )
                }
                Spacer(Modifier.height(14.dp))
            } else {
                Spacer(Modifier.height(22.dp))
            }
            StremioBenefitsCard(Modifier.widthIn(max = 760.dp))
            Spacer(Modifier.height(24.dp))
            Row(
                Modifier.focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OnboardingPrimaryActionButton(
                    label = stringResource(R.string.pl_stremio_link_action),
                    modifier = Modifier
                        .focusRequester(linkFocus)
                        .testTag("onboarding_stremio_link_button"),
                    onClick = { flow.start() },
                )
                OnboardingSecondaryActionButton(
                    label = stringResource(R.string.pl_stremio_skip_action),
                    modifier = Modifier
                        .focusRequester(skipFocus)
                        .onFocusChanged { onSkipButton = it.isFocused }
                        .testTag("onboarding_stremio_skip_button"),
                    onClick = ::skipNow,
                )
            }
            Text(
                stringResource(R.string.pl_stremio_not_required),
                fontSize = 12.sp,
                color = colors.muted,
                modifier = Modifier.padding(top = 12.dp).testTag("onboarding_stremio_not_required"),
            )
        } else if (current is ServerStep.Libraries) {
            val (stepTitle, stepExpl) = serverStepHeader(flow, current)
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(top = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SettingRow(
                    title = stepTitle,
                    explanation = stepExpl,
                    value = null,
                    modifier = Modifier
                        .widthIn(max = 760.dp)
                        .focusProperties { canFocus = false }
                        .testTag("onboarding_stremio_step_header"),
                    busy = false,
                    info = true,
                ) {}
                ServerLibrariesSelector(
                    flow = flow,
                    step = current,
                    continueFocus = continueFocus,
                    continueEnabled = true,
                    onContinue = { stay { flow.add() } },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    leadingActions = {
                        OnboardingSecondaryActionButton(
                            label = stringResource(R.string.live_cancel),
                            modifier = Modifier
                                .focusRequester(cancelFocus)
                                .testTag("onboarding_stremio_cancel_button"),
                            onClick = { flow.cancel() },
                        )
                        OnboardingSecondaryActionButton(
                            label = stringResource(R.string.pl_stremio_skip_action),
                            modifier = Modifier.testTag("onboarding_stremio_skip_button"),
                            onClick = ::skipNow,
                        )
                    },
                )
            }
        } else {
            val (stepTitle, stepExpl) = serverStepHeader(flow, current)
            Column(
                Modifier
                    .weight(1f)
                    .widthIn(max = 760.dp)
                    .padding(top = 16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SettingRow(
                    title = stepTitle,
                    explanation = stepExpl,
                    value = null,
                    modifier = Modifier
                        .focusProperties { canFocus = false }
                        .testTag("onboarding_stremio_step_header"),
                    busy = current is ServerStep.Working || current is ServerStep.Adding,
                    info = true,
                ) {}
                ServerFlowStepBody(
                    flow = flow,
                    step = current,
                    scope = scope,
                    stay = ::stay,
                    firstFocus = if (current is ServerStep.Failed) null else stepFirstFocus,
                )
                if (current is ServerStep.Failed) {
                    SettingRow(
                        title = stringResource(R.string.pl_stremio_retry_action),
                        explanation = "",
                        value = null,
                        modifier = Modifier
                            .focusRequester(stepFirstFocus)
                            .testTag("onboarding_stremio_retry_button"),
                    ) { stay { flow.start() } }
                    SettingRow(
                        title = stringResource(flow.usePasswordRes),
                        explanation = "",
                        value = null,
                        modifier = Modifier.testTag("onboarding_stremio_retry_password_button"),
                    ) { stay { flow.usePassword() } }
                }
            }
            Row(
                Modifier
                    .padding(top = 14.dp)
                    .focusGroup(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OnboardingSecondaryActionButton(
                    label = stringResource(R.string.live_cancel),
                    enabled = current !is ServerStep.Adding,
                    modifier = Modifier
                        .focusRequester(cancelFocus)
                        .testTag("onboarding_stremio_cancel_button"),
                    onClick = { flow.cancel() },
                )
                OnboardingSecondaryActionButton(
                    label = stringResource(R.string.pl_stremio_skip_action),
                    enabled = current !is ServerStep.Adding,
                    modifier = Modifier.testTag("onboarding_stremio_skip_button"),
                    onClick = ::skipNow,
                )
            }
        }
    }
}

/** Shared Celestial Glass loading card used while authenticating or importing Stremio catalogues. */
@Composable
internal fun StremioStatusLoadingCard(
    title: String,
    body: String,
    containerTag: String,
    modifier: Modifier = Modifier,
    titleTag: String = "${containerTag}_title",
    bodyTag: String = "${containerTag}_body",
) {
    val colors = LocalTheme.current.colors
    Box(
        modifier = modifier.testTag(containerTag),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 380.dp, max = 560.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0x660B111C))
                .border(1.dp, Color(0x2EFFFFFF), RoundedCornerShape(16.dp))
                .padding(horizontal = 36.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Spinner(size = 38.dp, color = colors.accent)
            Text(
                text = title,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag(titleTag),
            )
            Text(
                text = body,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = colors.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag(bodyTag),
            )
        }
    }
}

/** Shared green-tick confirmation card shown after automatic or manual Stremio account linking & catalogue import. */
@Composable
internal fun StremioConnectedConfirmationCard(
    partialNotice: String?,
    isMatflixPremium: Boolean = false,
    nextFocus: FocusRequester,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalTheme.current.colors
    Box(
        modifier = modifier.testTag("onboarding_stremio_auto_connected"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 420.dp, max = 600.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0x660B111C))
                .border(1.dp, SubGreen.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
                .padding(horizontal = 36.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(SubGreenTint)
                    .border(1.5.dp, SubGreen, CircleShape)
                    .testTag("onboarding_stremio_success_tick"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "✓",
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    color = SubGreen,
                )
            }
            Text(
                text = stringResource(R.string.pl_stremio_auto_connected_title),
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("onboarding_stremio_auto_connected_title"),
            )
            Text(
                text = stringResource(R.string.pl_stremio_auto_connected_body_1),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = Color(0xE6FFFFFF),
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("onboarding_stremio_auto_connected_body_1"),
            )
            Text(
                text = stringResource(
                    if (isMatflixPremium) R.string.pl_stremio_auto_connected_body_2_premium
                    else R.string.pl_stremio_auto_connected_body_2,
                ),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = colors.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("onboarding_stremio_auto_connected_body_2"),
            )
            if (!partialNotice.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x1EFFFFFF))
                        .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                        .testTag("onboarding_stremio_partial_notice"),
                ) {
                    Text(
                        text = partialNotice,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = Color(0xE6FFFFFF),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            OnboardingPrimaryActionButton(
                label = stringResource(R.string.pl_stremio_auto_connected_next),
                modifier = Modifier
                    .focusRequester(nextFocus)
                    .testTag("onboarding_stremio_next_button"),
                onClick = onNext,
            )
        }
    }
}

@Composable
private fun StremioBenefitsCard(modifier: Modifier = Modifier) {
    val c = LocalTheme.current.colors
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier
            .testTag("onboarding_stremio_benefits_card")
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(shape)
            .background(Color(0x660B111C))
            .border(1.dp, Color(0x2EFFFFFF), shape)
            .focusProperties { canFocus = false },
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(c.accent))
        Column(
            Modifier.weight(1f).padding(horizontal = 22.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            StremioBenefitRow(
                title = stringResource(R.string.pl_stremio_benefit_addons_title),
                body = stringResource(R.string.pl_stremio_benefit_addons_body),
            )
            StremioBenefitRow(
                title = stringResource(R.string.pl_stremio_benefit_posters_title),
                body = stringResource(R.string.pl_stremio_benefit_posters_body),
            )
            StremioBenefitRow(
                title = stringResource(R.string.pl_stremio_benefit_signin_title),
                body = stringResource(R.string.pl_stremio_benefit_signin_body),
            )
        }
    }
}

@Composable
private fun StremioBenefitRow(title: String, body: String) {
    val c = LocalTheme.current.colors
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .padding(top = 2.dp)
                .size(22.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(c.accent.copy(alpha = 0.22f))
                .border(1.dp, c.accent.copy(alpha = 0.70f), RoundedCornerShape(11.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text("✓", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            Text(body, fontSize = 13.sp, lineHeight = 18.sp, color = Color(0xD9FFFFFF))
        }
    }
}

@Composable
private fun OnboardingPrimaryActionButton(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = LocalTheme.current.colors
    val onAccent = if (c.accent.luminance() > 0.45f) Color.Black else Color.White
    FocusBox(onClick = onClick, modifier = modifier) { focused ->
        val bg = if (focused) Color.White else c.accent
        val fg = if (focused) Color.Black else onAccent
        val borderColor = if (focused) c.accent else Color.Transparent
        Row(
            Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(bg)
                .border(if (focused) 2.dp else 1.dp, borderColor, RoundedCornerShape(10.dp))
                .padding(horizontal = 24.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1)
            Text("→", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = fg, maxLines = 1)
        }
    }
}

@Composable
internal fun OnboardingSecondaryActionButton(
    label: String,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = LocalTheme.current.colors
    FocusBox(onClick = { if (enabled) onClick() }, modifier = modifier) { focused ->
        val bg = when {
            !enabled -> Color(0x14FFFFFF)
            focused -> Color.White
            else -> Color(0x1CFFFFFF)
        }
        val fg = when {
            !enabled -> c.muted
            focused -> Color.Black
            else -> Color.White
        }
        val borderColor = when {
            !enabled -> Color(0x22FFFFFF)
            focused -> c.accent
            else -> Color(0x38FFFFFF)
        }
        Row(
            Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(bg)
                .border(if (focused) 2.dp else 1.dp, borderColor, RoundedCornerShape(10.dp))
                .padding(horizontal = 22.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = fg, maxLines = 1)
        }
    }
}
