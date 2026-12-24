package com.matflixtv.app.recording

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.share.PipeShare
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * Settings › Recording › Network share › Browse: the server's shares, then a share's folders, so nobody has to remember
 * their names. smbj can't list shares, so this asks the server's srvsvc pipe itself: one DCE/RPC bind and one
 * NetrShareEnum (level 1), the same call Windows and Samba answer for "net view".
 */

private const val SRVSVC_UUID = "4b324fc8-1670-01d3-1278-5a47bf6ee188"
private const val NDR_UUID = "8a885d04-1ceb-11c9-9fe8-08002b104860"
private const val FRAG = 4280

private fun buf(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

/** A UUID as DCE/RPC sends it: the first three fields little-endian, the last eight bytes as written. */
private fun ByteBuffer.uuid(s: String) {
    val h = s.replace("-", "")
    putInt(h.substring(0, 8).toLong(16).toInt()); putShort(h.substring(8, 12).toInt(16).toShort()); putShort(h.substring(12, 16).toInt(16).toShort())
    for (i in 16 until 32 step 2) put(h.substring(i, i + 2).toInt(16).toByte())
}

private fun ByteBuffer.header(type: Int, length: Int, callId: Int) {
    put(5); put(0); put(type.toByte()); put(3) // version 5.0, first and last fragment
    putInt(0x10) // little-endian, ASCII, IEEE
    putShort(length.toShort()); putShort(0); putInt(callId)
}

/** Bind to srvsvc 3.0 with NDR. */
internal fun srvsvcBind(): ByteArray = buf(72).apply {
    header(11, 72, 1)
    putShort(FRAG.toShort()); putShort(FRAG.toShort()); putInt(0)
    put(1); put(0); putShort(0) // one context
    putShort(0); put(1); put(0)
    uuid(SRVSVC_UUID); putShort(3); putShort(0)
    uuid(NDR_UUID); putInt(2)
}.array()

/** NetrShareEnum (opnum 15), level 1, no server name, everything in one answer. */
internal fun shareEnumRequest(): ByteArray {
    val stub = buf(36).apply {
        putInt(0) // ServerName: null
        putInt(1); putInt(1) // InfoStruct: level 1, union arm 1
        putInt(0x20000); putInt(0); putInt(0) // the level-1 container: none read yet, no buffer
        putInt(-1) // PreferedMaximumLength: all
        putInt(0x20004); putInt(0) // ResumeHandle: 0
    }.array()
    return buf(24 + stub.size).apply {
        header(0, 24 + stub.size, 2)
        putInt(stub.size); putShort(0); putShort(15)
        put(stub)
    }.array()
}

/** The stub data of a run of response fragments (header 24 bytes each); a fault or anything else is an error. */
internal fun responseStub(pdus: List<ByteArray>): ByteArray = pdus.fold(ByteArray(0)) { acc, p ->
    val b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
    when (val type = p[2].toInt()) {
        2 -> acc + p.copyOfRange(24, b.getShort(8).toInt() and 0xFFFF)
        3 -> throw IOException("The server refused to list its shares (fault 0x%08x)".format(b.getInt(24)))
        else -> throw IOException("Unexpected answer listing shares (type $type)")
    }
}

/** Folder shares from a NetrShareEnum level-1 answer: printers, IPC$ and hidden ($) shares left out. */
internal fun parseShares(stub: ByteArray): List<String> {
    val b = ByteBuffer.wrap(stub).order(ByteOrder.LITTLE_ENDIAN)
    fun align() { while (b.position() % 4 != 0) b.get() }
    fun string(): String {
        align(); b.getInt(); b.getInt(); val n = b.getInt() // max count, offset, actual count (in UTF-16 units, with the null)
        val chars = CharArray(n) { b.getShort().toInt().toChar() }
        align()
        return String(chars).trimEnd('\u0000')
    }
    b.getInt(); b.getInt() // level, union arm
    if (b.getInt() == 0) return emptyList() // no container
    val count = b.getInt()
    if (b.getInt() == 0 || count == 0) return emptyList() // no entries
    b.getInt() // array size
    val entries = List(count) { Triple(b.getInt(), b.getInt(), b.getInt()) } // name pointer, type, remark pointer
    val names = entries.map { (name, type, remark) ->
        val n = if (name != 0) string() else ""
        if (remark != 0) string()
        n to type
    }
    // Type: 0 = disk share; the top bit marks special shares (C$, ADMIN$).
    return names.filter { (n, type) -> (type and 0xFFFF) == 0 && type >= 0 && n.isNotEmpty() && !n.endsWith("$") }.map { it.first }.sortedBy { it.lowercase() }
}

/** The server's folder shares, logging in as [s] says. Blocking: call off the main thread. */
fun listShares(s: SmbSettings): List<String> = smbSession(s, s.server) { session ->
    val ipc = session.connectShare("IPC$") as? PipeShare ?: throw IOException("No IPC$ on ${s.server}")
    ipc.use {
        ipc.open("srvsvc", SMB2ImpersonationLevel.Impersonation, setOf(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null).use { pipe ->
            fun call(req: ByteArray): List<ByteArray> {
                val out = mutableListOf(pipe.transact(req))
                // An answer larger than one fragment comes in more reads.
                while (out.last().size > 3 && out.last()[3].toInt() and 2 == 0) {
                    val more = ByteArray(FRAG); val n = pipe.read(more)
                    if (n <= 0) break
                    out += more.copyOf(n)
                }
                return out
            }
            val ack = pipe.transact(srvsvcBind())
            if (ack.size < 3 || ack[2].toInt() != 12) throw IOException("The server has no share list service")
            parseShares(responseStub(call(shareEnumRequest())))
        }
    }
}

/** The folders directly in [folder] ("" = the share's top) of [share], hidden ones left out. */
fun listFolders(s: SmbSettings, share: String, folder: String): List<String> = connectShare(s, shareName = share).use { c ->
    c.share.list(folder.trim('/', '\\').replace('/', '\\')).filter {
        val a = it.fileAttributes
        (a and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L && (a and FileAttributes.FILE_ATTRIBUTE_HIDDEN.value) == 0L &&
            it.fileName != "." && it.fileName != ".."
    }.map { it.fileName }.sortedBy { it.lowercase() }
}
