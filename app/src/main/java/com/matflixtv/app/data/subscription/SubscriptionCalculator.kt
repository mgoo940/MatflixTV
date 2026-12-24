package com.matflixtv.app.data.subscription

import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * Local calendar-aware subscription countdown, reminder threshold, and renewal extension calculations.
 * Performs all date/duration math locally without network requests or timers.
 */
object SubscriptionCalculator {
    const val HOUR_MS = 3_600_000L
    const val DAY_MS = 86_400_000L
    private const val FOURTEEN_DAYS_MS = 14L * DAY_MS

    /**
     * Evaluates a cached subscription locally at [nowMs].
     * Never declares a subscription definitively expired solely because a cached date passed locally.
     */
    fun evaluate(
        cached: CachedSubscription?,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): SubscriptionEvaluation {
        if (cached == null) {
            return SubscriptionEvaluation(SubscriptionHealth.UNKNOWN, SubscriptionBadgeColor.GREY)
        }
        if (cached.serverConfirmedExpired || cached.isExplicitlyExpiredStatus) {
            return SubscriptionEvaluation(
                health = SubscriptionHealth.EXPIRED,
                badgeColor = SubscriptionBadgeColor.RED,
                reminderTier = ReminderTier.EXPIRED,
                reminderBucketKey = "EXPIRED",
            )
        }
        if (cached.isInactiveStatus) {
            return SubscriptionEvaluation(SubscriptionHealth.INACTIVE, SubscriptionBadgeColor.RED)
        }
        if (!cached.isActiveAccount) {
            return SubscriptionEvaluation(SubscriptionHealth.UNKNOWN, SubscriptionBadgeColor.GREY)
        }
        return when (cached.expiryKind) {
            ExpiryKind.NO_EXPIRY -> SubscriptionEvaluation(
                health = SubscriptionHealth.ACTIVE_NO_EXPIRY,
                badgeColor = SubscriptionBadgeColor.GREEN,
            )
            ExpiryKind.UNKNOWN -> SubscriptionEvaluation(
                health = SubscriptionHealth.UNKNOWN,
                badgeColor = SubscriptionBadgeColor.GREY,
            )
            ExpiryKind.TIMESTAMP -> {
                val expiry = cached.expiryEpochMs
                    ?: return SubscriptionEvaluation(SubscriptionHealth.UNKNOWN, SubscriptionBadgeColor.GREY)
                val remainingMs = expiry - nowMs
                if (remainingMs <= 0L) {
                    // Cached expiry passed locally without server confirmation: report clearly as unverified.
                    return SubscriptionEvaluation(
                        health = SubscriptionHealth.EXPIRED_UNVERIFIED,
                        badgeColor = SubscriptionBadgeColor.GREY,
                    )
                }
                if (remainingMs < DAY_MS) {
                    val hours = ((remainingMs + HOUR_MS - 1L) / HOUR_MS).toInt().coerceIn(1, 23)
                    return SubscriptionEvaluation(
                        health = SubscriptionHealth.EXPIRING_SOON,
                        badgeColor = SubscriptionBadgeColor.AMBER,
                        hoursRemaining = hours,
                        reminderTier = ReminderTier.UNDER_24_HOURS,
                        reminderBucketKey = "UNDER_24H",
                    )
                }
                val days = ((remainingMs + DAY_MS - 1L) / DAY_MS).toInt().coerceAtLeast(1)
                if (remainingMs > FOURTEEN_DAYS_MS) {
                    SubscriptionEvaluation(
                        health = SubscriptionHealth.ACTIVE,
                        badgeColor = SubscriptionBadgeColor.GREEN,
                        daysRemaining = days,
                    )
                } else {
                    val (tier, bucket) = when {
                        days >= 8 -> ReminderTier.DAYS_8_TO_14 to "DAYS_8_14"
                        days >= 4 -> ReminderTier.DAYS_4_TO_7 to "DAYS_4_7"
                        else -> {
                            val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
                            ReminderTier.DAYS_1_TO_3 to "DAILY_$today"
                        }
                    }
                    SubscriptionEvaluation(
                        health = SubscriptionHealth.EXPIRING_SOON,
                        badgeColor = SubscriptionBadgeColor.AMBER,
                        daysRemaining = days,
                        reminderTier = tier,
                        reminderBucketKey = bucket,
                    )
                }
            }
        }
    }

    /**
     * Calculates a human-readable extension duration (e.g. "+1 month", "+3 months", "+6 months",
     * "+12 months", "+18 months", "+14 days", "+1 month, 15 days").
     *
     * Accounts for calendar month lengths, month-end dates (e.g. Jan 31 -> Feb 28/29), and leap years.
     * For previously expired subscriptions ([wasExpired] == true), never counts inactive elapsed time
     * since [previousExpiryEpochMs] as purchased duration; returns a standard duration only when
     * [detectedAtMs] -> [newExpiryEpochMs] reliably matches a standard subscription period, else null.
     */
    fun formatExtensionDuration(
        previousExpiryEpochMs: Long,
        newExpiryEpochMs: Long,
        detectedAtMs: Long,
        wasExpired: Boolean,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String? {
        if (newExpiryEpochMs <= previousExpiryEpochMs) return null
        val newDate = Instant.ofEpochMilli(newExpiryEpochMs).atZone(zone).toLocalDate()
        if (wasExpired || previousExpiryEpochMs < detectedAtMs) {
            // Previously expired account reactivated with a new expiry: do NOT count the inactive gap.
            if (newExpiryEpochMs <= detectedAtMs) return null
            val today = Instant.ofEpochMilli(detectedAtMs).atZone(zone).toLocalDate()
            val standardMonths = matchStandardSubscriptionMonths(today, newDate)
            return standardMonths?.let(::formatMonths)
        }
        val prevDate = Instant.ofEpochMilli(previousExpiryEpochMs).atZone(zone).toLocalDate()
        val totalDays = ChronoUnit.DAYS.between(prevDate, newDate)
        if (totalDays <= 0L) {
            // Sub-day extension: round to hours if at least 1 hour, else null.
            val hours = ((newExpiryEpochMs - previousExpiryEpochMs) / HOUR_MS).toInt()
            return if (hours >= 1) "+$hours ${if (hours == 1) "hour" else "hours"}" else null
        }
        // 1. Exact calendar month match (handles 28/29/30/31-day months, month-end clamping, and leap years).
        exactCalendarMonths(prevDate, newDate)?.let { return formatMonths(it) }
        // 2. Standard fixed-day IPTV panel periods (e.g. 30d = 1 month, 90d = 3 months, 180d = 6 months, 365/366d = 12 months).
        matchFixedDayStandardMonths(totalDays)?.let { return formatMonths(it) }
        // 3. Non-standard durations: days if under 1 month, else months + days.
        if (totalDays < 30L) {
            return "+$totalDays ${if (totalDays == 1L) "day" else "days"}"
        }
        val period = Period.between(prevDate, newDate)
        val months = period.years * 12 + period.months
        val days = period.days
        return when {
            months <= 0 -> "+$totalDays ${if (totalDays == 1L) "day" else "days"}"
            days <= 0 -> formatMonths(months)
            else -> "+$months ${if (months == 1) "month" else "months"}, $days ${if (days == 1) "day" else "days"}"
        }
    }

    private fun exactCalendarMonths(start: LocalDate, end: LocalDate): Int? {
        val approxMonths = ((end.year - start.year) * 12 + (end.monthValue - start.monthValue)).coerceAtLeast(1)
        for (candidate in (approxMonths - 1).coerceAtLeast(1)..(approxMonths + 1)) {
            if (start.plusMonths(candidate.toLong()) == end) return candidate
        }
        return null
    }

    private fun matchFixedDayStandardMonths(totalDays: Long): Int? = when (totalDays) {
        30L -> 1
        90L -> 3
        180L -> 6
        365L, 366L -> 12
        547L, 548L -> 18
        730L, 731L -> 24
        else -> null
    }

    private fun matchStandardSubscriptionMonths(start: LocalDate, end: LocalDate): Int? {
        val totalDays = ChronoUnit.DAYS.between(start, end)
        if (totalDays <= 0L) return null
        val standard = listOf(1, 3, 6, 12, 18, 24)
        for (m in standard) {
            val target = start.plusMonths(m.toLong())
            if (abs(ChronoUnit.DAYS.between(target, end)) <= 1L) return m
        }
        return matchFixedDayStandardMonths(totalDays)
    }

    private fun formatMonths(months: Int): String =
        if (months == 1) "+1 month" else "+$months months"
}
