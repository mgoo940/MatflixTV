package com.matflixtv.app.data.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.matflixtv.app.BuildConfig
import java.io.File
import java.security.MessageDigest

/** Manifest meta-data key identifying whether an APK is a production release, tvTest, or debug build. */
const val META_BUILD_CHANNEL = "com.matflixtv.app.BUILD_CHANNEL"

/** Only APKs declaring this manifest build channel are accepted by the in-app production updater. */
const val EXPECTED_PRODUCTION_BUILD_CHANNEL = "release"

/** Parsed metadata extracted from an APK archive or installed package for update verification. */
data class ApkMetadata(
    val packageName: String,
    val versionCode: Long,
    val signerDigests: Set<String>,
    val historyDigests: Set<String> = emptySet(),
    val buildChannel: String? = null,
)

/** Outcome of verifying a downloaded Matflix TV update APK before handing it to PackageInstaller. */
sealed class ApkVerificationResult {
    data class Verified(val packageName: String, val versionCode: Long) : ApkVerificationResult()
    data object CorruptArchive : ApkVerificationResult()
    data class PackageMismatch(val actualPackage: String, val expectedPackage: String) : ApkVerificationResult()
    data class NonProductionBuild(val actualChannel: String?) : ApkVerificationResult()
    data class VersionNotNewer(val archiveVersionCode: Long, val installedVersionCode: Long) : ApkVerificationResult()
    data object SignatureMismatch : ApkVerificationResult()
}

interface ApkVerifier {
    fun verify(apkFile: File): ApkVerificationResult
}

/** Computes a lowercase hex SHA-256 digest of [bytes]. */
internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/**
 * Pure verification of archive metadata against the installed Matflix TV package.
 * Fails closed on missing archive metadata, mismatched package ID, non-production build channel
 * (e.g. tvTest/debug/missing), non-increasing versionCode, or missing/incompatible signing digests.
 */
internal fun verifyApkMetadata(
    archive: ApkMetadata?,
    expectedPackage: String,
    installedVersionCode: Long,
    installedSignerDigests: Set<String>,
    expectedBuildChannel: String = EXPECTED_PRODUCTION_BUILD_CHANNEL,
): ApkVerificationResult {
    if (archive == null) return ApkVerificationResult.CorruptArchive
    if (archive.packageName != expectedPackage) {
        return ApkVerificationResult.PackageMismatch(archive.packageName, expectedPackage)
    }
    if (archive.buildChannel != expectedBuildChannel) {
        return ApkVerificationResult.NonProductionBuild(archive.buildChannel)
    }
    if (archive.versionCode <= installedVersionCode) {
        return ApkVerificationResult.VersionNotNewer(archive.versionCode, installedVersionCode)
    }
    if (!signaturesCompatible(installedSignerDigests, archive.signerDigests, archive.historyDigests)) {
        return ApkVerificationResult.SignatureMismatch
    }
    return ApkVerificationResult.Verified(archive.packageName, archive.versionCode)
}

/**
 * Checks whether [archiveCurrentDigests] (or its APK Signature Scheme v3 signing lineage [archiveHistoryDigests])
 * is upgrade-compatible with [installedDigests]. Empty digest sets always fail closed.
 */
internal fun signaturesCompatible(
    installedDigests: Set<String>,
    archiveCurrentDigests: Set<String>,
    archiveHistoryDigests: Set<String> = emptySet(),
): Boolean {
    if (installedDigests.isEmpty() || archiveCurrentDigests.isEmpty()) return false
    if (installedDigests == archiveCurrentDigests) return true
    if (installedDigests.size == 1 && archiveHistoryDigests.isNotEmpty() && installedDigests.single() in archiveHistoryDigests) {
        return true
    }
    return false
}

/** Android PackageManager-backed APK verifier used before committing a PackageInstaller session. */
class AndroidApkVerifier(
    private val context: Context,
    private val expectedPackage: String = BuildConfig.APPLICATION_ID,
    private val expectedBuildChannel: String = EXPECTED_PRODUCTION_BUILD_CHANNEL,
) : ApkVerifier {
    override fun verify(apkFile: File): ApkVerificationResult {
        if (!apkFile.isFile || apkFile.length() <= 0L) return ApkVerificationResult.CorruptArchive
        val pm = context.packageManager
        val installedInfo = runCatching { getInstalledPackageInfo(pm, context.packageName) }.getOrNull()
            ?: return ApkVerificationResult.SignatureMismatch
        val installedVersionCode = PackageInfoCompat.getLongVersionCode(installedInfo)
        val (installedSigners, _) = extractSignerDigests(installedInfo)
        val archiveInfo = runCatching { getArchivePackageInfo(pm, apkFile.absolutePath) }.getOrNull()
            ?: return ApkVerificationResult.CorruptArchive
        val archivePackage = archiveInfo.packageName ?: return ApkVerificationResult.CorruptArchive
        val (archiveSigners, archiveHistory) = extractSignerDigests(archiveInfo)
        val archiveChannel = archiveInfo.applicationInfo?.metaData?.getString(META_BUILD_CHANNEL)
        val metadata = ApkMetadata(
            packageName = archivePackage,
            versionCode = PackageInfoCompat.getLongVersionCode(archiveInfo),
            signerDigests = archiveSigners,
            historyDigests = archiveHistory,
            buildChannel = archiveChannel,
        )
        return verifyApkMetadata(
            archive = metadata,
            expectedPackage = expectedPackage,
            installedVersionCode = installedVersionCode,
            installedSignerDigests = installedSigners,
            expectedBuildChannel = expectedBuildChannel,
        )
    }

    @Suppress("DEPRECATION")
    private fun getInstalledPackageInfo(pm: PackageManager, packageName: String): PackageInfo {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageInfo(packageName, flags)
        }
    }

    @Suppress("DEPRECATION")
    private fun getArchivePackageInfo(pm: PackageManager, archivePath: String): PackageInfo? {
        val flags = PackageManager.GET_META_DATA or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(archivePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageArchiveInfo(archivePath, flags)
        }
    }

    @Suppress("DEPRECATION")
    private fun extractSignerDigests(info: PackageInfo): Pair<Set<String>, Set<String>> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet<String>() to emptySet()
            val current = signingInfo.apkContentsSigners.orEmpty().toDigestSet()
            val history = if (!signingInfo.hasMultipleSigners()) {
                signingInfo.signingCertificateHistory.orEmpty().toDigestSet()
            } else {
                emptySet()
            }
            return current to history
        }
        return info.signatures.orEmpty().toDigestSet() to emptySet()
    }

    private fun Array<out Signature?>.toDigestSet(): Set<String> =
        mapNotNull { sig -> sig?.toByteArray()?.takeIf { it.isNotEmpty() }?.let(::sha256Hex) }.toSet()
}
