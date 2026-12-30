package com.matflixtv.app.data.support

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/** One phone form field: [key] is sent back, [secret] fields are never filled in (blank = keep what the TV has). */
data class PhoneField(
    val key: String,
    val label: String,
    val value: String = "",
    val secret: Boolean = false,
    val types: Set<String> = emptySet(),
    val checkbox: Boolean = false,
    val checked: Boolean = false,
    val hint: String = "",
)

/**
 * Add / edit playlist from a phone: serves a form at /[path] on the local network (a short address people can type) and
 * hands the first submitted form to [onSubmit] (then stops). No secret is ever in the page, and a sent form only fills the
 * TV's fields (Save is still pressed on the TV), so the guessable address is acceptable. [types] non-empty = a type picker; each field shows only for its [PhoneField.types].
 */
class PhoneFormServer(
    addr: InetAddress, private val path: String, private val title: String, private val types: List<String>, private val type: String,
    private val fields: List<PhoneField>, private val sendLabel: String, private val doneText: String,
    private val fieldsProvider: (() -> List<PhoneField>)? = null,
    private val onSubmit: (Map<String, String>) -> Unit,
) {
    // Port 80 needs root on Android: a fixed 8080 keeps the address short, any free port if it's taken.
    private val socket = ServerSocket().apply {
        reuseAddress = true // the next link binds 8080 again straight after a send
        runCatching { bind(java.net.InetSocketAddress(addr, PORT), 4) }.getOrElse { bind(java.net.InetSocketAddress(addr, 0), 4) }
    }
    /** What to type: no scheme, so it's short. */
    val address = "${addr.hostAddress}:${socket.localPort}/$path"
    val url = "http://$address"

    init { Thread({ loop() }, "phone-form").apply { isDaemon = true }.start() }

    fun stop() = runCatching { socket.close() }

    private fun loop() {
        while (!socket.isClosed) {
            try { socket.accept().use { handle(it) } } catch (e: IOException) { /* closed, or a client went away */ }
        }
    }

    private fun handle(c: Socket) {
        c.soTimeout = 10_000
        val inp = c.getInputStream()
        val head = StringBuilder()
        while (head.length < 8192 && !head.endsWith("\r\n\r\n")) { val b = inp.read(); if (b < 0) break; head.append(b.toChar()) }
        val out = c.getOutputStream()
        fun reply(status: String, html: String) {
            val body = html.toByteArray()
            out.write(("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray()); out.write(body); out.flush()
        }
        when (phoneRequest(head.lineSequence().first(), path)) {
            "GET" -> reply("200 OK", page())
            "POST" -> {
                val len = Regex("(?im)^content-length:\\s*(\\d+)").find(head)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..MAX_BODY }
                    ?: return reply("413 Payload Too Large", "")
                val body = ByteArray(len).also { var n = 0; while (n < len) { val r = inp.read(it, n, len - n); if (r < 0) break; n += r } }
                onSubmit(parseForm(String(body, Charsets.UTF_8)))
                reply("200 OK", shell("<p>${esc(doneText)}</p>"))
                stop() // one form per QR code
            }
            else -> reply("404 Not Found", "")
        }
    }

    private fun page(): String {
        val currentFields = fieldsProvider?.invoke() ?: fields
        val picker = if (types.isEmpty()) "<input type=hidden name=type value=\"${esc(type)}\">"
            else "<select name=type id=t>" + types.joinToString("") { "<option${if (it == type) " selected" else ""}>${esc(it)}</option>" } + "</select>"
        // Secrets are never filled in; passwords are masked, a (blank) address isn't: typed blind, a long URL goes wrong.
        // Checkbox fields emit a leading hidden "0" paired with a checkbox "1" so unchecked submissions explicitly send "0"
        // (parseForm gives precedence to the later duplicate when checked) and missing parameters never imply consent.
        val rows = currentFields.joinToString("") { f ->
            if (f.checkbox) {
                val hintHtml = if (f.hint.isNotBlank()) "<span class=hint>${esc(f.hint)}</span>" else ""
                "<label class=chk data-t=\"${esc(f.types.joinToString(" "))}\">" +
                    "<input type=hidden name=\"${esc(f.key)}\" value=\"0\">" +
                    "<span class=chk-row><input type=checkbox name=\"${esc(f.key)}\" value=\"1\"${if (f.checked) " checked" else ""}>" +
                    "<span class=chk-title>${esc(f.label)}</span></span>$hintHtml</label>"
            } else {
                "<label data-t=\"${esc(f.types.joinToString(" "))}\">${esc(f.label)}<input name=\"${esc(f.key)}\" value=\"${esc(if (f.secret) "" else f.value)}\"" +
                    "${if (f.secret && !f.key.endsWith("url")) " type=password" else ""} autocapitalize=off autocorrect=off spellcheck=false></label>"
            }
        }
        // Shows only the fields of the picked type.
        val js = "<script>var t=document.getElementById('t');function s(){var v=t?t.value:'${esc(type)}';" +
            "document.querySelectorAll('label').forEach(function(l){var d=l.dataset.t;l.style.display=!d||d.split(' ').indexOf(v)>=0?'':'none'})}" +
            "if(t)t.onchange=s;s()</script>"
        return shell("<form method=post>$picker$rows<button>${esc(sendLabel)}</button></form>$js")
    }

    // Celestial Glass's own colours on the phone. shortcut: the system font, not Inter (the phone may have no internet); serve inter.ttf if it matters.
    private fun shell(content: String) = "<!doctype html><meta charset=utf-8><meta name=viewport content=\"width=device-width,initial-scale=1\">" +
        "<title>${esc(title)}</title><style>*{box-sizing:border-box}html{min-height:100%;background:linear-gradient(160deg,#0A1753,#1A39A6 60%,#3459CA) fixed}" +
        "body{font:16px/1.4 system-ui,-apple-system,'Segoe UI',Roboto,sans-serif;margin:0;padding:24px 16px;color:#fff}" +
        "main{max-width:480px;margin:auto;padding:20px;border-radius:24px;background:rgba(255,255,255,.08);border:1px solid rgba(255,255,255,.18);" +
        "box-shadow:0 12px 40px rgba(3,9,40,.45);-webkit-backdrop-filter:blur(18px);backdrop-filter:blur(18px)}" +
        "h1{font-size:22px;font-weight:600;margin:0 0 4px}label{display:block;margin:14px 0;font-size:14px;color:rgba(255,255,255,.62)}" +
        "input:not([type=checkbox]),select{display:block;width:100%;margin-top:6px;padding:12px 14px;font:inherit;color:#fff;border-radius:12px;" +
        "border:2px solid transparent;background:rgba(255,255,255,.08);outline:0;-webkit-appearance:none;appearance:none}" +
        "input:not([type=checkbox]):focus,select:focus{border-color:#EEF3FF}select option{color:#0A1753}" +
        "label.chk{margin:18px 0 4px;padding:12px 14px;border-radius:12px;background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.14);color:#fff;cursor:pointer}" +
        ".chk-row{display:flex;align-items:center;gap:12px}.chk-title{font-size:15px;font-weight:600;color:#fff}" +
        "input[type=checkbox]{width:22px;height:22px;margin:0;flex:0 0 22px;accent-color:#EEF3FF;cursor:pointer}" +
        ".hint{display:block;margin:8px 0 0 34px;font-size:13px;line-height:1.4;color:rgba(255,255,255,.78)}" +
        // appearance:none drops the picker's arrow: drawn back so it still looks like a choice.
        "select{padding-right:40px;background:rgba(255,255,255,.08) url(\"data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='12' height='8'%3E%3Cpath d='M1 1l5 5 5-5' fill='none' stroke='white' stroke-width='2'/%3E%3C/svg%3E\") no-repeat right 16px center}" +
        "button{width:100%;margin-top:20px;padding:13px;font:inherit;font-size:17px;font-weight:600;border:0;border-radius:16px;background:#EEF3FF;color:#0A1753}" +
        "button:active{background:#fff}p{color:rgba(255,255,255,.8)}</style><main><h1>${esc(title)}</h1>$content</main>"

    private companion object { const val MAX_BODY = 16 * 1024; const val PORT = 8080 }
}

/** "GET" or "POST" for exactly `/<path>` (a trailing slash is fine; no query string), else null. */
fun phoneRequest(requestLine: String, path: String): String? {
    val p = requestLine.trimEnd().split(' ')
    if (p.size != 3 || !p[2].startsWith("HTTP/1.") || p[0] !in setOf("GET", "POST")) return null
    return p[0].takeIf { p[1].trimEnd('/').equals("/$path", ignoreCase = true) }
}

/** An application/x-www-form-urlencoded body; later duplicates win. */
fun parseForm(body: String): Map<String, String> = body.split('&').filter { '=' in it }.associate {
    val (k, v) = it.split('=', limit = 2)
    URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
}

private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
