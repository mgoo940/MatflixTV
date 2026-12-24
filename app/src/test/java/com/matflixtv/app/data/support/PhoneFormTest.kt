package com.matflixtv.app.data.support

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneFormTest {
    @Test fun onlyTheTokenPathAnswers() {
        assertEquals("GET", phoneRequest("GET /addplaylist HTTP/1.1", "addplaylist"))
        assertEquals("GET", phoneRequest("GET /AddPlaylist/ HTTP/1.1", "addplaylist"))
        assertEquals("POST", phoneRequest("POST /addplaylist HTTP/1.1\r", "addplaylist"))
        assertNull(phoneRequest("GET /editplaylist HTTP/1.1", "addplaylist"))
        assertNull(phoneRequest("GET /addplaylist?x=1 HTTP/1.1", "addplaylist"))
        assertNull(phoneRequest("PUT /addplaylist HTTP/1.1", "addplaylist"))
    }

    @Test fun formBodyDecodes() {
        assertEquals(mapOf("xurl" to "http://a.b:80", "user" to "me & you", "pass" to ""),
            parseForm("xurl=http%3A%2F%2Fa.b%3A80&user=me+%26+you&pass="))
    }

    /** The page as a phone gets it; a copy goes to build/ for a look in a browser. */
    @Test fun servesTheFormInTheAppsLookWithoutSecrets() {
        var sent: Map<String, String>? = null
        val server = PhoneFormServer(java.net.InetAddress.getLoopbackAddress(), "restorelogin", "Login for Playlist 1", emptyList(), "",
            listOf(PhoneField("user", "Username", "me"), PhoneField("pass", "Password", "hunter2", secret = true)), "Send to TV", "Sent") { sent = it }
        try {
            val html = java.net.URL(server.url).readText()
            java.io.File("build/phone-form.html").writeText(html)
            assertTrue(html.contains("<main>") && html.contains("backdrop-filter") && html.contains("value=\"me\""))
            assertTrue(!html.contains("hunter2"))
            val c = java.net.URL(server.url).openConnection() as java.net.HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true; c.outputStream.use { it.write("user=you&pass=pw".toByteArray()) }
            assertEquals(200, c.responseCode)
            assertEquals(mapOf("user" to "you", "pass" to "pw"), sent)
        } finally { server.stop() }
    }
}
