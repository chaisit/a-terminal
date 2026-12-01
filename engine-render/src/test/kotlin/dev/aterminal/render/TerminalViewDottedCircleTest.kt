package dev.aterminal.render

import dev.aterminal.core.DottedCircle
import dev.aterminal.render.input.PreEdit
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hw-backlog/15 — ◌ (U+25CC) ที่ IME แทรกมาเป็น display-aid ต้องไม่มีวันถึง PTY ผ่าน path ปกติ.
 * หลักฐาน byte-level: k6/k7 (Tab S10+, Gboard Thai) = `e2 97 8c` นำหน้า combining mark ตัวแรกของบรรทัดเสมอ;
 * control k5 (ขึ้นต้นด้วยพยัญชนะ) = ไม่มี ◌ → ผู้ส่งคือ IME ไม่ใช่แอป (grep ทั้ง repo: ไม่มี 25CC ในซอร์ส)
 *
 * ตัดสินท่าซ่อม (report + gate r15 round 1): strip **ก่อนเข้า bookkeeping** (rawSentText/lastFinished/delta
 * ต้อง ≡ สิ่งที่ PTY ได้รับ — invariant ticket 12/13; strip ตรง feedText = delta นับ ◌ ที่ PTY ไม่เคยเห็น = DEL เกิน)
 * ส่วน rollback (preeditEnabled=false) เป็น snapshot byte-for-byte ที่ ImeSuggestionGuardTest lock ทั้งก้อน —
 * ◌ จึงเล็ดได้เฉพาะ emergency escape hatch นั้น = by design (gate verdict 12-01)
 *
 * like [[TerminalViewInputConnectionTest]]: ไม่มี Robolectric → decision machine จริง ([dev.aterminal.core.DottedCircle])
 * + wiring ล็อกด้วย source guards (ส่วน replay = mirror 1:1 ของ IC handlers ที่เรียก machine จริง)
 */
class TerminalViewDottedCircleTest {

    private fun tvSrc() = File("src/main/kotlin/dev/aterminal/render/TerminalView.kt").readText()

    private fun commitBody() = tvSrc().substringAfter("override fun commitText(").substringBefore("override fun setComposingText(")
    private fun composeBody() = tvSrc().substringAfter("override fun setComposingText(").substringBefore("override fun finishComposingText(")

    // ---------- wiring guards ----------

    @Test fun `both IME text entries strip before the preedit bookkeeping`() {
        val tv = tvSrc()
        assertTrue("ต้อง import ตัว policy กลาง (ห้าม copy logic ลง view)", tv.contains("import dev.aterminal.core.DottedCircle"))
        val commit = commitBody()
        val compose = composeBody()
        // pin ทั้ง statement เป็น substring เดียว (CODING_STANDARDS §source-guard)
        assertTrue("commitText ต้อง strip (val t = DottedCircle.strip(text.toString()))",
            commit.contains("val t = DottedCircle.strip(text.toString())"))
        assertTrue("setComposingText ต้อง strip เช่นกัน (path 2 ของ ◌ = composing→finish/preempt feed)",
            compose.contains("val t = DottedCircle.strip(text.toString())"))
        // strip ต้องมาก่อน bookkeeping ทุกทาง — ไม่งั้น delta/rawSentText นับ ◌ ที่ PTY ไม่เห็น
        val bookkeeping = commit.indexOf("val composingWasOpen = preEdit.active")
        val stripAt = commit.indexOf("DottedCircle.strip(text.toString())")
        assertTrue("commitText: strip ต้องก่อน bookkeeping (correctionCommit/stripWrittenPrefix/commit)", stripAt in 0 until bookkeeping)
        val preemptAt = compose.indexOf("if (preeditEnabled && preemptComposition())")
        assertTrue("setComposingText: strip ต้องก่อน preempt (preempt feed ทีละ code point จาก t)",
            compose.indexOf("DottedCircle.strip(text.toString())") in 0 until preemptAt)
    }

    @Test fun `preedit bookkeeping chains read the stripped value only`() {
        val commit = commitBody()
        for (pin in listOf(
            "preEdit.correctionCommit(t)",
            "val rest = stripWrittenPrefix(t)",
            "val fed = preEdit.commit(rest)",
        )) assertTrue("commitText bookkeeping ต้องใช้ t (stripped) เท่านั้น: $pin", commit.contains(pin))
        val compose = composeBody()
        for (pin in listOf(
            "preEdit.correctionCompose(t)",
            "rawSentText = t",
            "preEdit.setComposing(t)",
        )) assertTrue("setComposingText bookkeeping ต้องใช้ t เท่านั้น: $pin", compose.contains(pin))
    }

    @Test fun `rollback bodies stay raw snapshots - circle leak there is by design`() {
        // ImeSuggestionGuardTest (repo rule) lock rollback เป็น snapshot byte-for-byte —
        // ห้าม "ซ่อม" ด้วย strip ในก้อนนั้น; echo pin ไว้กัน future edit มาแก้ผิดทิศ
        val commit = commitBody()
        assertTrue("rollback commitText snapshot 1/2 (BURST ดิบ)",
            commit.contains("if (imeStrict) onImeAutocomplete?.invoke(ImeAutocomplete.Kind.BURST, text.toString())"))
        assertTrue("rollback commitText snapshot 2/2 (feed ดิบ + return)",
            commit.contains("feedText(text.toString()); return true"))
        assertTrue("rollback setComposingText snapshot (feed ทั้งก้อน ดิบ)",
            composeBody().contains("if (!preeditEnabled) { if (text.isNotEmpty()) feedText(text.toString()); return true }"))
    }

    @Test fun `traces keep counting raw input and the strip itself is logged with counts only`() {
        // privacy invariant เดิม (hw-backlog/10): trace = label+len ห้ามเนื้อหา text — raw line ต้องไม่เลื่อน
        assertTrue("ic commitText ต้อง trace ด้วย len ของ input ดิบก่อน strip (audit 6→5 ต้องอธิบายได้ด้วยบรรทัด circle)",
            commitBody().contains("imeTrace(\"ic commitText len=${'$'}{traceLen(text)}\")"))
        assertTrue("ic setComposingText ต้อง trace ด้วย len ดิบเช่นกัน",
            composeBody().contains("imeTrace(\"ic setComposingText len=${'$'}{traceLen(text)}\")"))
        // เมื่อ ◌ ถูกตัดจริงต้องมีบรรทัดใน IME log (หลักฐาน "IME ส่ง ◌ มา" = สิ่งที่ ticket 15 อยากได้รอบหน้า) — len เท่านั้น
        val line = "if (t.length != text.length) imeTrace(\"dotted-circle n=${'$'}{text.length - t.length}\")"
        assertTrue("commitText ต้อง log เมื่อ strip ทำงาน (n = จำนวน code unit ที่ตัด, ห้ามมีเนื้อหา)", commitBody().contains(line))
        assertTrue("setComposingText ต้อง log เมื่อ strip ทำงาน", composeBody().contains(line))
    }

    @Test fun `the strip lives only at IC entries - feed funnel and raw flush stay untouched`() {
        val tv = tvSrc()
        // positive lock: มี strip แค่ 2 จุด (commitText + setComposingText) — feedText/feedBytes/flushPreeditRaw/
        // mouse ต้องไม่โดน (paste ไม่ผ่าน view เลย — pasteNow เขียน controller ตรง; guard กัน future edit ผิดที่)
        assertEquals("DottedCircle.strip ต้องมีเฉพาะ 2 ปากทาง IC", 2, tv.split("DottedCircle.strip(").size - 1)
        // statement เดิมของ funnel ต้องอยู่ (การแทรกต้องเป็นการเพิ่ม ไม่ใช่แทนที่ — CODING_STANDARDS)
        assertTrue("feedText funnel ห้ามถูกแตะ (preFeedTransform ต้องยังอยู่หน้า transform เดิม)",
            tv.contains("fun feedText(s: String) { feedBytes(preFeedTransform(s).toByteArray(Charsets.UTF_8)) }"))
    }

    // ---------- replay (mirror ≡ TerminalViewInputConnectionTest: handlers 1:1 + machine จริง) ----------

    /** 1:1 กับ IC handlers ของ view (preedit mode) รวม strip ปากทาง — guards ข้างบนล็อกว่า view ไม่เลื่อนจากที่นี่ */
    private class Replay {
        val preEdit = PreEdit()
        val pty = ByteArrayOutputStream()
        var rawSentText = ""

        private fun feedBytes(b: ByteArray, dance: Boolean) {
            if (!dance) preEdit.closeCorrection()
            pty.write(b)
        }
        private fun feedText(s: String, dance: Boolean = false) { feedBytes(s.toByteArray(Charsets.UTF_8), dance) }
        private fun dels(n: Int) { feedBytes(ByteArray(n) { 0x7f.toByte() }, dance = true) }

        fun commitText(raw: String) {
            val t = DottedCircle.strip(raw)
            val composingWasOpen = preEdit.active
            if (!composingWasOpen) {
                val delta = preEdit.correctionCommit(t)
                if (delta != null) {
                    rawSentText = ""
                    dels(delta.del)
                    if (delta.rest.isNotEmpty()) feedText(delta.rest, dance = true)
                    return
                }
            }
            val rest = stripWrittenPrefix(t)
            rawSentText = ""
            val fed = preEdit.commit(rest)
            if (fed != null) feedText(fed)
        }

        fun setComposingText(raw: String) {
            val t = DottedCircle.strip(raw)
            val delta = preEdit.correctionCompose(t)
            if (delta != null) {
                rawSentText = t
                dels(delta.del)
                if (delta.rest.isNotEmpty()) feedText(delta.rest, dance = true)
                return
            }
            if (rawSentText.isNotEmpty() && t.startsWith(rawSentText)) preEdit.setComposing(t.substring(rawSentText.length))
            else { rawSentText = ""; preEdit.setComposing(t) }
        }

        fun finishComposingText() {
            val fed = preEdit.finish()
            if (fed == null && preEdit.correctionOpen) preEdit.closeCorrection()
            if (fed != null) feedText(fed, dance = true)
            rawSentText = ""
        }

        private fun stripWrittenPrefix(t: String): String {
            if (rawSentText.isEmpty() || !t.startsWith(rawSentText)) { rawSentText = ""; return t }
            return t.substring(rawSentText.length)
        }

        /** สิ่งที่ shell (zsh) เห็นจริง — 0x7f = line-editor erase (code-point-safe) */
        fun visible(): String {
            val out = StringBuilder()
            val text = String(pty.toByteArray(), Charsets.UTF_8)
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                if (cp == 0x7F) { if (out.isNotEmpty()) out.deleteCharAt(out.length - 1) } else out.appendCodePoint(cp)
                i += Character.charCount(cp)
            }
            return out.toString()
        }
    }

    private fun cps(vararg codePoints: Int): String {
        val sb = StringBuilder()
        for (c in codePoints) sb.appendCodePoint(c)
        return sb.toString()
    }

    private val circle = 0x25CC
    private val k7Ime = cps(circle, 0x0E33, 0x0E1E, 0x0E30, 0x0E40, 0x0E49) // ◌ำพะเ้ ตรงตาม k7 (space+LF มาจาก keyevent — นอกขอบ IC mirror)
    private val k7Pty = cps(0x0E33, 0x0E1E, 0x0E30, 0x0E40, 0x0E49) // ำพะเ้ = สิ่งที่ต้องถึง PTY

    @Test fun `k7 replay via commit - PTY gets the word without the circle`() {
        val r = Replay()
        r.setComposingText(cps(circle, 0x0E33)) // ◌ำ
        r.setComposingText(cps(circle, 0x0E33, 0x0E1E)) // ◌ำพ
        r.setComposingText(cps(circle, 0x0E33, 0x0E1E, 0x0E30)) // ◌ำพะ
        r.setComposingText(cps(circle, 0x0E33, 0x0E1E, 0x0E30, 0x0E40)) // ◌ำพะเ
        r.setComposingText(k7Ime) // ◌ำพะเ้
        r.commitText(k7Ime) // Gboard commit ทั้งคำ
        assertArrayEquals("PTY ต้อง == UTF-8 ของ ำพะเ้ (ไม่มี e2 97 8c นำ)",
            k7Pty.toByteArray(Charsets.UTF_8), r.pty.toByteArray())
    }

    @Test fun `k7 replay via finish flush - PTY gets the word without the circle`() {
        val r = Replay()
        r.setComposingText(cps(circle, 0x0E33))
        r.setComposingText(cps(circle, 0x0E33, 0x0E1E, 0x0E30))
        r.setComposingText(k7Ime)
        r.finishComposingText() // path finish (no commitText) — preedit flush เดียวกันต้อง strip
        assertArrayEquals(k7Pty.toByteArray(Charsets.UTF_8), r.pty.toByteArray())
    }

    @Test fun `k5 control - consonant start passes through byte-for-byte`() {
        val r = Replay()
        r.setComposingText(cps(0x0E01)) // ด
        r.setComposingText(cps(0x0E01, 0x0E32)) // ดา
        r.commitText(cps(0x0E01, 0x0E32))
        assertArrayEquals("control (k5: ไม่มี ◌ จาก IME) = พฤติกรรมเดิมเป๊ะ",
            cps(0x0E01, 0x0E32).toByteArray(Charsets.UTF_8), r.pty.toByteArray())
    }

    @Test fun `correction dance stays aligned when IME drops the circle between updates`() {
        // เคสที่ strip ตรง feedText จะพัง: bookkeeping เห็น ◌ ที่ PTY ไม่เคยเห็น = DEL เกิน
        val r = Replay()
        r.setComposingText(cps(circle, 0x0E33, 0x0E1E, 0x0E30)) // ◌ำพะ
        r.finishComposingText() // PTY = ำพะ, window = ำพะ (stripped แล้ว)
        r.setComposingText(cps(0x0E33)) // Gboard แก้เป็น ำ — คราวนี้ไม่ส่ง ◌ มา (ไม่ consistent)
        assertArrayEquals("delta ต้องนับ ≡ สิ่งที่ PTY ได้รับ: DEL 2 ตัวพอดี (ถ้านับ ◌ ค้าง = DEL เกิน 1)",
            cps(0x0E33, 0x0E1E, 0x0E30, 0x7F, 0x7F).toByteArray(Charsets.UTF_8), r.pty.toByteArray())
        assertEquals("ำ", r.visible())
    }

    @Test fun `intentional circle mid-word on the IME path is stripped too - policy pin`() {
        // นโยบาย ticket 15 (เต็มใน DottedCircle kdoc): IME text ทุกตำแหน่ง = strip
        // (◌ ที่ user พิมพ์เองจากคีย์บอร์ดอ่อนแยกไม่ออกจาก display-aid ใน stream เดียวกัน)
        val r = Replay()
        r.commitText(cps(0x0E01, circle, 0x0E33)) // ก◌ำ
        assertArrayEquals(cps(0x0E01, 0x0E33).toByteArray(Charsets.UTF_8), r.pty.toByteArray())
    }

    @Test fun `composition of nothing but the circle feeds nothing`() {
        val r = Replay()
        r.setComposingText(cps(circle))
        r.finishComposingText()
        assertEquals("preedit ที่ strip แล้วว่าง = ไม่มี bytes เข้า PTY (active=false)", 0, r.pty.size())
    }
}
