package dev.aterminal.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hw-backlog/15 — policy กลาง: ◌ (U+25CC) = display-aid ของ IME, ตัดจาก IME text ทุกตำแหน่ง,
 * อย่างอื่นต้องไปต่อ byte-for-byte (รวม surrogate, control bytes, combining marks ตัวจริง)
 *
 * ทุก literal สร้างจาก code point (ห้าม reconstruct ภาษาไทยจากตา — CODING_STANDARDS §ไทย-text;
 * ตาราง cp อ้างอิง k6/k7: 0E33 0E1E 0E30 0E40 0E49)
 */
class DottedCircleTest {

    // helper: สร้าง String จาก code points (Kotlin String(Int) ไม่ใช่ code point — appendCodePoint ตัวจริง)
    private fun cps(vararg codePoints: Int): String {
        val sb = StringBuilder()
        for (c in codePoints) sb.appendCodePoint(c)
        return sb.toString()
    }

    private val circle = 0x25CC
    private val saraAm = 0x0E33   // ำ (k7 byte1)
    private val poPhan = 0x0E1E   // พ (k7 byte2)
    private val saraA = 0x0E30    // ะ (k7 byte3)
    private val saraE = 0x0E40    // เ (k7 byte4)
    private val maiTho = 0x0E49   // ้ (k7 byte5)

    @Test fun `code point constant matches evidence bytes`() {
        assertEquals(0x25CC, DottedCircle.CODE_POINT)
        // k7: e2 97 8c = U+25CC — single BMP char (ไม่ใช่ surrogate pair) = strip แบบ char-wise ครอบคลุม
        assertEquals(1, Character.toChars(circle).size)
        assertEquals(circle, Character.codePointAt(String(Character.toChars(circle)), 0))
    }

    @Test fun `leading circle of the k7 sequence is removed without touching the rest`() {
        val k7 = cps(circle, saraAm, poPhan, saraA, saraE, maiTho) // ◌ำพะเ้ (byte-exact จาก k7)
        val out = DottedCircle.strip(k7)
        assertEquals(cps(saraAm, poPhan, saraA, saraE, maiTho), out)
        assertFalse(DottedCircle.contains(out))
    }

    @Test fun `circles anywhere in the string are removed - leading only would leak mid-word cases`() {
        // Gboard สอด ◌ หน้า mark ที่มันเห็นว่าจะกำพร้าได้ทั้งกลางคำ (นโยบาย ticket 15: ตัดทุกตัว)
        assertEquals(cps(poPhan, saraA), DottedCircle.strip(cps(poPhan, circle, saraA)))
        assertEquals(cps(poPhan, poPhan), DottedCircle.strip(cps(circle, poPhan, circle, poPhan)))
        assertEquals(2, DottedCircle.count(cps(circle, poPhan, circle)))
    }

    @Test fun `everything that is not the circle survives byte for byte`() {
        val keep = "ls -la /tmp\r\n" + cps(saraAm, maiTho) + "\u001B[200~" + "😀"
        assertEquals(keep, DottedCircle.strip(keep)) // control bytes + combining + surrogate emoji
        assertTrue(DottedCircle.contains(null) == false)
        assertEquals(0, DottedCircle.count(null))
    }

    @Test fun `fast path returns the same instance when no circle present`() {
        val s = "plain ascii with no circle at all"
        assertSame(s, DottedCircle.strip(s))
        val marked = cps(circle, poPhan)
        assertNotSame(marked, DottedCircle.strip(marked))
    }
}
