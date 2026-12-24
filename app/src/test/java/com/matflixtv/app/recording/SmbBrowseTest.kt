package com.matflixtv.app.recording

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SmbBrowseTest {
    private class Ndr {
        val out = ByteArrayOutputStream()
        fun int(v: Int) = apply { out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()) }
        fun str(s: String) = apply {
            val n = s.length + 1
            int(n); int(0); int(n)
            (s + "\u0000").forEach { c -> out.write(c.code and 0xFF); out.write(c.code shr 8) }
            while (out.size() % 4 != 0) out.write(0)
        }
    }

    /** A NetrShareEnum level-1 answer for [shares] (name, type, remark). */
    private fun answer(shares: List<Triple<String, Int, String?>>): ByteArray {
        val n = Ndr().int(1).int(1).int(0x20000).int(shares.size).int(0x20004).int(shares.size)
        shares.forEachIndexed { i, (_, type, remark) -> n.int(0x30000 + i).int(type).int(if (remark != null) 0x40000 + i else 0) }
        shares.forEach { (name, _, remark) -> n.str(name); if (remark != null) n.str(remark) }
        n.int(shares.size).int(0x20008).int(0).int(0) // total, resume handle, WERROR
        return n.out.toByteArray()
    }

    @Test fun folderSharesOnlySorted() {
        val stub = answer(listOf(Triple("Recordings", 0, "TV"), Triple("IPC$", 3, "IPC Service"), Triple("ADMIN$", 0x80000000.toInt(), null),
            Triple("public", 0, null), Triple("Printer", 1, null), Triple("Media", 0, "Films and music")))
        assertEquals(listOf("Media", "public", "Recordings"), parseShares(stub))
    }

    @Test fun noSharesIsEmpty() = assertEquals(emptyList<String>(), parseShares(answer(emptyList())))

    @Test fun stubsOfFragmentsAreJoinedAndFaultsThrow() {
        fun pdu(type: Int, stub: ByteArray) = ByteBuffer.allocate(24 + stub.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(5); put(0); put(type.toByte()); put(3); putInt(0x10); putShort((24 + stub.size).toShort()); putShort(0); putInt(2)
            putInt(stub.size); putShort(0); putShort(0); put(stub)
        }.array()
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), responseStub(listOf(pdu(2, byteArrayOf(1, 2)), pdu(2, byteArrayOf(3, 4)))))
        assertThrows(IOException::class.java) { responseStub(listOf(pdu(3, byteArrayOf(5, 0, 0, 0x1c)))) }
    }

    @Test fun requestsHaveTheirLengths() {
        val bind = srvsvcBind(); val req = shareEnumRequest()
        assertEquals(72, bind.size); assertEquals(11, bind[2].toInt()); assertEquals(72, bind[8].toInt())
        assertEquals(60, req.size); assertEquals(60, req[8].toInt()); assertEquals(15, req[22].toInt()) // opnum 15
        // The srvsvc UUID's first field, little-endian: c8 4f 32 4b.
        assertArrayEquals(byteArrayOf(0xc8.toByte(), 0x4f, 0x32, 0x4b), bind.copyOfRange(32, 36))
    }
}
