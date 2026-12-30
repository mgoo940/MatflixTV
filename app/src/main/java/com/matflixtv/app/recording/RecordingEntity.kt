package com.matflixtv.app.recording

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

enum class RecStatus { SCHEDULED, RECORDING, DONE, STOPPED, FAILED, SKIPPED, MISSED }
enum class RecStorage { INTERNAL, USB, SMB }

/** One recording, scheduled or made. No foreign keys: rows (and their files) outlive deleted playlists and channels. */
@Entity(tableName = "recording", indices = [Index("status"), Index("scheduledStart")])
data class RecordingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val providerId: Long,
    val channelId: Long?,
    val channelName: String,
    val channelLogo: String?,
    val title: String,
    val description: String?,
    /** With padding. */
    val scheduledStart: Long,
    val scheduledEnd: Long,
    /** The guide programme's start (null for Record now): marks the programme as scheduled in menus and the guide. */
    val programmeStart: Long?,
    val actualStart: Long? = null,
    val actualEnd: Long? = null,
    val status: RecStatus = RecStatus.SCHEDULED,
    val statusReason: String? = null,
    /** Set when recording starts: Save to may change in between. */
    val storage: RecStorage? = null,
    /** A file path, or smb://server/share/path. */
    val location: String? = null,
    val bytes: Long = 0,
    val positionMs: Long = 0,
    /** "Keep watching" was picked at the 1-minute warning. */
    val skipAsked: Boolean = false,
    val episodeNum: String? = null,
    /** Made by this rule (#219), and which episode it took it for. */
    val ruleId: Long? = null,
    val episodeKey: String? = null,
    /** Made and kept by the Dispatcharr server (its recording id): this row only mirrors it, nothing local records, arms or counts it. */
    val serverId: Int? = null,
)

@Dao
interface RecordingDao {
    @Insert suspend fun insert(r: RecordingEntity): Long
    @Update suspend fun update(r: RecordingEntity)
    @Query("SELECT * FROM recording WHERE id = :id") suspend fun get(id: Long): RecordingEntity?
    @Query("DELETE FROM recording WHERE id = :id") suspend fun delete(id: Long)

    /** Recording and scheduled first (soonest first), then the rest newest first. */
    @Query("""SELECT * FROM recording ORDER BY CASE WHEN status IN ('RECORDING','SCHEDULED') THEN 0 ELSE 1 END,
        CASE WHEN status IN ('RECORDING','SCHEDULED') THEN scheduledStart ELSE -COALESCE(actualStart, scheduledStart) END""")
    fun observeAll(): Flow<List<RecordingEntity>>

    /** The box's own recordings only (server mirrors are left out): every local recording path reads this. */
    @Query("SELECT * FROM recording WHERE status IN (:s) AND serverId IS NULL") suspend fun withStatus(vararg s: RecStatus): List<RecordingEntity>
    @Query("SELECT * FROM recording WHERE providerId = :providerId AND serverId IS NOT NULL") suspend fun serverRows(providerId: Long): List<RecordingEntity>
    @Query("DELETE FROM recording WHERE serverId IS NOT NULL AND providerId NOT IN (SELECT id FROM provider)") suspend fun dropOrphanServerRows()
    @Query("SELECT * FROM recording WHERE providerId = :providerId") suspend fun byProvider(providerId: Long): List<RecordingEntity>
    @Query("SELECT COUNT(*) FROM recording WHERE providerId = :providerId") suspend fun countForProvider(providerId: Long): Int
    @Query("SELECT * FROM recording WHERE channelId = :channelId AND status IN (:statuses) ORDER BY scheduledStart")
    suspend fun onChannel(channelId: Long, statuses: List<RecStatus>): List<RecordingEntity>
    @Query("UPDATE recording SET positionMs = :ms WHERE id = :id") suspend fun setPosition(id: Long, ms: Long)
    @Query("UPDATE recording SET bytes = :bytes WHERE id = :id") suspend fun setBytes(id: Long, bytes: Long)
}

/** Saved from catch-up (#103): the programme had ended when the saving started. */
val RecordingEntity.fromCatchUp get() = actualStart?.let { scheduledEnd <= it } == true

/** Canonical tombstone key for a local/USB/SMB recording file path or URI. */
fun recordingLocationKey(location: String): String = "loc:${location.trim()}"

/** Canonical tombstone key for a Dispatcharr server recording mirror. */
fun recordingServerKey(providerId: Long, serverId: Int): String = "server:$providerId:$serverId"

/** Canonical tombstone key for [r], used to prevent deleted recordings from reappearing on rescan. */
fun recordingDeletionKey(r: RecordingEntity): String? = when {
    r.serverId != null -> recordingServerKey(r.providerId, r.serverId)
    !r.location.isNullOrBlank() -> recordingLocationKey(r.location)
    else -> null
}

