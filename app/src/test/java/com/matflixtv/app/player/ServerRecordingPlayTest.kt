package com.matflixtv.app.player

import com.matflixtv.app.recording.RecStatus
import com.matflixtv.app.recording.RecordingEntity
import com.matflixtv.app.recording.playable
import com.matflixtv.app.recording.recordingHeaders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerRecordingPlayTest {
    private fun rec(serverId: Int?, location: String?) = RecordingEntity(providerId = 1, channelId = 1, channelName = "C", channelLogo = null, title = "t",
        description = null, scheduledStart = 1, scheduledEnd = 2, programmeStart = null, status = RecStatus.DONE, location = location, serverId = serverId)

    @Test fun headersOnlyForServerRows() {
        assertEquals(mapOf("X-API-Key" to "k1"), recordingHeaders(rec(44, "http://d:9191/api/channels/recordings/44/file/"), "k1"))
        assertEquals(emptyMap<String, String>(), recordingHeaders(rec(44, "http://d"), null))
    }

    @Test fun localRowGetsNoHeaders() = assertEquals(emptyMap<String, String>(), recordingHeaders(rec(null, "/data/r.ts"), "k1"))

    @Test fun serverRowIsPlayable() = assertTrue(rec(44, "http://d:9191/api/channels/recordings/44/file/").playable())
}
