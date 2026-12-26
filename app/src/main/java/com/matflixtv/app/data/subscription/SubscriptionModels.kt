package com.matflixtv.app.data.subscription

import kotlinx.serialization.Serializable
import com.matflixtv.app.data.source.XUserInfo

/** Classification of the `exp_date` field returned by Xtream Codes `player_api.php`. */
@Serializable
enum class ExpiryKind {
    /** Valid positive Unix timestamp converted to epoch milliseconds. */
    TIMESTAMP,
    /** Provider explicitly confirmed no expiry applies (e.g. null, empty string, or "0"). */
    NO_EXPIRY,
    /** Missing or malformed expiry field; do not assume expired or unlimited. */
    UNKNOWN,
}

/** Snapshot captured directly from an existing `player_api.php` account response. */
data class XtreamAccountSnapshot(
    val userInfo: XUserInfo,
    val expiryKind: ExpiryKind,
    val expiryEpochMs: Long?,
)

/** Normalises an Xtream server URL into a stable host[:port][/path] identity key for account continuity. */
fun normalizeSubscriptionServerKey(serverUrl: String?): String? {
    val raw = serverUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val withScheme = if (raw.contains("://")) raw else "http://$raw"
    val parsed = runCatching { java.net.URI(withScheme) }.getOrNull()
    val host = parsed?.host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    if (host != null) {
        val port = parsed.port.takeIf { it > 0 && it != 80 && it != 443 }
        val path = parsed.path?.trimEnd('/')?.lowercase().orEmpty()
        return buildString {
            append(host)
            if (port != null) append(':').append(port)
            if (path.isNotEmpty() && path != "/player_api.php") append(path)
        }
    }
    return raw.lowercase().trimEnd('/')
}

/** Whether two Xtream subscription snapshots represent the same underlying subscriber account. */
enum class AccountContinuity {
    SAME_ACCOUNT,
    ACCOUNT_CHANGED,
    LEGACY_UNKNOWN,
}

/**
 * Classifies account continuity between a previously cached subscription and a newly verified response.
 * - Usernames are compared case-sensitively after trimming surrounding whitespace.
 * - Server identities are compared via [normalizeSubscriptionServerKey].
 * - Missing username on either side returns [AccountContinuity.LEGACY_UNKNOWN] so legacy records never
 *   produce false extension or reactivation notifications.
 */
fun classifyAccountContinuity(
    previousUsername: String?,
    previousServerKey: String?,
    newUsername: String?,
    newServerKey: String?,
): AccountContinuity {
    val prevUser = previousUsername?.trim()?.takeIf { it.isNotEmpty() }
    val currUser = newUsername?.trim()?.takeIf { it.isNotEmpty() }
    if (prevUser == null || currUser == null) return AccountContinuity.LEGACY_UNKNOWN
    if (prevUser != currUser) return AccountContinuity.ACCOUNT_CHANGED
    val prevServer = normalizeSubscriptionServerKey(previousServerKey)
    val currServer = normalizeSubscriptionServerKey(newServerKey)
    if (prevServer != null && currServer != null && prevServer != currServer) {
        return AccountContinuity.ACCOUNT_CHANGED
    }
    return AccountContinuity.SAME_ACCOUNT
}

/**
 * Locally cached non-sensitive Xtream subscription details for a single playlist.
 * Passwords and auth tokens are never stored here.
 */
@Serializable
data class CachedSubscription(
    val providerId: Long,
    val playlistName: String,
    val username: String? = null,
    val serverKey: String? = null,
    val rawStatus: String? = null,
    val auth: Int? = null,
    val expiryKind: ExpiryKind = ExpiryKind.UNKNOWN,
    val expiryEpochMs: Long? = null,
    val maxConnections: Int? = null,
    val activeConnections: Int? = null,
    val lastCheckedAtMs: Long,
    /** True only when the IPTV server itself reliably confirmed expiration. */
    val serverConfirmedExpired: Boolean = false,
) {
    val normalizedStatus: String get() = rawStatus?.trim()?.lowercase().orEmpty()

    val isInactiveStatus: Boolean
        get() = normalizedStatus in INACTIVE_STATUSES

    val isExplicitlyExpiredStatus: Boolean
        get() = normalizedStatus == "expired"

    val isActiveAccount: Boolean
        get() = !serverConfirmedExpired && !isExplicitlyExpiredStatus && !isInactiveStatus &&
            (auth == 1 || normalizedStatus == "active")

    /**
     * True only when the account is active AND has either a valid future expiry timestamp
     * or an explicitly confirmed unlimited (no expiry) entitlement.
     */
    fun hasConfirmedActiveAccess(nowMs: Long): Boolean =
        isActiveAccount && when (expiryKind) {
            ExpiryKind.TIMESTAMP -> expiryEpochMs != null && expiryEpochMs > nowMs
            ExpiryKind.NO_EXPIRY -> true
            ExpiryKind.UNKNOWN -> false
        }

    companion object {
        private val INACTIVE_STATUSES = setOf("disabled", "banned", "suspended", "inactive", "cancelled", "canceled")
    }
}

/** Visual and logical subscription health state derived locally from cached data. */
enum class SubscriptionHealth {
    /** Green: Active, more than 14 days remaining. */
    ACTIVE,
    /** Green: Active, provider confirmed no expiry date. */
    ACTIVE_NO_EXPIRY,
    /** Amber: Active, 14 days or less remaining (including < 24 hours). */
    EXPIRING_SOON,
    /** Red: Server reliably confirmed subscription expired. */
    EXPIRED,
    /** Red: Server confirmed account suspended, disabled, or banned. */
    INACTIVE,
    /** Grey: Cached expiry date passed locally, but current status has not been verified with server. */
    EXPIRED_UNVERIFIED,
    /** Grey: No cached data yet or server returned missing/malformed status/expiry. */
    UNKNOWN,
}

/** Colour bucket for status badges and accents. */
enum class SubscriptionBadgeColor { GREEN, AMBER, RED, GREY }

/** Reminder schedule tier for approaching/confirmed expiry. */
enum class ReminderTier {
    DAYS_8_TO_14,
    DAYS_4_TO_7,
    DAYS_1_TO_3,
    UNDER_24_HOURS,
    EXPIRED,
}

/** Derived local evaluation of a playlist's subscription at a specific instant. */
data class SubscriptionEvaluation(
    val health: SubscriptionHealth,
    val badgeColor: SubscriptionBadgeColor,
    val daysRemaining: Int? = null,
    val hoursRemaining: Int? = null,
    val reminderTier: ReminderTier? = null,
    val reminderBucketKey: String? = null,
)

/** Reminder history persisted per playlist and tied to a specific expiry timestamp and account identity. */
@Serializable
data class ReminderHistory(
    val expiryEpochMs: Long,
    val shownBuckets: Set<String> = emptySet(),
    val username: String? = null,
    val serverKey: String? = null,
)

@Serializable
enum class RenewalKind {
    /** Active or expired subscription whose expiry date was extended. */
    EXTENDED,
    /** Previously expired or inactive account reactivated without an extended expiry date. */
    REACTIVATED,
}

/** Persisted pending renewal confirmation so it survives app closure or deferred fullscreen playback. */
@Serializable
data class PendingRenewalNotification(
    val providerId: Long,
    val playlistName: String,
    val kind: RenewalKind,
    val previousExpiryEpochMs: Long? = null,
    val newExpiryEpochMs: Long? = null,
    val extensionLabel: String? = null,
    val dedupeKey: String,
    val username: String? = null,
    val serverKey: String? = null,
)

@Serializable
internal data class PersistedSubscriptionStore(
    val accounts: Map<Long, CachedSubscription> = emptyMap(),
    val reminderHistory: Map<Long, ReminderHistory> = emptyMap(),
    val pendingRenewals: Map<Long, PendingRenewalNotification> = emptyMap(),
    val deliveredRenewalKeys: Map<Long, String> = emptyMap(),
)

/** Classification of manual subscription recheck errors so UI can explain connectivity vs auth failures. */
enum class RecheckFailureKind {
    CONNECTION,
    INVALID_CREDENTIALS,
    NOT_XTREAM,
    UNKNOWN,
}

/** Result of a manual lightweight subscription verification request. */
sealed interface RecheckResult {
    data class Success(
        val cached: CachedSubscription,
        val renewal: PendingRenewalNotification? = null,
    ) : RecheckResult

    data class Failure(
        val kind: RecheckFailureKind,
        val message: String,
    ) : RecheckResult
}

/** Active subscription prompt ready to show on a browsing screen. */
sealed interface SubscriptionPrompt {
    val providerId: Long
    val playlistName: String

    data class Renewed(
        val notification: PendingRenewalNotification,
    ) : SubscriptionPrompt {
        override val providerId: Long get() = notification.providerId
        override val playlistName: String get() = notification.playlistName
    }

    data class ExpiringSoon(
        override val providerId: Long,
        override val playlistName: String,
        val username: String?,
        val expiryEpochMs: Long,
        val daysRemaining: Int?,
        val hoursRemaining: Int?,
        val bucketKey: String,
    ) : SubscriptionPrompt

    data class Expired(
        override val providerId: Long,
        override val playlistName: String,
        val username: String?,
        val expiryEpochMs: Long?,
        val bucketKey: String,
    ) : SubscriptionPrompt
}
