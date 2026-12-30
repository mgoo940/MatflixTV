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

    @Test fun phoneLoginCheckboxRendersDefaultCheckedAndSubmitsExplicitConsentValue() {
        val supportCopy = "Use your Matflix TV credentials to automatically connect and reconnect your associated Stremio account."
        val fields = listOf(
            PhoneField("user", "Username", ""),
            PhoneField("pass", "Password", "", secret = true),
            PhoneField(
                key = "autoLinkStremio",
                label = "Automatically link Stremio",
                value = "1",
                checkbox = true,
                checked = true,
                hint = supportCopy,
            ),
        )

        fun postAndCapture(body: String): Pair<String, Map<String, String>?> {
            var sent: Map<String, String>? = null
            val server = PhoneFormServer(
                java.net.InetAddress.getLoopbackAddress(),
                "addplaylist",
                "Sign in to Matflix TV",
                emptyList(),
                "",
                fields,
                "Sign In",
                "Sent",
            ) { sent = it }
            return try {
                val html = java.net.URL(server.url).readText()
                val conn = java.net.URL(server.url).openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray()) }
                assertEquals(200, conn.responseCode)
                html to sent
            } finally {
                server.stop()
            }
        }

        // Checked submission: browser posts hidden 0 followed by checkbox 1 -> later duplicate wins ("1").
        val (html, checkedSent) = postAndCapture("user=billy&pass=secret&autoLinkStremio=0&autoLinkStremio=1")
        assertTrue("Must emit hidden fallback value=0 before checkbox", html.contains("<input type=hidden name=\"autoLinkStremio\" value=\"0\">"))
        assertTrue("Must render checkbox enabled by default", html.contains("<input type=checkbox name=\"autoLinkStremio\" value=\"1\" checked>"))
        assertTrue("Must display exact supporting explanation text", html.contains(supportCopy))
        assertTrue("Must display Sign In button", html.contains(">Sign In</button>"))
        assertEquals("1", checkedSent?.get("autoLinkStremio"))

        // Unchecked submission: browser posts only hidden 0 -> explicitly "0".
        val (_, uncheckedSent) = postAndCapture("user=billy&pass=secret&autoLinkStremio=0")
        assertEquals("0", uncheckedSent?.get("autoLinkStremio"))

        // Missing parameter submission: never inferred as enabled.
        val (_, missingSent) = postAndCapture("user=billy&pass=secret")
        assertNull(missingSent?.get("autoLinkStremio"))
    }
}
