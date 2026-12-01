package dev.aterminal.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hw-backlog/15 — ◌ (U+25CC) ฝั่ง webview: Chromium เป็นเจ้าของ InputConnection เอง (ImeGateWebView
 * ทิ้ง IC ให้ super) เราจึง *ไม่เห็น* commitText/setComposingText ในโค้ดเรา — choke point ที่มองเห็นได้
 * ของ IME text คือ JS→Kotlin bridge (`Droid.onInput`/`Droid.onFlush` = ทุก byte ที่ xterm textarea
 * ปล่อยออก, ก่อน controller.write) จึง strip ตรงนั้น โดย policy เดียวกับ native ([dev.aterminal.core.DottedCircle])
 *
 * src-gate ≡ นโยบาย: ◌ ที่มากับ clipboard (src=paste, Aterm.paste ติดป้ายแล้ว) = ข้อความที่ user เลือกเอง
 * ต้องไปต่อ byte-for-byte — native twin ของกฎนี้คือ pasteNow ที่เขียน controller ตรงไม่ผ่าน IC (guard ตรวจทั้งสอง)
 *
 * รูปที่ canonical (gate r15 round 1): signature `onInput(text, source)` ห้าม rename (ImeSuggestionGuardTest
 * 5 pins ถือ signature เป็น anchor) — ค่าที่ strip แล้วเป็น local `ime` ที่เข้า transform chain เท่านั้น
 * ส่วน block audit (BURST/skip log) ใช้ `text` ดิบ = ◌ เป็นหลักฐาน IME misbehavior (และ ImeSuggestion
 * guard pin `plausibleImeText(text)` ไว้)
 */
class DottedCircleBridgeTest {

    private fun src() = File("src/main/kotlin/dev/aterminal/app/MainActivity.kt").readText()

    @Test fun `webview ime text is stripped at the bridge under the shared policy`() {
        val s = src()
        assertTrue("ต้อง import policy กลางตัวเดียวกับ native (ห้ามนิยาม ◌ ซ้ำใน :app)",
            s.contains("import dev.aterminal.core.DottedCircle"))
        val body = funBody(s, "fun onInput(text: String, source: String?)")
        // pin ทั้งก้อนเงื่อนไขเป็น substring เดียว (CODING_STANDARDS §source-guard): gate ต้องเป็น src ไม่ใช่ type อื่น
        assertTrue("strip เฉพาะ src=ime — paste/bar ต้องไม่โดน (กลืน ◌ จากคลิปบอร์ด = data loss)",
            body.contains("val ime = if (src == ImeAutocomplete.SRC_IME) DottedCircle.strip(text) else text"))
        // ลำดับ: src ต้องถูก pin (known-label) ก่อนตัดสินใจ — ไม่ใช่กับ raw source ที่ JS พิมพ์เอง
        assertTrue("src ต้อง resolve ก่อน strip (ป้ายแปลกหน้า = other = ไม่ strip, fail-soft ทิศเดียวตามกติกาเดิม)",
            body.indexOf("val src = (source ?: ImeAutocomplete.SRC_IME)") in 0 until
                body.indexOf("DottedCircle.strip(text)"))
        // path เข้า PTY ต้องใช้ค่าที่ strip แล้ว ส่วน audit block คง raw (guard อื่น pin plausibleImeText(text))
        assertTrue("transform chain ต้องใช้ ime (สิ่งที่ controller.write ห้ามมี ◌)",
            body.contains("val m = mods.transform(ime)") &&
                body.contains("val r = if (src == ImeAutocomplete.SRC_PASTE) { tmuxPrefix.disarm(); m } else tmuxPrefix.transform(m)") &&
                body.indexOf("DottedCircle.strip(text)") < body.indexOf("mods.transform(ime)"))
    }

    @Test fun `modifier flush of the pending preedit is stripped too`() {
        val body = funBody(src(), "fun onFlush(text: String)")
        // onFlush = preedit ค้างตอน modifier กด (AtermMods.setActive) = typed text เสมอ → strip no-gate
        assertTrue("onFlush ต้อง strip (preedit ฝั่ง JS มี ◌ นำแบบเดียวกัน)",
            body.contains("val t = DottedCircle.strip(text)"))
        assertTrue("write ต้องใช้ค่าหลัง strip", body.contains("session().controller.write(tmuxPrefix.transform(t))"))
        assertTrue("strip ต้องมาก่อน write", body.indexOf("DottedCircle.strip(text)") < body.indexOf("controller.write"))
    }

    @Test fun `clipboard paste is never touched by the strip`() {
        val s = src()
        // native paste: เขียน controller ตรง (ไม่ผ่าน IC/bridge) — lock ว่าไม่มีใครไปใส่ strip ในนั้น
        val paste = funBody(s, "private fun pasteNow(fromClipboard: Boolean, text: String? = null)")
        assertFalse("pasteNow ห้ามแตะ DottedCircle (◌ จากคลิปบอร์ด = ข้อมูลของ user)", paste.contains("DottedCircle"))
    }
}
