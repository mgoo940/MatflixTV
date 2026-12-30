package com.matflixtv.app.ui.settings

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.pm.PackageInfoCompat
import androidx.tv.material3.Text
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.matflixtv.app.BuildConfig
import com.matflixtv.app.IptvApp
import com.matflixtv.app.R
import com.matflixtv.app.data.support.LogCollector
import com.matflixtv.app.data.support.LogServer
import com.matflixtv.app.data.support.lanAddress
import com.matflixtv.app.data.support.scrubLog
import com.matflixtv.app.ui.MenuFrame
import com.matflixtv.app.ui.MenuItem
import com.matflixtv.app.ui.theme.LocalTheme

/** Installed application version metadata displayed dynamically in Settings › About. */
data class AppVersionInfo(
    val versionName: String,
    val versionCode: Long,
)

/** Reads the installed version name and build number dynamically, falling back to [BuildConfig]. */
internal fun readAppVersionInfo(ctx: Context): AppVersionInfo = runCatching {
    val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
    val name = info.versionName?.takeIf { it.isNotBlank() } ?: BuildConfig.VERSION_NAME
    val code = PackageInfoCompat.getLongVersionCode(info).takeIf { it > 0L } ?: BuildConfig.VERSION_CODE.toLong()
    AppVersionInfo(versionName = name, versionCode = code)
}.getOrElse {
    AppVersionInfo(versionName = BuildConfig.VERSION_NAME, versionCode = BuildConfig.VERSION_CODE.toLong())
}

/** Settings › About: Matflix TV brand header, dynamic version/build with update check, Matflix TV Support and Send Logs. */
@Composable
fun AboutRows(first: Modifier) {
    val ctx = LocalContext.current
    val versionInfo = remember(ctx) { readAppVersionInfo(ctx) }
    AboutBrandHeader(versionInfo)
    VersionRow(versionInfo, first)
    if (com.matflixtv.app.data.update.isUpdaterSimulationAllowed()) {
        TestUpdateNotificationRow(versionInfo)
    }
    SettingsHeading(R.string.set_h_support)
    SupportInfoRow(versionInfo)
    SendLogsRow()
}

@Composable
private fun TestUpdateNotificationRow(versionInfo: AppVersionInfo) {
    var open by remember { mutableStateOf(false) }
    SettingRow(
        title = stringResource(R.string.upd_sim_row_title),
        explanation = stringResource(R.string.upd_sim_row_expl),
        value = stringResource(R.string.upd_sim_row_badge),
        modifier = Modifier.testTag("aboutTestUpdateNotificationRow"),
    ) { open = true }
    if (open) {
        com.matflixtv.app.data.update.UpdaterSimulationHost(
            currentVersion = versionInfo.versionName,
            onClose = { open = false },
        )
    }
}

@Composable
private fun AboutBrandHeader(versionInfo: AppVersionInfo) {
    val ctx = LocalContext.current
    val theme = LocalTheme.current.colors
    val logoBitmap = remember(ctx) {
        BitmapFactory.decodeResource(
            ctx.resources,
            R.drawable.logo,
            BitmapFactory.Options().apply { inScaled = false },
        )?.asImageBitmap()
    }
    val logoPainter = remember(logoBitmap) {
        logoBitmap?.let { BitmapPainter(it, filterQuality = FilterQuality.High) }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x18FFFFFF))
            .border(1.dp, theme.accent.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
            .padding(horizontal = 18.dp, vertical = 12.dp)
            .testTag("aboutBrandHeader"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Image(
            painter = logoPainter ?: painterResource(R.drawable.logo),
            contentDescription = stringResource(R.string.app_name),
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(52.dp)
                .testTag("aboutLogo"),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.app_name),
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                modifier = Modifier.testTag("aboutAppName"),
            )
            Text(
                text = stringResource(R.string.set_b_about_tagline),
                fontSize = 12.sp,
                color = theme.muted,
            )
            Spacer(Modifier.height(1.dp))
            Text(
                text = stringResource(
                    R.string.set_b_about_version_badge,
                    versionInfo.versionName,
                    versionInfo.versionCode,
                ),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = theme.accent,
                modifier = Modifier.testTag("aboutVersionBadge"),
            )
        }
    }
}

/** Version: displays dynamic version and build number; checks updates only when auto-updates are enabled. */
@Composable
private fun VersionRow(versionInfo: AppVersionInfo, first: Modifier) {
    val updater = (LocalContext.current.applicationContext as? IptvApp)?.container?.updater
    val update = updater?.available?.collectAsState()?.value
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val u = update
    val msgCheckFailed = stringResource(R.string.set_b_check_failed)
    val msgRateLimited = stringResource(R.string.set_b_check_rate_limited)
    val msgLatest = stringResource(R.string.set_b_latest)
    val versionDisplay = stringResource(
        R.string.set_b_about_version_build,
        versionInfo.versionName,
        versionInfo.versionCode,
    )
    SettingRow(
        title = stringResource(R.string.set_b_version),
        explanation = result ?: when {
            u != null && com.matflixtv.app.data.update.Updater.AUTO_UPDATES_ENABLED ->
                stringResource(R.string.set_b_version_available, u.version)
            com.matflixtv.app.data.update.Updater.AUTO_UPDATES_ENABLED ->
                stringResource(R.string.set_b_about_version_check_expl)
            else ->
                stringResource(R.string.set_b_about_version_expl)
        },
        value = versionDisplay,
        modifier = first.testTag("aboutVersionRow"),
        busy = checking,
    ) {
        if (!com.matflixtv.app.data.update.Updater.AUTO_UPDATES_ENABLED || updater == null) return@SettingRow
        if (u != null) updater.openManualPrompt()
        else if (!checking) scope.launch {
            checking = true
            val checkOutcome = updater.checkResult(manual = true)
            checking = false
            result = when (checkOutcome) {
                com.matflixtv.app.data.update.UpdateCheckResult.UPDATE_AVAILABLE -> null
                com.matflixtv.app.data.update.UpdateCheckResult.UP_TO_DATE -> msgLatest
                com.matflixtv.app.data.update.UpdateCheckResult.RATE_LIMITED -> msgRateLimited
                com.matflixtv.app.data.update.UpdateCheckResult.FAILED -> msgCheckFailed
            }
        }
    }
}

@Composable
private fun SupportInfoRow(versionInfo: AppVersionInfo) {
    var open by remember { mutableStateOf(false) }
    SettingRow(
        title = stringResource(R.string.set_b_about_support_title),
        explanation = stringResource(R.string.set_b_about_support_expl),
        value = "›",
        modifier = Modifier.testTag("aboutSupportRow"),
    ) { open = true }
    if (open) {
        MenuFrame(stringResource(R.string.set_b_about_support_title), onDismiss = { open = false }) { first ->
            Text(
                text = stringResource(
                    R.string.set_b_about_support_dialog_body,
                    versionInfo.versionName,
                    versionInfo.versionCode,
                ),
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = Color.White,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
                    .testTag("aboutSupportDialog"),
            )
            MenuItem(stringResource(R.string.set_b_close), Modifier.focusRequester(first)) { open = false }
        }
    }
}

private const val LOG_PAGE_MS = 10 * 60 * 1000L

/** [text] as a QR code at 1 px per module: draw it with FilterQuality.None. */
fun qrImage(text: String): ImageBitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
    return Bitmap.createBitmap(IntArray(m.width * m.height) { i -> if (m.get(i % m.width, i / m.width)) 0xFF000000.toInt() else -1 }, m.width, m.height, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/** Null-safe variant of [qrImage] so blank or unencodable payloads never crash composition. */
fun qrImageOrNull(text: String): ImageBitmap? =
    text.trim().takeIf { it.isNotEmpty() }?.let { runCatching { qrImage(it) }.getOrNull() }

/**
 * Add / edit playlist from a phone: a QR code (with the hint and address under it) for [fields]' form on the local network,
 * served while this is on screen. Each send goes to [onSubmit] and starts a fresh link, so the phone can send again.
 */
@Composable
fun PhoneFormQr(path: String, title: String, types: List<String>, type: String, fields: List<com.matflixtv.app.data.support.PhoneField>,
                onSubmit: (Map<String, String>) -> Unit, modifier: Modifier = Modifier, done: String = stringResource(R.string.set_b_phone_done),
                sendLabel: String = stringResource(R.string.set_b_phone_send)) {
    var server by remember { mutableStateOf<com.matflixtv.app.data.support.PhoneFormServer?>(null) }
    var qr by remember { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember { mutableStateOf(false) }
    var gen by remember { mutableStateOf(0) }
    val now by androidx.compose.runtime.rememberUpdatedState(Triple(fields, type, onSubmit))
    val scope = rememberCoroutineScope()
    LaunchedEffect(gen) {
        server?.stop()
        val s = withContext(Dispatchers.IO) {
            runCatching {
                val addr = lanAddress() ?: return@runCatching null
                // The server's thread calls back: hand the form to the main thread, then serve a new link (with the new values).
                com.matflixtv.app.data.support.PhoneFormServer(
                    addr = addr,
                    path = path,
                    title = title,
                    types = types,
                    type = now.second,
                    fields = now.first,
                    sendLabel = sendLabel,
                    doneText = done,
                    fieldsProvider = { now.first },
                ) { form -> scope.launch { now.third(form); gen++ } }
                    .also { qr = qrImage(it.url) }
            }.getOrNull()
        }
        server = s
        failed = s == null
    }
    DisposableEffect(Unit) { onDispose { server?.stop() } }
    // Under the last row of a settings page it opened below the screen's edge, and nothing in it takes focus to scroll there (#199).
    val view = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    LaunchedEffect(qr != null) { if (qr != null) { androidx.compose.runtime.withFrameNanos { }; view.bringIntoView() } }
    Column(modifier.bringIntoViewRequester(view), horizontalAlignment = Alignment.CenterHorizontally) {
        val img = qr
        if (img != null) Image(img, contentDescription = stringResource(R.string.set_b_use_phone), filterQuality = FilterQuality.None,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color.White).padding(10.dp).size(170.dp))
        Text(when {
            img != null -> stringResource(R.string.set_b_phone_scan, server?.address ?: "")
            failed -> stringResource(R.string.set_b_log_no_net)
            else -> stringResource(R.string.set_b_log_preparing)
        }, fontSize = 12.sp, color = Color.White, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
    }
}

/** Send logs: OK builds the scrubbed log, serves it on the local network for 10 minutes and shows a QR code for it. Nothing runs otherwise. */
@Composable
private fun SendLogsRow() {
    var open by remember { mutableStateOf(false) }
    SettingRow(
        title = stringResource(R.string.set_b_send_logs),
        explanation = stringResource(R.string.set_b_send_logs_expl),
        value = null,
        modifier = Modifier.testTag("aboutSendLogsRow"),
    ) { open = true }
    if (open) SendLogsPage { open = false }
}

private val EXIT_REASONS = listOf("unknown", "exited", "killed", "low memory", "crash", "native crash", "not responding",
    "start-up failure", "permission change", "too much resource use", "user requested", "user stopped", "dependency died",
    "other", "frozen", "package state change", "package updated")

/** Install and update times, and (Android 11+) why the last runs ended: tells a reinstall, a data clear or a crash apart. */
internal fun installHistory(ctx: Context): String = runCatching {
    val f = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
    val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
    val s = StringBuilder("Installed: ${f.format(p.firstInstallTime)}, updated: ${f.format(p.lastUpdateTime)}\n")
    if (Build.VERSION.SDK_INT >= 30) ctx.getSystemService(android.app.ActivityManager::class.java)
        .getHistoricalProcessExitReasons(ctx.packageName, 0, 5).forEach { e ->
            s.append("Ended ${f.format(e.timestamp)}: ${EXIT_REASONS.getOrElse(e.reason) { "reason ${e.reason}" }}")
            e.description?.let { s.append(" (").append(it).append(')') }
            s.append('\n')
        }
    s.toString()
}.getOrDefault("")

/** The Send logs page; [extraSecrets] are scrubbed too (e.g. a login typed into an add that failed, so never saved). */
@Composable
fun SendLogsPage(extraSecrets: List<String> = emptyList(), onClose: () -> Unit) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as? IptvApp
    var server by remember { mutableStateOf<LogServer?>(null) }
    var qr by remember { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val s = withContext(Dispatchers.IO) {
            runCatching {
                val addr = lanAddress() ?: return@runCatching null
                val a = app ?: return@runCatching null
                val c = a.container
                val providers = c.db.providerDao().all()
                val (prev, cur) = LogCollector.read(ctx)
                val versionInfo = readAppVersionInfo(ctx)
                val diagText = runCatching {
                    com.matflixtv.app.data.support.formatPerformanceDiagnostics(
                        com.matflixtv.app.data.support.collectPerformanceSnapshot(a, c),
                    )
                }.getOrDefault("")
                val header = "Matflix TV ${versionInfo.versionName} (${versionInfo.versionCode})\n${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n" +
                    // Guide layout reports (multi-line names, email 11 Dec) depend on these.
                    ctx.resources.configuration.let { "Screen: ${it.screenWidthDp}x${it.screenHeightDp} dp, ${it.densityDpi} dpi, font ${it.fontScale}\n" } +
                    "Theme: ${c.settings.settings.first().theme}\nPlaylists: ${providers.size} ${providers.map { it.type }}\n" +
                    installHistory(ctx) + diagText + "\n"
                // Stalker passwords hold "serial\ndeviceId": each line is a secret. Cached Stremio add-on URLs may also contain keys.
                val secrets = (providers.flatMap { listOfNotNull(it.username, it.password) } +
                    c.stremioSession.cachedSecretsForRedaction() + extraSecrets).flatMap { it.lines() }
                LogServer(addr, scrubLog(header + prev + cur, secrets).toByteArray()).also {
                    server = it // set at once so closing the page mid-build still stops it
                    qr = qrImage(it.url)
                }
            }.getOrNull()
        }
        server = s
        failed = s == null
        delay(LOG_PAGE_MS)
        onClose()
    }
    DisposableEffect(Unit) { onDispose { server?.stop() } }
    MenuFrame(stringResource(R.string.set_b_send_logs), onDismiss = onClose) { first ->
        val img = qr
        if (img != null) Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
            Image(img, contentDescription = stringResource(R.string.set_b_qr_log), filterQuality = FilterQuality.None,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color.White).padding(12.dp).size(200.dp))
        }
        Text(when {
            img != null -> stringResource(R.string.set_b_about_log_ready, server?.url ?: "")
            failed -> stringResource(R.string.set_b_log_no_net)
            else -> stringResource(R.string.set_b_log_preparing)
        }, fontSize = 15.sp, color = Color.White, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
        MenuItem(stringResource(R.string.set_b_close), Modifier.focusRequester(first)) { onClose() }
    }
}
