package dev.aterminal.core

/**
 * DottedCircle — U+25CC ◌ คือ display-aid ของ IME ห้ามถึง PTY (hw-backlog/15, non-WT extension)
 *
 * เมื่อ text ที่ IME จะCompose ขึ้นต้นด้วย combining mark (ไทย: ำ U+0E33, วรรณยุกต์, พินทุ...)
 * IME จำนวนมาก — Gboard รวมอยู่ด้วย — สอด U+25CC เข้ามา *ในเนื้อ text* ที่ส่งเข้า
 * InputConnection (setComposingText/commitText ฝั่ง native; DOM string ฝั่ง Chromium/webview)
 * เพื่อให้ markเดี่ยว ๆ มีที่ยืนบนจอ วัดจริง byte-level Tab S10+ (k6/k7): `e2 97 8c` นำหน้า
 * combining ตัวแรกของทุกบรรทัดที่พิมพ์; control ที่ขึ้นต้นด้วยพยัญชนะ = ไม่มี ◌ — ตัวการคือ IME
 * ไม่ใช่แอป (ทั้ง repo ไม่เคยใส่ 25CC เข้า text เอง)
 *
 * ทำไมต้องห้ามถึง PTY: ◌ มองแทบไม่เห็นบนจอ terminal แต่ shell เห็นเป็นอักขระจริง —
 * `◌ls` = command-not-found แบบหาสาเหตุยาก (Impact ของตั๋ว 15) และ terminal ไม่มี shaping
 * ที่ ◌ มีประโยชน์จริงบน stream
 *
 * นโยบาย (ตัดสินแล้ว, pin โดย DottedCircleTest + wiring guards สอง renderer):
 *  - ตัด ◌ ทุกตัว (ไม่ใช่เฉพาะตำแหน่ง 0) จาก IME text: Gboard สอด ◌ กลางคำได้
 *    (หน้า mark ที่มันเห็นว่ากำพร้า) และ ◌ ที่ user พิมพ์เองจากคีย์บอร์ดอ่อนแยกไม่ออกจาก display-aid
 *    ใน stream เดียวกัน — ความเสียหายของนำหน้าแบบเงียบ ชนะเคส intentional ที่เกิดได้ยาก
 *  - clipboards/paste ไม่โดน: ◌ จากคลิปบอร์ดคือข้อมูลที่ user เลือกเอง ต้องไปต่อ byte-for-byte
 *    (native: pasteNow เขียน PTY ตรงไม่ผ่าน IC; webview: src=paste ไม่ผ่าน strip — ดู call site)
 *  - exception เดียว = native emergency rollback (`preeditEnabled=false`): bodies เป็น snapshot
 *    byte-for-byte ที่ guard lock ไว้ (path เดิมรวม ◌) — ◌ เล็ดได้เฉพาะ escape hatch นี้ (gate verdict 12-01)
 */
object DottedCircle {

    /** U+25CC DOTTED CIRCLE — เขียนเป็น escape ห้ามพิมพ์ glyph ดิบลงซอร์ส (gate 5 + gotcha อักษรผิดตัว) */
    const val CODE_POINT = 0x25CC
    private val MARK = CODE_POINT.toChar() // const ไม่ได้ (toChar ไม่ใช่ compile-time) — ไม่มี glyph ดิบในซอร์ส

    /** ลบ ◌ ทุกตัว — ข้อความที่ไม่มี ◌ คืน instance เดิม (fast path = identity, ไม่ต้อง compare ใหม่ทุก key) */
    fun strip(s: String): String {
        if (s.indexOf(MARK) < 0) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != MARK) out.append(c)
            i++
        }
        return out.toString()
    }

    /** มี ◌ ไหม (สำหรับ caller ที่อยาก log/count แยก — count = จำนวน occurrence) */
    fun contains(s: CharSequence?): Boolean = s != null && indexOfMark(s) >= 0

    fun count(s: CharSequence?): Int {
        if (s == null) return 0
        var n = 0
        for (i in 0 until s.length) if (s[i] == MARK) n++
        return n
    }

    private fun indexOfMark(s: CharSequence): Int {
        for (i in 0 until s.length) if (s[i] == MARK) return i
        return -1
    }
}
