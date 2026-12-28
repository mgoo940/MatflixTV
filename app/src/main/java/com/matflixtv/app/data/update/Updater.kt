package com.matflixtv.app.data.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.matflixtv.app.BuildConfig
import com.matflixtv.app.IptvApp
import com.matflixtv.app.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException

const val MATFLIX_GITHUB_OWNER = "mgoo940"
const val MATFLIX_GITHUB_REPO = "MatflixTV"
const val MATFLIX_RELEASES_URL = "https://api.github.com/repos/$MATFLIX_GITHUB_OWNER/$MATFLIX_GITHUB_REPO/releases"
const val MATFLIX_APK_NAME = "Matflix-TV.apk"
private const val CHECK_EVERY_MS = 60 * 60 * 1000L
private const val LATER_MS = 24 * 60 * 60 * 1000L
private const val MAX_DOWNLOAD_REDIRECTS = 5

private val TRUSTED_GITHUB_ASSET_REDIRECT_HOSTS = setOf(
    "objects.githubusercontent.com",
    "release-assets.githubusercontent.com",
    "github-releases.githubusercontent.com",
)

private val PRODUCTION_TAG_REGEX = Regex("""^v?\d+(?:\.\d+){1,3}$""", RegexOption.IGNORE_CASE)
private val NON_PRODUCTION_NAME_REGEX = Regex(
    """(?i)(^|[^a-z0-9])(debug|tvtest|unsigned|prerelease|pre-release|alpha|beta|rc\d*|draft|test)($|[^a-z0-9])""",
)

@Serializable
internal data class GhAsset(
    val name: String,
    @SerialName("browser_download_url") val url: String,
    val size: Long? = null,
)

@Serializable
internal data class GhRelease(
    @SerialName("tag_name") val tag: String,
    val name: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val body: String? = null,
    val assets: List<GhAsset> = emptyList(),
)

data class Update(
    val version: String,
    val apkUrl: String,
    val tag: String = "v$version",
    val apkSizeBytes: Long? = null,
    val releaseSummary: String? = null,
)

/** Status of the Android / Fire OS "Install unknown apps" permission for Matflix TV. */
enum class InstallPermissionStatus {
    GRANTED,
    DENIED,
    UNSUPPORTED_OR_UNKNOWN,
}

/** Sequential stages displayed in the central Update Progress modal. */
enum class UpdateStage {
    BACKUP,
    DOWNLOAD,
    VERIFY,
    READY,
    INSTALL,
}

/** Distinct user-friendly failure categories surfaced by the central Update Error modal. */
enum class UpdateErrorKind {
    DOWNLOAD_FAILED,
    INSUFFICIENT_STORAGE,
    PERMISSION_MISSING,
    CORRUPT_APK,
    SIGNATURE_MISMATCH,
    WRONG_PACKAGE,
    WRONG_CHANNEL,
    INSTALL_CANCELLED,
    INSTALL_FAILED,
}

/** Explicit UI state machine driving the central built-in updater modals. */
sealed interface UpdateFlowState {
    data object Idle : UpdateFlowState
    data class Available(
        val update: Update,
        val manual: Boolean = false,
    ) : UpdateFlowState
    data class PermissionRequired(
        val update: Update,
        val recheckFailed: Boolean = false,
    ) : UpdateFlowState
    data class InProgress(
        val update: Update,
        val stage: UpdateStage,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = -1L,
        val statusMessage: String = "",
        val cancellable: Boolean = true,
    ) : UpdateFlowState {
        val percent: Int?
            get() = if (totalBytes > 0L) ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else null
    }
    data class Handover(
        val update: Update,
        val apkFilePath: String,
    ) : UpdateFlowState
    data class Error(
        val update: Update,
        val kind: UpdateErrorKind,
        val message: String,
    ) : UpdateFlowState
}

/** Checks Android/Fire OS "Install unknown apps" permission without misreporting API 25 as granted. */
fun checkInstallPermissionStatus(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): InstallPermissionStatus {
    if (sdkInt < Build.VERSION_CODES.O) return InstallPermissionStatus.UNSUPPORTED_OR_UNKNOWN
    return runCatching {
        if (context.packageManager.canRequestPackageInstalls()) {
            InstallPermissionStatus.GRANTED
        } else {
            InstallPermissionStatus.DENIED
        }
    }.getOrDefault(InstallPermissionStatus.UNSUPPORTED_OR_UNKNOWN)
}

/** Formats a byte size cleanly for updater modals (e.g. "42.6 MB"). */
fun formatUpdateSizeMb(bytes: Long?): String? {
    if (bytes == null || bytes <= 0L) return null
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return if (mb >= 10.0) {
        String.format(java.util.Locale.ROOT, "%.1f MB", mb)
    } else {
        String.format(java.util.Locale.ROOT, "%.2f MB", mb)
    }
}

/** Builds a short, compact release summary from GitHub release notes for the Update Available modal. */
internal fun summarizeReleaseBody(body: String?): String? {
    val raw = body?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val lines = plainNotes(raw, max = 320)
        .lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .take(5)
    return lines.joinToString("\n").takeIf { it.isNotBlank() }
}

enum class UpdateCheckResult {
    UPDATE_AVAILABLE,
    UP_TO_DATE,
    RATE_LIMITED,
    FAILED,
}

/** Policy governing trusted release-asset URLs and every redirect hop during APK downloads. */
interface UpdateUrlPolicy {
    fun isTrustedReleaseAssetUrl(url: String, releaseTag: String): Boolean
    fun isTrustedDownloadRedirectUrl(url: HttpUrl, releaseTag: String): Boolean
}

/** Production URL policy restricting Matflix TV updates strictly to GitHub Releases and GitHub asset CDNs over HTTPS. */
object ProductionUpdateUrlPolicy : UpdateUrlPolicy {
    override fun isTrustedReleaseAssetUrl(url: String, releaseTag: String): Boolean =
        isTrustedReleaseApkUrl(url, expectedTag = releaseTag)

    override fun isTrustedDownloadRedirectUrl(url: HttpUrl, releaseTag: String): Boolean =
        isTrustedGitHubDownloadRedirect(url, expectedTag = releaseTag)
}

/** True when release tag [tag] ("v1.3.2") is a newer version than [current] ("1.3.1"). */
fun isNewer(tag: String, current: String): Boolean {
    fun parts(v: String) = v.trim().trimStart('v', 'V').substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    val a = parts(tag); val b = parts(current)
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return '-' in current && '-' !in tag // a beta ("1.3.1-beta1") is offered the finished 1.3.1
}

/**
 * Strict URL validation for Matflix TV release APKs hosted exclusively under
 * `https://github.com/mgoo940/MatflixTV/releases/download/<tag>/Matflix-TV.apk`.
 * When [expectedTag] is supplied, the path tag segment must match [expectedTag] exactly.
 */
fun isTrustedReleaseApkUrl(url: String, expectedTag: String? = null): Boolean {
    val parsed = url.toHttpUrlOrNull() ?: return false
    if (!parsed.isHttps) return false
    if (!parsed.host.equals("github.com", ignoreCase = true)) return false
    if (parsed.port != 443) return false
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
    if (parsed.query != null || parsed.fragment != null) return false
    val segments = parsed.pathSegments
    if (segments.size != 6) return false
    val tagSegment = segments[4]
    val expected = expectedTag?.trim()
    if (expected != null && (expected.isEmpty() || tagSegment != expected)) return false
    return segments[0] == MATFLIX_GITHUB_OWNER &&
        segments[1] == MATFLIX_GITHUB_REPO &&
        segments[2] == "releases" &&
        segments[3] == "download" &&
        tagSegment.isNotBlank() &&
        tagSegment != "." &&
        tagSegment != ".." &&
        segments[5] == MATFLIX_APK_NAME
}

/**
 * Validates each redirect hop during an update APK download: must stay HTTPS on port 443 without
 * embedded credentials and target either the exact Matflix TV release asset URL on `github.com`
 * or an official GitHub release-asset CDN host.
 */
fun isTrustedGitHubDownloadRedirect(url: HttpUrl, expectedTag: String? = null): Boolean {
    if (!url.isHttps) return false
    if (url.port != 443) return false
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
    val host = url.host.lowercase()
    if (host == "github.com") return isTrustedReleaseApkUrl(url.toString(), expectedTag)
    return host in TRUSTED_GITHUB_ASSET_REDIRECT_HOSTS
}

/** Convenience overload for validating a redirect URL string. */
fun isTrustedGitHubDownloadRedirect(url: String, expectedTag: String? = null): Boolean =
    url.toHttpUrlOrNull()?.let { isTrustedGitHubDownloadRedirect(it, expectedTag) } ?: false

/** True only for signed production releases (never drafts, pre-releases, debug, tvTest or unsigned builds). */
internal fun isProductionRelease(release: GhRelease): Boolean {
    if (release.draft || release.prerelease) return false
    val tag = release.tag.trim()
    if (!PRODUCTION_TAG_REGEX.matches(tag)) return false
    val title = release.name?.trim().orEmpty()
    if (title.isNotEmpty() && NON_PRODUCTION_NAME_REGEX.containsMatchIn(title)) return false
    return true
}

/** Selects the highest valid production Matflix TV release newer than [currentVersion]. */
internal fun selectLatestProductionUpdate(
    releases: List<GhRelease>,
    currentVersion: String,
    urlPolicy: UpdateUrlPolicy = ProductionUpdateUrlPolicy,
): Update? {
    var bestRelease: GhRelease? = null
    var bestAsset: GhAsset? = null
    for (release in releases) {
        if (!isProductionRelease(release)) continue
        val releaseTag = release.tag.trim()
        if (!isNewer(releaseTag, currentVersion)) continue
        val apk = release.assets.firstOrNull {
            it.name == MATFLIX_APK_NAME && urlPolicy.isTrustedReleaseAssetUrl(it.url, releaseTag)
        } ?: continue
        if (bestRelease == null || isNewer(releaseTag, bestRelease.tag)) {
            bestRelease = release
            bestAsset = apk
        }
    }
    val chosen = bestRelease ?: return null
    val asset = bestAsset ?: return null
    val chosenTag = chosen.tag.trim()
    return Update(
        version = chosenTag.trimStart('v', 'V'),
        apkUrl = asset.url,
        tag = chosenTag,
        apkSizeBytes = asset.size?.takeIf { it > 0L },
        releaseSummary = summarizeReleaseBody(chosen.body),
    )
}

private class HttpStatusException(val code: Int) : IOException("HTTP $code")
private class UntrustedUpdateUrlException(message: String) : IOException(message)

internal enum class WhatsNewAction {
    SHOW_UPGRADE,
    FRESH_INSTALL,
    ALREADY_SEEN,
    DOWNGRADE,
}

/**
 * Determines whether the What's New modal should be presented for the current installation.
 *
 * Fresh installations (no tracked prior version and no existing configured playlist + package
 * update) never display What's New. Genuine upgrades from tracked previous versions (including
 * 1.3.1's `notes_seen` key) return [WhatsNewAction.SHOW_UPGRADE] until acknowledged, while
 * downgrades always return [WhatsNewAction.DOWNGRADE].
 */
internal fun evaluateWhatsNewAction(
    currentVersion: String,
    currentVersionCode: Int,
    lastInstalledVersion: String?,
    lastInstalledVersionCode: Int?,
    notesSeenVersion: String?,
    notesSeenCode: Int?,
    hasExistingProvider: Boolean,
    packageWasUpdated: Boolean,
): WhatsNewAction {
    val normalizedCurrent = ReleaseNotesCatalog.normalizeVersionKey(currentVersion)
    val normalizedLast = lastInstalledVersion?.let(ReleaseNotesCatalog::normalizeVersionKey)?.takeIf { it.isNotEmpty() }
    val normalizedSeen = notesSeenVersion?.let(ReleaseNotesCatalog::normalizeVersionKey)?.takeIf { it.isNotEmpty() }

    val isDowngrade =
        (lastInstalledVersionCode != null && lastInstalledVersionCode > currentVersionCode) ||
            (normalizedLast != null && isNewer(normalizedLast, normalizedCurrent)) ||
            (notesSeenCode != null && notesSeenCode > currentVersionCode) ||
            (normalizedSeen != null && isNewer(normalizedSeen, normalizedCurrent))
    if (isDowngrade) return WhatsNewAction.DOWNGRADE

    val alreadySeen =
        (notesSeenCode != null && notesSeenCode == currentVersionCode && (normalizedSeen == null || normalizedSeen == normalizedCurrent)) ||
            (normalizedSeen != null && normalizedSeen == normalizedCurrent && (notesSeenCode == null || notesSeenCode == currentVersionCode))
    if (alreadySeen) return WhatsNewAction.ALREADY_SEEN

    val upgradedFromTrackedVersion =
        (lastInstalledVersionCode != null && lastInstalledVersionCode < currentVersionCode) ||
            (normalizedLast != null && isNewer(normalizedCurrent, normalizedLast))
    val upgradedFromLegacySeen =
        (notesSeenCode != null && notesSeenCode < currentVersionCode) ||
            (normalizedSeen != null && isNewer(normalizedCurrent, normalizedSeen))
    val upgradedFromLegacyConfiguredInstall =
        normalizedLast == null &&
            lastInstalledVersionCode == null &&
            normalizedSeen == null &&
            notesSeenCode == null &&
            hasExistingProvider &&
            packageWasUpdated

    if (upgradedFromTrackedVersion || upgradedFromLegacySeen || upgradedFromLegacyConfiguredInstall) {
        return WhatsNewAction.SHOW_UPGRADE
    }

    return WhatsNewAction.FRESH_INSTALL
}

/**
 * Verified one-click updates from Matflix TV GitHub Releases (`mgoo940/MatflixTV`):
 * downloads `Matflix-TV.apk` over strictly verified HTTPS URLs/redirects, verifies package ID,
 * production build channel, signing certificate SHA-256 digests, and versionCode before passing
 * the APK to Android's PackageInstaller. Never auto-uninstalls.
 */
class Updater(
    private val context: Context,
    private val http: OkHttpClient,
    private val json: Json,
    private val prefs: DataStore<Preferences>,
    private val releasesUrl: String = MATFLIX_RELEASES_URL,
    private val currentVersion: String = BuildConfig.VERSION_NAME,
    private val apkVerifier: ApkVerifier = AndroidApkVerifier(context),
    private val urlPolicy: UpdateUrlPolicy = ProductionUpdateUrlPolicy,
    private val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    private val packageWasUpdatedProvider: () -> Boolean = {
        val pkg = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        pkg != null && pkg.firstInstallTime > 0L && pkg.lastUpdateTime > pkg.firstInstallTime
    },
    private val permissionStatusProvider: () -> InstallPermissionStatus = { checkInstallPermissionStatus(context) },
    private val usableSpaceBytes: () -> Long = { runCatching { context.cacheDir.usableSpace }.getOrDefault(Long.MAX_VALUE) },
    /** Writes an automatic credential-free backup and returns its status message, before download (#195). */
    private val backup: suspend () -> String? = { null },
) {
    companion object {
        /** Enabled for verified Matflix TV releases from mgoo940/MatflixTV. */
        const val AUTO_UPDATES_ENABLED = true
        private const val MIN_REQUIRED_FREE_BYTES = 100L * 1024L * 1024L

        internal val KEY_NOTES_SEEN = stringPreferencesKey("notes_seen")
        internal val KEY_NOTES_SEEN_CODE = intPreferencesKey("notes_seen_code")
        internal val KEY_LAST_INSTALLED_VERSION = stringPreferencesKey("last_installed_version")
        internal val KEY_LAST_INSTALLED_VERSION_CODE = intPreferencesKey("last_installed_version_code")
        internal val KEY_ACTIVE_PROVIDER_ID = longPreferencesKey("active_provider_id")
    }

    val available = MutableStateFlow<Update?>(null)
    /** The update prompt is open. Opens by itself once per version; About › Version opens it any time. */
    val prompt = MutableStateFlow(false)
    /** True when opened explicitly by the user (Settings › About › Version), bypassing automatic screen deferrals. */
    val manualPrompt = MutableStateFlow(false)
    /** Current central modal flow state for the built-in updater. */
    val flowState = MutableStateFlow<UpdateFlowState>(UpdateFlowState.Idle)
    /** Cached "Install unknown apps" permission status refreshed on prompt open and Activity resume. */
    val installPermission = MutableStateFlow(permissionStatusProvider())
    /** "Downloading… 40%", "Verifying update…", "Installing…", or null when idle. */
    val progress = MutableStateFlow<String?>(null)
    val error = MutableStateFlow<String?>(null)
    val installedVersionName: String get() = currentVersion
    private val laterUntil = longPreferencesKey("update_later_until")
    private val notesSeen = KEY_NOTES_SEEN
    private val notesSeenCode = KEY_NOTES_SEEN_CODE
    private val lastInstalledVersion = KEY_LAST_INSTALLED_VERSION
    private val lastInstalledVersionCode = KEY_LAST_INSTALLED_VERSION_CODE
    @Volatile private var lastCheck = 0L
    @Volatile private var activeDownloadJob: kotlinx.coroutines.Job? = null
    @Volatile private var stagedApkFile: File? = null
    @Volatile private var activeUpdateTarget: Update? = null
    /** Structured release notes for this version, shown once after an upgrade; null when closed. */
    val whatsNewRelease = MutableStateFlow<ReleaseNotes?>(null)
    /** Legacy plain-text mirror of [whatsNewRelease] for diagnostics and backwards compatibility. */
    val whatsNew = MutableStateFlow<String?>(null)

    private fun fetchReleases(): List<GhRelease> =
        http.newCall(
            Request.Builder()
                .url("$releasesUrl?per_page=20")
                .header("Accept", "application/vnd.github+json")
                .build(),
        ).execute().use { r ->
            if (r.code == 404) return emptyList()
            if (!r.isSuccessful) throw HttpStatusException(r.code)
            val body = r.body?.string().orEmpty()
            if (body.isBlank()) return emptyList()
            json.decodeFromString<List<GhRelease>>(body)
        }

    private fun fetchReleaseByTag(tag: String): GhRelease? =
        http.newCall(
            Request.Builder()
                .url("$releasesUrl/tags/$tag")
                .header("Accept", "application/vnd.github+json")
                .build(),
        ).execute().use { r ->
            if (r.code == 404) return null
            if (!r.isSuccessful) throw HttpStatusException(r.code)
            val body = r.body?.string() ?: return null
            json.decodeFromString<GhRelease>(body)
        }

    /** Executes an APK download while validating every redirect hop explicitly against [urlPolicy]. */
    private fun executeVerifiedDownload(u: Update): Response {
        val noRedirectClient = http.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        var currentUrl = u.apkUrl.toHttpUrlOrNull()
            ?: throw UntrustedUpdateUrlException("Invalid update download URL")
        var hops = 0
        while (true) {
            val response = noRedirectClient.newCall(Request.Builder().url(currentUrl).build()).execute()
            if (response.code in setOf(301, 302, 303, 307, 308)) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank()) {
                    throw UntrustedUpdateUrlException("Redirect missing Location header")
                }
                if (++hops > MAX_DOWNLOAD_REDIRECTS) {
                    throw UntrustedUpdateUrlException("Too many download redirects")
                }
                val nextUrl = currentUrl.resolve(location)
                    ?: throw UntrustedUpdateUrlException("Unresolvable redirect target")
                if (!urlPolicy.isTrustedDownloadRedirectUrl(nextUrl, u.tag)) {
                    throw UntrustedUpdateUrlException("Untrusted update redirect host: ${nextUrl.host}")
                }
                currentUrl = nextUrl
                continue
            }
            if (!response.isSuccessful) {
                val code = response.code
                response.close()
                throw HttpStatusException(code)
            }
            return response
        }
    }

    /**
     * Evaluates version state and prepares What's New release notes strictly after a genuine
     * upgrade from an earlier installed version. Never triggers on fresh installs or downgrades.
     */
    suspend fun checkWhatsNew() = withContext(Dispatchers.IO) {
        if (!AUTO_UPDATES_ENABLED) return@withContext
        val v = ReleaseNotesCatalog.normalizeVersionKey(currentVersion)
        val stored = prefs.data.first()
        val action = evaluateWhatsNewAction(
            currentVersion = v,
            currentVersionCode = currentVersionCode,
            lastInstalledVersion = stored[lastInstalledVersion],
            lastInstalledVersionCode = stored[lastInstalledVersionCode],
            notesSeenVersion = stored[notesSeen],
            notesSeenCode = stored[notesSeenCode],
            hasExistingProvider = stored[KEY_ACTIVE_PROVIDER_ID] != null,
            packageWasUpdated = packageWasUpdatedProvider(),
        )

        when (action) {
            WhatsNewAction.FRESH_INSTALL -> {
                whatsNewRelease.value = null
                whatsNew.value = null
                prefs.edit {
                    it[lastInstalledVersion] = v
                    it[lastInstalledVersionCode] = currentVersionCode
                    it[notesSeen] = v
                    it[notesSeenCode] = currentVersionCode
                }
                return@withContext
            }
            WhatsNewAction.DOWNGRADE -> {
                whatsNewRelease.value = null
                whatsNew.value = null
                prefs.edit {
                    it[lastInstalledVersion] = v
                    it[lastInstalledVersionCode] = currentVersionCode
                }
                return@withContext
            }
            WhatsNewAction.ALREADY_SEEN -> {
                if (stored[lastInstalledVersion] != v || stored[lastInstalledVersionCode] != currentVersionCode) {
                    prefs.edit {
                        it[lastInstalledVersion] = v
                        it[lastInstalledVersionCode] = currentVersionCode
                    }
                }
                return@withContext
            }
            WhatsNewAction.SHOW_UPGRADE -> Unit
        }

        // Prefer resource-backed structured release notes for reliability and offline support.
        val bundled = ReleaseNotesCatalog.forVersion(context, v)
        if (bundled != null) {
            whatsNewRelease.value = bundled
            whatsNew.value = formatReleaseNotesPlainText(bundled)
            return@withContext
        }

        // Fallback for future releases without bundled notes yet: fetch from GitHub Releases.
        val remoteBody = try {
            val rel = fetchReleaseByTag("v$v")
            if (rel != null && isProductionRelease(rel)) rel.body.orEmpty() else ""
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.i("Updater", "Release notes check failed: $e")
            return@withContext
        }

        val parsed = if (remoteBody.isBlank()) {
            null
        } else {
            parseReleaseNotesMarkdown(
                version = v,
                heading = context.getString(R.string.whats_new_heading, v),
                markdown = remoteBody,
            )
        }
        if (parsed == null) {
            prefs.edit {
                it[notesSeen] = v
                it[notesSeenCode] = currentVersionCode
                it[lastInstalledVersion] = v
                it[lastInstalledVersionCode] = currentVersionCode
            }
        } else {
            whatsNewRelease.value = parsed
            whatsNew.value = plainNotes(remoteBody, max = Int.MAX_VALUE)
        }
    }

    /** Dismisses the What's New dialog and persists acknowledgement so it will not reappear for this version. */
    suspend fun closeWhatsNew() {
        val v = ReleaseNotesCatalog.normalizeVersionKey(currentVersion)
        whatsNewRelease.value = null
        whatsNew.value = null
        prefs.edit {
            it[notesSeen] = v
            it[notesSeenCode] = currentVersionCode
            it[lastInstalledVersion] = v
            it[lastInstalledVersionCode] = currentVersionCode
        }
    }

    private fun formatReleaseNotesPlainText(notes: ReleaseNotes): String = buildString {
        appendLine(notes.heading)
        notes.intro?.let { appendLine(it) }
        notes.sections.forEach { section ->
            appendLine()
            appendLine(section.title)
            section.items.forEach { appendLine("- $it") }
        }
        notes.footer?.let {
            appendLine()
            append(it)
        }
    }.trim()

    /** Asks GitHub for the latest production Matflix TV release; returns detailed [UpdateCheckResult]. */
    suspend fun checkResult(manual: Boolean = false): UpdateCheckResult = withContext(Dispatchers.IO) {
        if (!AUTO_UPDATES_ENABLED) return@withContext UpdateCheckResult.UP_TO_DATE
        if (!manual && System.currentTimeMillis() - lastCheck < CHECK_EVERY_MS) {
            return@withContext if (available.value != null) UpdateCheckResult.UPDATE_AVAILABLE else UpdateCheckResult.UP_TO_DATE
        }
        val releases = try {
            fetchReleases()
        } catch (e: HttpStatusException) {
            Log.i("Updater", "Update check HTTP error: ${e.code}")
            return@withContext if (e.code == 403 || e.code == 429) UpdateCheckResult.RATE_LIMITED else UpdateCheckResult.FAILED
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.i("Updater", "Update check failed: $e")
            return@withContext UpdateCheckResult.FAILED
        }
        lastCheck = System.currentTimeMillis()
        val u = selectLatestProductionUpdate(releases, currentVersion, urlPolicy)
        available.value = u
        refreshInstallPermission()
        if (u != null && (manual || System.currentTimeMillis() >= (prefs.data.first()[laterUntil] ?: 0L))) {
            manualPrompt.value = manual
            if (flowState.value is UpdateFlowState.Idle || flowState.value is UpdateFlowState.Available) {
                flowState.value = UpdateFlowState.Available(u, manual = manual)
            }
            prompt.value = true
        }
        if (u != null) UpdateCheckResult.UPDATE_AVAILABLE else UpdateCheckResult.UP_TO_DATE
    }

    /** Opens the update modal immediately from Settings › About › Version without automatic-prompt deferral. */
    fun openManualPrompt() {
        val u = available.value ?: return
        refreshInstallPermission()
        manualPrompt.value = true
        if (flowState.value is UpdateFlowState.Idle) {
            flowState.value = UpdateFlowState.Available(u, manual = true)
        }
        prompt.value = true
    }

    /** Refreshes the cached "Install unknown apps" permission status. */
    fun refreshInstallPermission(): InstallPermissionStatus {
        val status = permissionStatusProvider()
        installPermission.value = status
        return status
    }

    /**
     * Called from [com.matflixtv.app.MainActivity.onResume] when returning from device settings.
     * Automatically rechecks install permission and resumes update preparation if now granted.
     */
    fun onHostResumed(scope: kotlinx.coroutines.CoroutineScope) {
        val status = refreshInstallPermission()
        val cur = flowState.value
        if (cur is UpdateFlowState.PermissionRequired && status == InstallPermissionStatus.GRANTED) {
            startDownloadFlow(cur.update, scope)
        }
    }

    /**
     * Entry point from the "Update Now" button in the central Update Available modal.
     * Verifies install permission first on API 26+, showing the Fire TV / Android TV permission
     * guidance modal if denied instead of failing mid-install.
     */
    fun beginUpdate(u: Update, scope: kotlinx.coroutines.CoroutineScope) {
        activeUpdateTarget = u
        manualPrompt.value = true
        prompt.value = true
        val status = refreshInstallPermission()
        if (status == InstallPermissionStatus.DENIED) {
            flowState.value = UpdateFlowState.PermissionRequired(u, recheckFailed = false)
            return
        }
        startDownloadFlow(u, scope)
    }

    /** Called when the user selects "Check Again" on the Install Permission modal. */
    fun recheckPermissionAndContinue(scope: kotlinx.coroutines.CoroutineScope) {
        val cur = flowState.value as? UpdateFlowState.PermissionRequired ?: return
        val status = refreshInstallPermission()
        if (status == InstallPermissionStatus.DENIED) {
            flowState.value = cur.copy(recheckFailed = true)
        } else {
            startDownloadFlow(cur.update, scope)
        }
    }

    private fun startDownloadFlow(u: Update, scope: kotlinx.coroutines.CoroutineScope) {
        if (activeDownloadJob?.isActive == true) return
        activeDownloadJob = scope.launch {
            install(u)
        }
    }

    /** Asks GitHub for the latest release; [manual] ignores the 1-hour spacing and "Later". Returns false on failure. */
    suspend fun check(manual: Boolean = false): Boolean = when (checkResult(manual)) {
        UpdateCheckResult.UPDATE_AVAILABLE, UpdateCheckResult.UP_TO_DATE -> true
        UpdateCheckResult.RATE_LIMITED, UpdateCheckResult.FAILED -> false
    }

    /** "Remind Me Later" (or Back on Available modal): postpones automatic prompts for 24 hours. */
    suspend fun later() {
        prompt.value = false
        manualPrompt.value = false
        if (flowState.value is UpdateFlowState.Available || flowState.value is UpdateFlowState.Error || flowState.value is UpdateFlowState.PermissionRequired) {
            flowState.value = UpdateFlowState.Idle
        }
        error.value = null
        prefs.edit { it[laterUntil] = System.currentTimeMillis() + LATER_MS }
    }

    /** Cancels an in-progress download or staged handover before PackageInstaller commit, deleting any temp APK. */
    fun cancelUpdate() {
        val cur = flowState.value
        if (cur is UpdateFlowState.InProgress && !cur.cancellable) return
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        stagedApkFile?.delete()
        stagedApkFile = null
        File(context.cacheDir, MATFLIX_APK_NAME).delete()
        progress.value = null
        error.value = null
        prompt.value = false
        manualPrompt.value = false
        flowState.value = UpdateFlowState.Idle
    }

    /**
     * Runs stages 1–4 of the update pipeline (pre-update backup -> free-space check -> verified
     * HTTPS download -> ApkVerifier security checks), stopping at [UpdateFlowState.Handover]
     * ("Ready to install") so [PackageInstaller] is committed ONLY after explicit user confirmation
     * via [confirmInstallHandover].
     */
    suspend fun install(u: Update) = withContext(Dispatchers.IO) {
        if (progress.value != null) return@withContext
        activeUpdateTarget = u
        error.value = null
        if (!urlPolicy.isTrustedReleaseAssetUrl(u.apkUrl, u.tag)) {
            failed(context.getString(R.string.set_b_update_bad_url), UpdateErrorKind.DOWNLOAD_FAILED, u)
            return@withContext
        }
        val file = File(context.cacheDir, MATFLIX_APK_NAME)
        file.delete()
        stagedApkFile = null
        var keepStagedFile = false
        try {
            // Stage 1: Automatic credential-free backup before each in-app update (#195).
            val backupMsg = context.getString(R.string.set_b_backing_up)
            progress.value = backupMsg
            flowState.value = UpdateFlowState.InProgress(
                update = u,
                stage = UpdateStage.BACKUP,
                totalBytes = u.apkSizeBytes ?: -1L,
                statusMessage = backupMsg,
                cancellable = true,
            )
            val saved = try { backup() } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w("Updater", "Backup before update failed", e)
                context.getString(R.string.set_b_backup_failed_updating)
            }
            if (saved != null) {
                progress.value = saved
                flowState.value = UpdateFlowState.InProgress(
                    update = u,
                    stage = UpdateStage.BACKUP,
                    totalBytes = u.apkSizeBytes ?: -1L,
                    statusMessage = saved,
                    cancellable = true,
                )
            }

            // Free storage check before downloading APK.
            val requiredBytes = maxOf((u.apkSizeBytes ?: 0L) * 2L, MIN_REQUIRED_FREE_BYTES)
            val freeBytes = usableSpaceBytes()
            if (freeBytes in 0L until requiredBytes) {
                Log.w("Updater", "Insufficient storage for update: free=$freeBytes required=$requiredBytes")
                failed(context.getString(R.string.upd_error_storage), UpdateErrorKind.INSUFFICIENT_STORAGE, u)
                return@withContext
            }

            // Stage 2: Download update with live byte & percentage tracking.
            val dlLabel = context.getString(R.string.set_b_downloading)
            progress.value = dlLabel
            flowState.value = UpdateFlowState.InProgress(
                update = u,
                stage = UpdateStage.DOWNLOAD,
                downloadedBytes = 0L,
                totalBytes = u.apkSizeBytes ?: -1L,
                statusMessage = dlLabel,
                cancellable = true,
            )
            executeVerifiedDownload(u).use { r ->
                val body = r.body ?: throw IOException("empty response body")
                val contentLength = body.contentLength()
                val total = if (contentLength > 0L) contentLength else (u.apkSizeBytes ?: -1L)
                body.byteStream().use { input ->
                    file.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var n: Int
                        var lastUiMs = 0L
                        while (input.read(buf).also { n = it } >= 0) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            out.write(buf, 0, n)
                            done += n
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastUiMs >= 100L || (total > 0L && done >= total)) {
                                lastUiMs = nowMs
                                val pctMsg = if (total > 0L) {
                                    context.getString(R.string.set_b_downloading_pct, ((done * 100L) / total).toInt().coerceIn(0, 100))
                                } else {
                                    dlLabel
                                }
                                progress.value = pctMsg
                                flowState.value = UpdateFlowState.InProgress(
                                    update = u,
                                    stage = UpdateStage.DOWNLOAD,
                                    downloadedBytes = done,
                                    totalBytes = total,
                                    statusMessage = pctMsg,
                                    cancellable = true,
                                )
                            }
                        }
                    }
                }
            }

            // Stage 3: Verify downloaded APK (archive integrity, package ID, production channel, versionCode, signing cert).
            val verifyMsg = context.getString(R.string.set_b_verifying)
            progress.value = verifyMsg
            flowState.value = UpdateFlowState.InProgress(
                update = u,
                stage = UpdateStage.VERIFY,
                downloadedBytes = file.length(),
                totalBytes = file.length(),
                statusMessage = verifyMsg,
                cancellable = true,
            )
            when (val verification = apkVerifier.verify(file)) {
                is ApkVerificationResult.Verified -> Unit
                ApkVerificationResult.CorruptArchive -> {
                    failed(context.getString(R.string.upd_error_corrupt), UpdateErrorKind.CORRUPT_APK, u)
                    return@withContext
                }
                is ApkVerificationResult.PackageMismatch -> {
                    Log.w("Updater", "Rejected APK with unexpected package ${verification.actualPackage} (expected ${verification.expectedPackage})")
                    failed(context.getString(R.string.upd_error_wrong_package), UpdateErrorKind.WRONG_PACKAGE, u)
                    return@withContext
                }
                is ApkVerificationResult.NonProductionBuild -> {
                    Log.w("Updater", "Rejected non-production APK build channel: ${verification.actualChannel}")
                    failed(context.getString(R.string.upd_error_wrong_channel), UpdateErrorKind.WRONG_CHANNEL, u)
                    return@withContext
                }
                is ApkVerificationResult.VersionNotNewer -> {
                    Log.w("Updater", "Rejected APK versionCode ${verification.archiveVersionCode} <= installed ${verification.installedVersionCode}")
                    failed(context.getString(R.string.set_b_update_not_newer), UpdateErrorKind.CORRUPT_APK, u)
                    return@withContext
                }
                ApkVerificationResult.SignatureMismatch -> {
                    Log.w("Updater", "Rejected APK due to signing certificate mismatch")
                    failed(context.getString(R.string.upd_error_signature), UpdateErrorKind.SIGNATURE_MISMATCH, u)
                    return@withContext
                }
            }

            // Stage 4: Ready to install — wait for explicit user handover confirmation before PackageInstaller commit.
            keepStagedFile = true
            stagedApkFile = file
            progress.value = null
            flowState.value = UpdateFlowState.Handover(update = u, apkFilePath = file.absolutePath)
            prompt.value = true
        } catch (e: CancellationException) {
            file.delete()
            stagedApkFile = null
            progress.value = null
            throw e
        } catch (e: UntrustedUpdateUrlException) {
            Log.w("Updater", "Rejected update download URL/redirect: ${e.message}")
            failed(context.getString(R.string.set_b_update_bad_url), UpdateErrorKind.DOWNLOAD_FAILED, u)
        } catch (e: HttpStatusException) {
            Log.w("Updater", "Update download HTTP error: ${e.code}", e)
            val msg = if (e.code == 403 || e.code == 429) {
                context.getString(R.string.set_b_check_rate_limited)
            } else {
                context.getString(R.string.upd_error_download, "HTTP ${e.code}")
            }
            failed(msg, UpdateErrorKind.DOWNLOAD_FAILED, u)
        } catch (e: Exception) {
            Log.w("Updater", "Update failed", e)
            failed(
                context.getString(R.string.upd_error_download, e.message ?: e.javaClass.simpleName),
                UpdateErrorKind.DOWNLOAD_FAILED,
                u,
            )
        } finally {
            if (!keepStagedFile) {
                file.delete()
            }
        }
    }

    /**
     * Stage 5: Commits the previously verified APK to Android's [PackageInstaller] ONLY after
     * the user explicitly selects "Install Update" in the Installation Handover modal.
     */
    suspend fun confirmInstallHandover() = withContext(Dispatchers.IO) {
        val handover = flowState.value as? UpdateFlowState.Handover ?: return@withContext
        val u = handover.update
        if (refreshInstallPermission() == InstallPermissionStatus.DENIED) {
            failed(context.getString(R.string.upd_error_permission), UpdateErrorKind.PERMISSION_MISSING, u)
            return@withContext
        }
        val file = stagedApkFile?.takeIf { it.exists() } ?: File(handover.apkFilePath).takeIf { it.exists() }
        if (file == null) {
            failed(context.getString(R.string.upd_error_corrupt), UpdateErrorKind.CORRUPT_APK, u)
            return@withContext
        }
        try {
            val installMsg = context.getString(R.string.set_b_installing)
            progress.value = installMsg
            flowState.value = UpdateFlowState.InProgress(
                update = u,
                stage = UpdateStage.INSTALL,
                downloadedBytes = file.length(),
                totalBytes = file.length(),
                statusMessage = installMsg,
                cancellable = false,
            )
            val installer = context.packageManager.packageInstaller
            val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
            installer.openSession(id).use { s ->
                s.openWrite(MATFLIX_APK_NAME, 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    s.fsync(out)
                }
                // Mutable: the installer adds the status extras UpdateReceiver reads.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                reopenMarker(context).createNewFile()
                s.commit(PendingIntent.getBroadcast(context, id, Intent(context, UpdateReceiver::class.java), flags).intentSender)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Updater", "PackageInstaller commit failed", e)
            reopenMarker(context).delete()
            failed(
                context.getString(R.string.upd_error_install_failed, e.message ?: e.javaClass.simpleName),
                UpdateErrorKind.INSTALL_FAILED,
                u,
            )
        } finally {
            file.delete()
            stagedApkFile = null
        }
    }

    internal fun failed(
        message: String,
        kind: UpdateErrorKind = UpdateErrorKind.INSTALL_FAILED,
        update: Update? = activeUpdateTarget ?: available.value,
    ) {
        progress.value = null
        error.value = message
        prompt.value = true
        if (update != null) {
            flowState.value = UpdateFlowState.Error(update = update, kind = kind, message = message)
        }
    }

    internal fun installCancelledByUser() {
        val u = activeUpdateTarget ?: available.value
        val msg = context.getString(R.string.upd_error_cancelled)
        progress.value = null
        error.value = msg
        prompt.value = true
        if (u != null) {
            flowState.value = UpdateFlowState.Error(update = u, kind = UpdateErrorKind.INSTALL_CANCELLED, message = msg)
        }
    }

    /** The installer confirmation screen is active (or completed). Keeps flow alive without force-terminating. */
    internal fun waitingForUser() {
        progress.value = null
    }
}

/** Exists while a one-click update is installing: BootReceiver reopens the app once it's replaced. */
fun reopenMarker(context: Context) = File(context.noBackupFilesDir, "reopen-after-update")

/** Release notes as plain text: no Markdown headings, bold or links' brackets, at most ~[max] characters. */
internal fun plainNotes(md: String, max: Int = 600): String = md.lines()
    .map { it.trimStart('#', ' ').replace("**", "").replace(Regex("""\[([^\]]+)\]\([^)]*\)"""), "$1") }
    .joinToString("\n").trim().let { if (it.length > max) it.take(max).substringBeforeLast('\n') + "\n…" else it }

/** Android's installer reports here: show its confirm screen, or say why the install didn't happen. Never auto-uninstalls. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val updater = (context.applicationContext as? IptvApp)?.container?.updater ?: return
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                updater.waitingForUser()
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> updater.waitingForUser() // the app restarts as the new version
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                reopenMarker(context).delete()
                updater.installCancelledByUser()
            }
            else -> {
                reopenMarker(context).delete()
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    ?: context.getString(R.string.set_b_install_error, status)
                val kind = when (status) {
                    PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateErrorKind.INSUFFICIENT_STORAGE
                    PackageInstaller.STATUS_FAILURE_INVALID -> UpdateErrorKind.CORRUPT_APK
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> UpdateErrorKind.SIGNATURE_MISMATCH
                    else -> UpdateErrorKind.INSTALL_FAILED
                }
                val msg = when (kind) {
                    UpdateErrorKind.INSUFFICIENT_STORAGE -> context.getString(R.string.upd_error_storage)
                    UpdateErrorKind.CORRUPT_APK -> context.getString(R.string.upd_error_corrupt)
                    UpdateErrorKind.SIGNATURE_MISMATCH -> context.getString(R.string.upd_error_signature)
                    else -> context.getString(R.string.upd_error_install_failed, detail)
                }
                updater.failed(msg, kind = kind)
            }
        }
    }
}
