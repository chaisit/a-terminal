package dev.aterminal.app

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color // value class = เทียบสีได้โดยไม่ boxing
import androidx.compose.ui.graphics.toArgb // task 9: ChromeColors → view background (Int ARGB)
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.compose.ui.platform.ComposeView
import dev.aterminal.backend.ssh.KeyCheck
import dev.aterminal.backend.ssh.SshBackend
import dev.aterminal.backend.termux.TermuxBackend
import dev.aterminal.core.BackendError
import dev.aterminal.core.CloseReason
import dev.aterminal.core.Command
import dev.aterminal.core.CommandCodec
import dev.aterminal.core.DottedCircle
import dev.aterminal.core.ImeAutocomplete
import dev.aterminal.core.ImeSuggestions
import dev.aterminal.core.KeyPresets
import dev.aterminal.core.KeybindingResolver
import dev.aterminal.core.Profile
import dev.aterminal.core.ResolvedTable
import dev.aterminal.core.doubleArg
import dev.aterminal.core.intArg
import dev.aterminal.core.strArg
import dev.aterminal.core.Settings
import dev.aterminal.core.SettingsLoader
import dev.aterminal.core.SettingsSync
import dev.aterminal.core.StartupArgs
import dev.aterminal.core.TerminalBackend
import dev.aterminal.core.OscClipboard
import dev.aterminal.core.Scheme
import dev.aterminal.core.TerminalReports
import dev.aterminal.core.paletteColor
import dev.aterminal.engine.TerminalEngine
import dev.aterminal.render.Palette
import dev.aterminal.render.TerminalView
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * A-Terminal — multi-tab / split-pane SSH terminal (round 5)
 *
 * layout: [Compose top bar v2 — เดียว: pills/title + ∨ picker + ⋮ overflow (round 23)] [per-tab container] [ExtraKeysBar]
 *  - หนึ่ง tab = 1–2 pane, pane = หนึ่ง WebView + หนึ่ง SessionController (terminal.html โหลดเดิมทั้งไฟล์)
 *  - container ต่อ tab = LinearLayout [wrapper0 | divider | wrapper1] — สร้างครั้งเดียวต่อ tab,
 *    split/ปิด pane = สลับ visibility + weight เท่านั้น **ไม่ re-parent WebView เลย** (InputConnection ไม่หลุด)
 *  - memory valve ตัวเดียว = PaneLru (WebView ~60–70MB/ตัว); SessionManager tab-cap 4 เป็น double guard
 *  - focus routing ทั้ง app ผ่าน activePane() = tab active → focused pane (เดิม manager.active() ตัวเดียว)
 *  - limitation เท่าเดิม: session เป็น activity-scoped (rotate/process-death = session หาย)
 */
class MainActivity : ComponentActivity() {
    private var connectionDiagnostics: ConnectionDiagnostics? = null
    private var lastConfig: android.content.res.Configuration? = null

    internal lateinit var secrets: SecretsStore
    internal lateinit var connectUi: ConnectUi
    internal lateinit var settingsUi: SettingsUi
    internal val tmuxBrowserUi by lazy { TmuxBrowserUi(this) } // tmux/06: touch session/window/pane browser
    private var settingsWatcher: SettingsWatcher? = null
    private var lastSettingsHash: String? = null   // กัน watcher reload ไฟล์ที่เพิ่ง persistSettings เอง
    // round 7: ตาราง keybinding ที่ resolve+normalize แล้ว (grammar อยู่ core — D1); JS แค่ lookup
    private var keyTableJson: String = "[]"
    private var keyTable: ResolvedTable = ResolvedTable(emptyList()) // T4: native views ใช้ object เดียวกัน (ไม่ parse ซ้ำ)
    // pane ที่ markMode on อยู่ (JS เป็นเจ้าของ state — Kotlin จำไว้ divert keysbar bytes — D6)
    private val markOn = java.util.Collections.synchronizedSet(mutableSetOf<TerminalSession>())
    private lateinit var root: LinearLayout
    // round 15-HW (Honor V6): "scroll two fingers ≠ พิมพ์" — gesture gate ระดับ window (ดู GestureRoot/observeGesture)
    private lateinit var tapGate: dev.aterminal.render.input.TapGate
    private var gesturePane: TerminalSession? = null
    private var imeUpAtDown = false                     // snapshot ตอน DOWN — non-tap ที่เริ่มจากปิด = ห้ามเด้ง
    private var imeServedPane: TerminalSession? = null // pane ล่าสุดที่ได้ revealIme — จุด release focus ตอน IME ปิด
    // round 15-HW-2 (Honor V6): early-hide — IME ของ Honor ลอบเด้ง *กลาง* gesture (ไม่ใช่แค่หลัง DOWN 5ms)
    private var imeBustedSeen = false                  // edge flag: gesture นี้เห็น busted แล้ว (กัน spam ทุก MOVE)
    private var imeHideGen = 0L                        // generation ของ pending retry — DOWN ใหม่ = invalidate
    // round 15-HW-3: "IME เปิดอยู่" ต้องแยก user สั่ง (revealIme) vs ระบบ/IME ลอบเปิดค้าง —
    // แบบหลังไม่ใช่ของ user ห้าม protect; revealIme=true, IME up→down=false
    private var imeUserRequested = false
    // round 15-HW-4 (Honor V6): long-press = โหมดเลือกข้อความ → hold-timer เก็บ IME แม้ user เปิดเอง;
    // flag = gesture นี้ hold-hide แล้ว → UP/CANCEL ต้อง routed ผ่าน closeImeForSelection (vendor re-show ห้าม reopen)
    private var imeHoldHidden = false
    private var imeLongPressMs = 500L                  // ค่าระบบจริง (ViewConfiguration) — กำหนด hold-timer
    private val debugImeLog by lazy { (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0 }
    private lateinit var termContainer: FrameLayout
    private lateinit var tabBar: ComposeView
    private lateinit var windowStripView: ComposeView // tmux/09: แถว window pills (ใต้ tabBar, เหนือ termContainer)
    // round 21: keys-bar modifier (CTRL/⇧) — ตัวเดียวทั้ง activity, แปลง input ทุกทางของ active pane
    private val mods = KeyModifierState()
    // ticket tmux/05: prefix-pending state (singleton ตาม mods — pending ตัวเดียว ≡ นิ้วจริง)
    private val tmuxPrefix = TmuxPrefixState()
    private val tmuxHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private lateinit var keysBar: ExtraKeysBar
    private lateinit var miniBar: MiniKeysBar
    private lateinit var keyboardWatcher: KeyboardWatcher
    private var imeUp = false
    private var forceFullKeys = false     // "⋯" บน mini bar — บังคับ bar เต็มจน IME ปิด/rotate

    // manager unit = tab (1–2 panes); pane = WebView = หน่วย memory จริง → PaneLru คือวาล์วหลัก
    private val manager = SessionManager<TerminalTab<TerminalSession>>()
    private val lru = PaneLru<TerminalSession>(cap = 5)
    private val tabViews = HashMap<Long, TabViews>()

    // snapshot ที่ Compose top bar read — refreshTabs() เป็นผู้เขียนอย่างเดียว
    private var tabSnap by mutableStateOf(listOf<TabInfo>())
    private var activeTabId by mutableStateOf(0L)
    // task 7 (round 23): status line ของ strip เดิมย้ายเข้า top bar v2 (single row) —
    // pair (text, argb) เขียนผ่าน setStatus เท่านั้น; barSnap = input ของเมนู ∨/⋮ เขียนโดย refreshTabs
    private var statusSnap by mutableStateOf("≡ new tab — tap to connect" to 0xFF9A9A9AL)
    // ค่า boot อ่านจาก default ของ Settings เอง — ห้าม hardcode ค่าที่สอง (เคย stale พร้อมกันสองที่รอบ 17)
    private var barSnap by mutableStateOf(TopBarSnapshot(emptyList(), null, false, "webview", true, Settings().imeSuggestions))
    // tmux/09: snapshot ของ window strip (แถว 2) — เขียนจาก host ของ pane ที่ focus เท่านั้น (stripPane)
    private var windowStripSnap by mutableStateOf<List<dev.aterminal.core.WindowStrip.Window>>(emptyList())
    private var stripPane: TerminalSession? = null // pane ที่ stripปัจจุบัน belong — syncStripFocus เป็นผู้ย้าย

    // round 23 amendment (Update Check, GLOSSARY §Distribution)
    private var appVersion: String = "?" // versionName ดิบ — CrashLog pattern เดียว (packageManager, ไม่ใช่ BuildConfig)
    private var pendingUpdate: List<UpdateCheck.Release>? = null // ผล auto ที่มาตอน background → show ตอน onResume (Q11)
    // tmux/07: notification id ต่อตัว (พื้น 1000 กันชน id ของ FGS=1) — seed ตามเวลา: counter เริ่ม 1001 ใหม่ทุก
    // process restart = alert แรกหลัง process ตายไปทับ (notify ด้วย id เดิม) notification เก่าที่ user ยังไม่แตะ (spec review 11-07)
    private var alertNotifyId = 1_000 + (System.currentTimeMillis() / 1_000 % 90_000).toInt()
    // tmux/07: cold-start tap = เก็บ target ไว้ dial หลัง resume รอบแรก (วัด device 11-07: dial ตอนปลาย onCreate = pane ค้าง "connecting…" ไม่มี socket)
    private var pendingAlertLaunch: Pair<String?, String?>? = null
    private var updateCheckInFlight = false // กัน double-tap ⋮ = สอง dialog
    private var updateCheckManualQueued = false // F2: manual ซ้อนตอน in-flight = ตอบแบบ manual เมื่อผลกลับ

    /** input ของเมนู ∨/⋮ — snapshot เดียวกับ tabSnap (เขียนโดย refreshTabs เท่านั้น) */
    private data class TopBarSnapshot(
        val profiles: List<String>,
        val activeProfile: String?,
        val keepCpuAwake: Boolean,
        val engine: String,
        val updateChecks: Boolean, // round 23 amendment: label สวิตช์ 🌐 ใน ⋮ (F8: ไม่มี default — source of truth เดียว = Settings ผ่าน refreshTabs)
        val imeSuggestions: String, // HW 11-05: ค่า settings ดิบ (label สั้นที่ ImeSuggestions.short — menu ห้ามมี logic)
        val historyAvailable: Boolean = false, // tmux/08b: 🕘 ใน ⋮ โผล่เมื่อ active pane มี historySource (probe-armed)
        // task 9: สี chrome ตาม scheme ของ pane active — คำนวณครั้งเดียวต่อ snapshot (ChromePalette)
        // ค่า default = fallback ตอน boot ก่อน pane แรก (≡ สี hard-code ยุค task 7)
        val chrome: ChromeColors = ChromeColors(),
    )

    // divider drag state (pointer เดียว — field ง่ายกว่า tag)
    private var dragFrac0 = 0.5f
    private var dragAxis0 = 0f

    internal var settings = Settings()
    // ADR 0002 (round 23): Back-as-Escape — callback เดียวทั้ง app, isEnabled mirror settings.backAsEscape
    // (sync ทุก funnel ที่ settings เปลี่ยน — ดู syncBackAsEscape; watcher callback วิ่งบน main = ปลอดภัย)
    private var backCallback: OnBackPressedCallback? = null
    // T4 (round 13): snapshot write debounce — force-stop ไม่เรียก onDestroy เลย, debounce บ่อยคือ gate จริง
    private val restoreWrite = Runnable { flushSnapshotNow() }
    private val restoreHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var imm: InputMethodManager? = null
    @Volatile private var lastCopiedByApp: String? = null   // กัน clipboard listener paste กลับสิ่งที่ copy จาก terminal
    @Volatile private var lastSetClip: String? = null       // fallback เมื่อ system clip โดนล้าง (ดู armClipboard)
    @Volatile private var uiResumed = false                 // ticket 03: gate การอ่าน clipboard ตอบ OSC52 query (privacy: foreground only)
    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var lastClipTimestamp: Long? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this) // ก่อนทุกอย่าง: crash ระหว่าง onCreate ก็ต้องมี report
        ConnectionLog.init(this)
        ConnectionLog.d("activity onCreate pid=${android.os.Process.myPid()} restored=${savedInstanceState != null} task=$taskId")
        connectionDiagnostics = ConnectionDiagnostics(this).also { it.start() }
        SessionKeepAliveService.onDisconnectAll = { disconnectAllSessions() }
        lastConfig = android.content.res.Configuration(resources.configuration)
        super.onCreate(savedInstanceState)
        secrets = SecretsStore(this) {
            // เรียกจาก thread ไหนก็ได้ (lazy) และ TOFU จะถามใหม่เหมือนเชื่อมต่อครั้งแรก
            runOnUiThread { Toast.makeText(this, "Saved passwords, passphrases and host keys could not be read and were reset", Toast.LENGTH_LONG).show() }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { secrets.migrateKeys() }
                .onSuccess { if (it.migrated + it.failed > 0) ConnectionLog.d("key migration migrated=${it.migrated} failed=${it.failed}") }
                .onFailure { ConnectionLog.d("key migration failed ${it.javaClass.name}") }
        }
        SshBackend.setHomeFolder(filesDir) // MINA บน Android ไม่มี user.home — ต้อง set ก่อน client แรก
        connectUi = ConnectUi(this)
        settingsUi = SettingsUi(this)
        appVersion = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
        settings = loadSettings()
        // reload-on-change (round 6): ไฟล์ถูกแก้จากข้างนอก (run-as/import ภายนอก) = reparse, session เดิมไม่ reconnect
        settingsWatcher = SettingsWatcher(File(filesDir, "settings.json")) { text ->
            when (SettingsSync.decide(text, lastSettingsHash)) {
                SettingsSync.Decision.Reload -> {
                    runCatching { SettingsLoader.parse(text) }.onSuccess {
                        settings = it
                        syncBackAsEscape() // ADR 0002: external edit ของ backAsEscape ต้องมีผลทันที
                        refreshTabs()
                        renderActiveStatus()
                        rebuildKeybindings()   // chord table ใหม่ถึงทุก WebView ทันที (gate G5)
                        // T5: view-level flags (preeditEnabled kill switch ฯลฯ) ต้อง reconfigure — refreshTabs ไม่แตะ pane
                        for (id in manager.ids()) manager.get(id)?.let { tab ->
                            for (p in tab.panes) if (p.native) configureNative(p, p.profile?.fontFace)
                        }
                        applyImeSuggestions() // HW 11-05: webview pane ไม่ผ่าน configureNative จึงต้องวนเอง
                        applyKeysPreset() // ADR 0002: keysPreset เปลี่ยน = body ของ bar ถูก lay ใหม่ทันที
                        applyKeysBars()
                        toast("settings reloaded")
                    }
                }
                SettingsSync.Decision.Invalid -> toast("settings.json is invalid, keeping the current settings")
                SettingsSync.Decision.Ignore -> Unit   // self-write
            }
        }
        settingsWatcher?.start()
        // ADR 0002 (round 23): Back-as-Escape — enabled ≡ settings.backAsEscape (syncBackAsEscape keeps it live).
        // Dialog ไม่ต้องเช็ค — consume Back ก่อน activity อยู่แล้ว. ESC ร่อนเข้า path เดียวกับปุ่ม ⎋ (routeKey)
        // จึงข้าม markMode divert ไม่เป็น — ADR 0001 guard: ห้ามเพิ่ม call revealIme ที่ตรงนี้เด็ดขาด
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(settings.backAsEscape) {
            override fun handleOnBackPressed() {
                when (BackPolicy.decide(settings.backAsEscape, imeUp, activePane() != null)) {
                    EscOrSystem.Esc -> routeKey(ExtraKeysBar.ESC)
                    EscOrSystem.System -> { // ปลดตัวเองชั่วคราวให้ dispatcher ลงถึง default (ปิดแอป) แล้วติดกลับ
                        // parked (i): try/finally — callback อื่นที่ throw กลาง stream ห้ามทิ้ง callback นี้ไว้ในสถานะ disabled ถาวร
                        isEnabled = false
                        try {
                            onBackPressedDispatcher.onBackPressed()
                        } finally {
                            isEnabled = true
                        }
                    }
                }
            }
        }.also { backCallback = it })
        rebuildKeybindings()   // สร้างตารางแรก (ยังไม่ WebView = set field อย่างเดียว; onPageFinished จะ push)
        imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        run { // slop/longpress ของระบบ = เกณฑ์ TapGate (≡ viewConfiguration ที่ TouchKernel ฝั่ง native ใช้)
            val vc = android.view.ViewConfiguration.get(this)
            imeLongPressMs = android.view.ViewConfiguration.getLongPressTimeout().toLong() // HW-4: hold-timer ใช้ค่าเดียวกัน
            tapGate = dev.aterminal.render.input.TapGate(
                vc.scaledTouchSlop.toFloat(),
                imeLongPressMs,
            )
        }

        root = GestureRoot(this) { ev -> observeGesture(ev) }.apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0C0C0C.toInt()) // boot fallback ก่อน refreshTabsครั้งแรก (applyChrome ทา scheme ทับ)
        }

        // ComposeView ต้องการ owners บน view tree (เราไม่ใช้ activity-compose setContent ทั้งจอ)
        root.setViewTreeLifecycleOwner(this)
        root.setViewTreeSavedStateRegistryOwner(this)

        // top bar v2 (round 23): แถวเดียว — pills/single-title + ∨ picker + ⋮ overflow (แทน status strip สองแถวเดิม)
        // task 9: ไม่มี bg hard-code — applyChrome (จาก refreshTabs) ทา scheme bg ให้ทั้ง root + แถบนี้
        tabBar = ComposeView(this).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            setContent {
                ATerminalTabBar(
                    tabs = tabSnap,
                    activeId = activeTabId,
                    onSelect = { switchTab(it) },
                    onNewFromProfile = { name -> newTabFromProfileName(name) },
                    onAddProfile = { connectUi.showAddForm() },
                    onOverflow = { runOverflow(it) },
                    chrome = barSnap.chrome,
                    profiles = barSnap.profiles,
                    activeProfileName = barSnap.activeProfile,
                    onProfileEdit = { connectUi.editProfileOf(activePane()?.profile) },
                    onProfileDelete = { connectUi.deleteProfileOf(activePane()?.profile) },
                    onStatusTap = { statusTap() },
                    onStatusLongPress = { statusLongPress() },
                    keepCpuAwake = barSnap.keepCpuAwake,
                    engine = barSnap.engine,
                    updateChecks = barSnap.updateChecks,
                    imeSuggestionsLabel = ImeSuggestions.short(barSnap.imeSuggestions),
                    appVersion = appVersion, // static ต่อ process — ไม่อยู่ใน snapshot ก็ได้ (ไม่ recompose ต้องการ)
                    statusText = statusSnap.first,
                    statusColor = androidx.compose.ui.graphics.Color(statusSnap.second),
                    historyAvailable = barSnap.historyAvailable, // tmux/08b: 🕘 ใน ⋮ (flag เดียวกับ puller ที่ arm แล้ว)
                    onOpenHistory = { openHistoryOverlay() },
                    onClose = { closeTab(it) },
                    onMenu = { showPaneMenu(it) },
                    onBeforeMenu = { closeImeForMenus() }, // task 10: ∨/⋮ ก็เป็น menu — ปิด IME ก่อนเหมือนกัน
                )
            }
        }
        root.addView(tabBar, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))
        // tmux/09: แถว window pills (user ruling 11-08: แถวที่ 2 เฉพาะตอน control session มีข้อมูล — ว่าง = zero height, chrome เดิมเป๊ะ)
        windowStripView = ComposeView(this).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            setContent {
                ATerminalWindowStrip(windowStripSnap, barSnap.chrome) { id -> stripPane?.stripHost?.select(id) }
            }
        }
        root.addView(windowStripView, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))
        // task 7: status strip (TextView + A−/A+/⚡) ถูกลบ — gesture เดิมย้ายเข้า top bar (statusTap/statusLongPress),
        // action ของปุ่ม(strip) → ⋮ overflow (runOverflow)
        // ⚡ paste = ปุ่ม KeyKind.app ใน KeyPresets.default/compact (ตำแหน่ง 4 หลัง ⌃C — fix wave 1 เพิ่ม; task 7
        // เคยอ้างว่า "shipped" ทั้งที่ preset ไม่มีปุ่ม = ไม่มีทางเข้าจริง, final review A1) — จอแคบ fold อาจยุบ ⚡
        // เข้า popup ⋯ (tap เดียว) — routeKey("app:paste") → pasteNow(fromClipboard=true)

        termContainer = FrameLayout(this)
        root.addView(termContainer, LinearLayout.LayoutParams(-1, 0, 1f))

        // round 21: webview side ของ preempt — push ขอบ anyActive() ให้ทุก pane ที่ยังมี webview
        // เพื่อ flush composing region ของ xterm (ตัวอักษร Gboard นั่งรอใน composition, ไม่ใช่ commit)
        // lambda อาจถูกเรียกจาก JAVASCRIPT thread (transform ใน Droid.onInput) = ต้อง runOnUiThread
        mods.onActiveChange = { active ->
            runOnUiThread {
                for (s in tabViews.values.flatMap { it.slots.filterNotNull() }) {
                    val wv = s.webView
                    if (wv != null) wv.evaluateJavascript("window.AtermMods && AtermMods.setActive($active);", null)
                    else if (active) (s.view as? TerminalView)?.flushPreeditRaw() // native: preedit ค้าง = text อดีต → raw (คู่กับ Droid.onFlush)
                }
            }
        }
        keysBar = ExtraKeysBar(this, mods,
            layout = KeyPresets.byName(settings.keysPreset), // ADR 0002: preset จาก Settings (unknown → default)
            onKey = { key -> routeKey(key) },
            onKeyboardToggle = { toggleKeyboard() }) // Manual Reveal (ADR 0001): ⌨ = ทาง reveal เดียว
        root.addView(keysBar)
        tmuxPrefix.onChange = { runOnUiThread { updateTmuxBar() } } // bridge thread ได้ — bar สลับ pending row บน main
        // C12: landscape + IME เปิด → หดเหลือ mini bar (portrait / IME ปิด = layout เดิม 100%)
        miniBar = MiniKeysBar(this,
            onKey = { key -> routeKey(key) },   // seam เดียวกับ bar เต็ม (round 7: markMode divert ใน routeKey)
            onRestore = { forceFullKeys = true; applyKeysBars() },
            onKeyboardToggle = { toggleKeyboard() })
        miniBar.visibility = View.GONE
        root.addView(miniBar)
        keyboardWatcher = KeyboardWatcher(root)
        keyboardWatcher.onImeChanged = { up ->
            // HW-5 instrumentation (debug-only): จังหวะ IME up/down เทียบ timebase เดียวกับ DOWN/UP
            // (uptimeMillis) — ATermIme ชุดเดียวตอบได้ว่า vendor show ก่อน/หลัง preempt เท่าไหร่
            imeLog("IME ${if (up) "UP" else "DOWN"} @${android.os.SystemClock.uptimeMillis()}")
            val wasUp = imeUp
            imeUp = up
            if (!up) {
                forceFullKeys = false                       // "⋯" force มีผลจน IME ปิด
                // ปล่อย focus เฉพาะ transition up→down จริง — watcher (insets path) ยิง false ซ้ำได้ทุกครั้งที่
                // insets ถูก apply; false ระหว่าง revealIme กับช่วง IME จะโผล่ = blur connection ที่เพิ่งให้ = tap พัง
                if (wasUp) {
                    imeUserRequested = false // IME ที่ user สั่ง ปิดแล้ว — การ protect สิ้นสุด (ปล่อยเฉพาะ transition จริง กัน spurious false กลาง reveal)
                    releaseImeHold()         // round 15-HW: ดูคำอธิบายเต็มในฟังก์ชัน
                }
            }
            keysBar.setImeUp(up) // ⌨ pinned = viewer ของสถานะจริง — ห้ามมี state ค้างในปุ่ม (ADR 0001)
            miniBar.setImeUp(up)
            applyKeysBars()
        }
        // round 23 task 6 (ADR 0002 edge-to-edge): bottom inset เป็นของ keysBar — root ไม่กันล่างตอน IME ปิด
        // → bar (โปร่งใส = root bg ที่วาดต่อถึงขอบกายภาพ) ลามใต้ gesture pill, bottom padding ของ bar ยกปุ่มเหนือ pill
        // ต้องคง padding แนวนอน (Gesture Gutter 24dp —กฎใน ExtraKeysBar: ห้าม hard-code start=0 ที่อื่น)
        keyboardWatcher.onInsets = { barsBottom, imeBottom ->
            // barsVisible อ่านจาก visibility ที่ applyKeysBars เขียนเท่านั้น (single writer — ห้ามคำนวณ hidden ใหม่ที่นี่)
            val barsVisible = keysBar.visibility != View.GONE || miniBar.visibility != View.GONE
            val barBottom = BarInsets.barBottom(imeBottom > 0, barsBottom, barsVisible)
            if (keysBar.paddingBottom != barBottom) {
                keysBar.setPadding(keysBar.paddingLeft, keysBar.paddingTop, keysBar.paddingRight, barBottom)
            }
        }
        keyboardWatcher.start()
        setContentView(root)

        // clipboard: gesture-free paste (copy = selection -> Bridge.copyToClipboard)
        // เก็บ reference (M2.2): listener เดิม never removed — leak across activity restart
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            // Android แจ้ง listener ซ้ำเมื่อ text classification ของ clip เดิมเสร็จ (วัดบน API35: status 1→3, timestamp เดียวกัน)
            // ไม่กันตรงนี้ = copy ครั้งเดียว paste 2 ชุด
            val clipTs = clipboard().primaryClipDescription?.timestamp
            if (clipTs != null && clipTs == lastClipTimestamp) return@OnPrimaryClipChangedListener
            lastClipTimestamp = clipTs
            // R6: toggle ใหม่ (settings.autoPasteClipboard, default false ตั้งแต่ 0.2.0: เปิดเองเท่านั้น เพราะ copy จากแอปอื่นในจอแบ่งจะเข้า shell ทันที) — OFF = clip ภายนอกไม่ paste เข้า pane
            if (!settings.autoPasteClipboard) return@OnPrimaryClipChangedListener
            // R6: F-4-class เดียวกัน — clip change landing ตอน activity ไม่ foreground (dialog/lock/screen-off) = paste เข้าจอที่ user ไม่เห็น
            // guard นี้ติดไว้ independent ของ toggle (กัน inject ตอน background)
            if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@OnPrimaryClipChangedListener
            val text = clipboard().primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
            if (text == null || text == lastCopiedByApp) return@OnPrimaryClipChangedListener
            val s = activePane()
            if (s?.controller?.activeBackend != null) pasteNow(fromClipboard = false, text = text)
        }
        clipListener = listener
        clipboard().addPrimaryClipChangedListener(listener)

        // T4 (round 13): snapshot รอด + toggle ON = กู้โครง tab + auto-reconnect (ห้ามเด้ง TOFU จาก path นี้)
        if (!restoreSessionsFromFile()) {
            openTab() // boot: tab ว่างตัวแรก — onPageFinished จะเปิด profile list เอง
        }
        showPendingCrashReport()
        // tmux/07: process ตายก่อน tap (กรณีปกติ — FGS ก็ตายไปก่อนแล้ว) = intent เข้า onCreate ไม่ใช่ onNewIntent —
        // อ่าน getIntent() รอบเดียวตอนท้าย (settings/manager พร้อมแล้ว) แล้วล้าง action กัน recreate ยิงซ้ำ
        val bootIntent = intent
        if (bootIntent?.action == ACTION_TMUX_ALERT) {
            bootIntent.action = null
            pendingAlertLaunch = Pair(
                bootIntent.getStringExtra(EXTRA_ALERT_PROFILE),
                bootIntent.getStringExtra(EXTRA_ALERT_SESSION_ID),
            )
            ConnectionLog.d("alert boot: captured target guid=${pendingAlertLaunch?.first?.take(8)} sid=${pendingAlertLaunch?.second}")
        }
    }

    /** report จากการปิดตัวครั้งก่อน: แสดงครั้งเดียว ให้ user เลือกคัดลอกเอง (ไม่ส่งออกจากเครื่อง) */
    private fun showPendingCrashReport() {
        val report = runCatching { CrashLog.consume(this) }
            .onFailure { Log.w("AtermCrash", "read report failed", it) }.getOrNull() ?: return
        root.postDelayed({ // หลัง boot dialog เพื่อให้อยู่ด้านบน
            android.app.AlertDialog.Builder(this)
                .setTitle("A-Terminal closed unexpectedly last time")
                .setMessage(report)
                .setPositiveButton("Copy") { _, _ -> copyTextToClipboard(report) }
                .setNegativeButton("Close", null)
                .showGuarded(this)
        }, 1500L)
    }

    override fun onActionModeStarted(mode: android.view.ActionMode) {
        // M3: Chromium WebView เปิด selection menu (Translate/Cut/Copy, type=FLOATING) ตอน long-press
        // selection ของเราทำใน JS หมดแล้ว — finish ทิ้งเฉพาะ floating (TYPE_PRIMARY ของ EditText ใน
        // dialog ยังได้ menu ตามปกติ)
        if (mode.type == android.view.ActionMode.TYPE_FLOATING) {
            runCatching { mode.menu.clear() }
            runCatching { mode.finish() }
        }
        super.onActionModeStarted(mode)
    }

    override fun onStart() {
        super.onStart()
        ConnectionLog.d("activity onStart sessions=${connectedPaneCount()}")
        connectionDiagnostics?.onForeground()
        syncKeepAlive() // service ที่เริ่มจาก background ไม่ได้ (เช่น reconnect) เริ่มตรงนี้
    }

    /** tmux/07: tap notification = intent เดียวกับ instance เดิม (singleTask — session ไม่ recreate) */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_TMUX_ALERT) {
            setIntent(intent)
            openAlertTarget(intent.getStringExtra(EXTRA_ALERT_PROFILE), intent.getStringExtra(EXTRA_ALERT_SESSION_ID))
            intent.action = null // onCreate บน recreation ถัดไปห้ามเห็น alert intent ซ้ำ (กัน dial/switch ซ้อน)
        }
    }

    override fun onResume() {
        super.onResume()
        uiResumed = true
        ConnectionLog.d("activity onResume")
        // tmux/07: cold-start tap — dial ถูก deferred มาจาก onCreate (pane/window พร้อมกว่านี้ไม่ได้แล้ว)
        pendingAlertLaunch?.let { (guid, sid) ->
            pendingAlertLaunch = null
            ConnectionLog.d("alert boot: dial guid=${guid?.take(8)} sid=$sid")
            openAlertTarget(guid, sid)
        }
        // Q11: auto notice ที่ผลกลับตอน background = เด้งทันทีที่ foreground (pending ใน memory เท่านั้น —
        // process ตายก่อน show = ไม่ mark dismissed, throttle 24h ผ่านแล้วจะเช็คเจอใหม่ = delay ไม่ใช่ของหาย)
        // F5: อ่าน opt-out ตอน show — toggle Off ระหว่าง fetch = ต้องไม่ฝืนเด้ง
        pendingUpdate?.let { if (settings.updateChecks) showUpdateNotice(it) else pendingUpdate = null }
        // F1 (review): auto check อยู่ onResume ไม่ใช่ onCreate — FGS ฆ่า process ยาก (session อยู่ได้เป็นวัน/สัปดาห์)
        // = onCreate-only จะไม่มีวันเช็ครอบสอง; throttle 1×/วัน (shouldAutoCheck) เป็น scheduler เอง — resume ถี่ไม่ spam
        if (UpdateCheck.shouldAutoCheck(settings.updateChecks, settings.lastUpdateCheckAt, System.currentTimeMillis())) {
            checkUpdates(manual = false)
        }
    }

    override fun onPause() {
        uiResumed = false // ticket 03: ห้ามอ่าน clipboard ตอบ query ตั้งแต่จังหวะนี้ (runOnUiThread ที่ค้างคิวจะเจอ flag นี้)
        ConnectionLog.d("activity onPause finishing=$isFinishing")
        super.onPause()
    }

    override fun onStop() {
        ConnectionLog.d("activity onStop finishing=$isFinishing config=$isChangingConfigurations sessions=${connectedPaneCount()}")
        connectionDiagnostics?.onBackground()
        super.onStop()
    }

    override fun onUserLeaveHint() {
        ConnectionLog.d("activity onUserLeaveHint")
        super.onUserLeaveHint()
    }

    override fun onTrimMemory(level: Int) {
        ConnectionLog.d("activity onTrimMemory level=$level")
        super.onTrimMemory(level)
    }

    private fun connectedPaneCount(): Int = tabViews.values.sumOf { tv ->
        tv.slots.count { it?.controller?.state == SessionController.State.CONNECTED }
    }

    /** menu "Copy connection log": ให้ user ส่งเองเมื่อ session หลุด บนเครื่องที่ไม่มี adb */
    internal fun copyConnectionLog() {
        ConnectionLog.dump { text ->
            runOnUiThread { if (text.isEmpty()) toast("Connection log is empty") else copyTextToClipboard(text) }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) activePane()?.let { focusFollowIme(it) }
    }

    // configChanges ใน Manifest เก็บ rotation ไว้ที่ activity (session ไม่หาย — C11) จึง hookตรงนี้ได้อิสระ
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        ConnectionLog.d("activity onConfigurationChanged diff=0x${Integer.toHexString(lastConfig?.diff(newConfig) ?: 0)}")
        lastConfig = android.content.res.Configuration(newConfig)
        forceFullKeys = false   // rotate = reset การ force (mini bar ตัดสินใหม่ตาม orientation ใหม่)
        applyKeysBars()
        // R9 foldable: activity ไม่ recreate (manifest declare ครบ) → ไม่มี onCreate มา re-configure ให้
        // จอใน↔จอนอก scaledDensity ต่างกัน = cellW/cellH เก่าค้าง — push configure ใหม่ทุก native pane (idempotent; webview path ไม่เกี่ยว)
        // grid จริงไหลตามเอง: configure → requestLayout → TerminalView.onSizeChanged → engine.resize + onGridResize
        for (id in manager.ids()) manager.get(id)?.let { tab ->
            for (p in tab.panes) if (p.native) configureNative(p, p.profile?.fontFace)
        }
        // HW 11-05: เสียบ/ถอด physical keyboard มาทาง callback นี้ = โหมด strictOnHardware เปลี่ยนทันที (ทั้งสอง renderer)
        applyImeSuggestions()
    }

    /**
     * ADR 0002 round 23: `keysPreset` = preset reference ของ body bar (pinned zone ไม่เกี่ยว)
     * เรียกเฉพาะ path reload (SettingsWatcher) — onCreate ส่ง layout เข้า constructor ตรง ๆ
     * (watcher ถูก start ก่อน keysBar ถูกสร้างใน onCreate เดียวกัน — callback รันทีหลังเสมอ แต่ guard ไว้กัน timeline เพี้ยน)
     */
    private fun applyKeysPreset() {
        if (this::keysBar.isInitialized) keysBar.setLayout(KeyPresets.byName(settings.keysPreset))
    }

    /** กฎ C12 (ผู้ใช้เคาะ): mini bar เฉพาะ landscape + IME เปิด && ไม่ได้กด "⋯" — portrait ไม่มีวันเปลี่ยน */
    private fun applyKeysBars() {
        // round 23 task 5: toggle auto-hide (default OFF) — เสียบ physical keyboard แล้ว bar on-screen ไม่จำเป็น
        // การซ่อนอยู่ *ใน* funnel นี้ = ทุก caller (SettingsWatcher reload, preset reload, IME, rotate) ได้ผลตามเอง
        val hidden = settings.hideKeysBarOnHardwareKeyboard && hwKeyboardPresent()
        val landscape = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val mini = !hidden && imeUp && landscape && !forceFullKeys
        keysBar.visibility = if (mini || hidden) View.GONE else View.VISIBLE
        miniBar.visibility = if (mini) View.VISIBLE else View.GONE
        // final review A2: สอง bar GONE พร้อมกัน (hw-kb auto-hide) = root ต้องกันล่างเอง —
        // funnel เดียวที่ตัดสิน visibility ส่งสถานะเข้า watcher (root padding ยังเป็นของ listener ตัวเดียว, T3)
        keyboardWatcher.barsVisible = keysBar.visibility != View.GONE || miniBar.visibility != View.GONE
    }

    /** ≡ เกณฑ์ hwKb ของ back-as-escape — NOKEYS = ไม่มี physical keyboard (emulator รายงาน QWERTY = present จริง) */
    private fun hwKeyboardPresent() =
        resources.configuration.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS

    /**
     * round 15-HW: จุดเดียวที่ส่ง font เข้า webview — fontSize + fontFace (เดิม face ไม่เคยข้าม bridge
     * = terminal.html hardcode ตายตัว, กับดักเดียวกับ round-11 ฝั่ง native) — setFontFace ฝั่ง JS fail-soft
     */
    private fun pushFont(s: TerminalSession) {
        val face = if (s.fontFace.isNotEmpty()) " window.Aterm && Aterm.setFontFace(${JSONObject.quote(s.fontFace)});" else ""
        s.js("window.Aterm && Aterm.setFont(${s.fontSize});$face")
    }

    /**
     * round 15-HW: focus ≡ เดิมแต่ **ไม่แตะ IME** — การ pop คีย์บอร์ดแยกไป revealIme
     * (bug Honor V6: DOWN ของทุก gesture รวม scroll สองนิ้ว เคยยิง showSoftInput ก่อนรู้ว่า gesture คืออะไร)
     */
    private fun focusTerminal(s: TerminalSession) {
        // JS `term.focus()` ถูกถอดจาก DOWN path — บทเรียน Honor V6 รอบนี้: Chromium WebView
        // ยก IME เองเมื่อ editable (helper textarea) ได้ focus *ระหว่างนิ้วแตะอยู่* = scroll ก็เด้ง
        // แม้ Kotlin ไม่ showSoftInput แล้ว — JS focus จึงย้ายไป revealIme (เฉพาะ tap ที่ gate ผ่าน)
        if (s.webView != null) s.webView?.requestFocusFromTouch()
        else s.view.requestFocusFromTouch() // TerminalView = input target ตัวเอง (onCheckIsTextEditor)
    }

    /**
     * IME + JS focus — **caller เดียว = toggleKeyboard (ปุ่ม ⌨ pinned zone, ADR 0001)**;
     * tap/non-touch ห้ามเรียก (Manual Reveal: คีย์บอร์ดเกิดด้วยปุ่มเท่านั้น)
     * JS term.focus() (textarea รับ keystrokes) ต้องมาก่อน/คู่กับ showSoftInput — native ไม่มีชั้น JS
     */
    private fun revealIme(s: TerminalSession) {
        unlockEditor(s) // คืน *ก่อน* reveal — IC/valve ต้องพร้อม
        val target = s.webView ?: s.view
        imeServedPane = s // จำไว้ปล่อย focus ตอน IME ปิด (ดู releaseImeHold)
        imeUserRequested = true // ตั้งแต่นี้ไป IME ที่เปิดอยู่ = ของ user, closeImeIfSneaked ห้ามแตะ
        // HW-5: ยก gate ฝั่ง View ก่อน — accessor ฝั่ง JS จะ un-disable textarea ให้เอง (sync ใน setter)
        (s.webView as? ImeGateWebView)?.editorEnabled = true
        s.js("window.__atermAllowFocus=true;window.term && term.focus();") // no-op เมื่อ native (js() guard)
        imm?.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
        imeLog("revealIme ${s.hashCode()}")
    }

    /**
     * focus โดยไม่ Reveal (Manual Reveal ADR 0001 — ใช้ที่ caller non-touch ทั้ง 5 จุด แทน auto-reveal เดิม):
     * คีย์บอร์ดปิด = focus เฉพาะ View; เปิดอยู่ = คีย์บอร์ดตามไป pane นี้ (เปิดวาล์ว + JS focus, ห้าม showSoftInput ใหม่)
     * วาล์วเปิดได้เพราะ IME เปิดอยู่แล้ว — ไม่ได้สร้าง path เกิดใหม่ให้ IME (sneak guards ทั้งหมด ยังทำงาน)
     */
    private fun focusFollowIme(s: TerminalSession) {
        focusTerminal(s)
        if (!imeUp) return
        // HW-5c: ปิดวาล์วทุก pane ก่อนเปิดเฉพาะตัวใหม่ — วาล์วค้างที่ pane เก่า = hole ให้ Chromium show ข้าม gate
        closeFocusValveAllPanes()
        unlockEditor(s)
        s.js("window.__atermAllowFocus=true;window.term && term.focus();") // no-op เมื่อ native (js() guard)
        imeServedPane = s // transition up→down (releaseImeHold) ต้อง cleanup pane ปัจจุบัน ไม่ใช่ตัวเก่า
    }

    /** ปลดสถานะ text-editor ของหนึ่ง pane (สอง renderer) — จุดเดียวที่แตะ internals สอง class นี้ (review round 22) */
    private fun unlockEditor(s: TerminalSession) {
        if (s.native) (s.view as? TerminalView)?.textEditorEnabled = true
        else (s.webView as? ImeGateWebView)?.editorEnabled = true
    }

    /**
     * Manual Reveal (ADR 0001, round 22): ผู้เรียกเดียว = ปุ่ม ⌨ pinned zone ของสอง bar
     * สถานะอ่านจาก imeUp (KeyboardWatcher = single source of truth) — ปิดต้องตาม path เดียวกับ
     * closeImeIfSneaked (ปิดวาล์ว → hide → restartInput) กัน vendor stack จำ viewClicked แล้ว reopen
     */
    private fun toggleKeyboard() {
        // tmux/08b H1 (Honor 11-10): overlay ที่เปิดอยู่ = read-only menu surface — ⌨ ห้ามปลด editor
        // ของ pane ข้างล่าง (revealIme คือทางเดียวที่ IME เกิด — ปิดทางนี้ = ปิด leak ทั้งเส้น)
        if (overlayHoldsInput()) return
        // fix tmux/05 (E2E 11-05): Chromium สร้าง surrogate EditText ของมันเอง *ภายใน* ImeGateWebView
        // เพื่อถือ InputConnection (เห็นเป็น [focused] ทั้งใน a11y tree) — ตรวจหยาบ ๆ "currentFocus is
        // EditText" จึงกลืน surrogate = ⌨ ตายทั้งปุ่มหลัง focus restore (emulator วัดจริง) —
        // ที่ yield จริงคือ EditText ที่ app สร้างเอง (find bar/dialog = raw `EditText(ctx)` 4 จุด,
        // มี IME flow ของตัวเอง) ซึ่งไม่มี WebView เป็น ancestor
        val f = currentFocus
        if (f is android.widget.EditText && !f.hostedInTerminalWebView()) return
        val s = activePane() ?: return
        if (!imeUp) { revealIme(s); return }
        imeUserRequested = false // user สั่งปิด — protection สิ้นสุดทันที (transition up→down cleanup ตามปกติ)
        closeFocusValveAllPanes()
        // parked (z): served-token consistency ≡ closeImeForMenus — hide และ restartInput ต้องเกาะ pane
        // เดียวกัน (imeServedPane ก่อน fallback activePane) ไม่งั้น split ที่ IME เกาะ pane เก่า =
        // hide ยิง token ของ active (อาจไม่ตรงกับผู้ถือ IC) ขณะที่ restartInput ลบ viewClicked คนละ pane
        val served = imeServedPane ?: s // pane ที่ IME เกาะจริง (split อาจไม่ตรงกับ activePane)
        val token = (served.webView ?: served.view).windowToken ?: return
        runCatching { imm?.hideSoftInputFromWindow(token, 0) }
            .onFailure { imeLog("btn hide fail: ${it.message}") } // convention: ห้าม swallow เงียบ
        runCatching { imm?.restartInput(served.webView ?: served.view) } // ลบ viewClicked ของ pane ที่เคย serve
            .onFailure { imeLog("btn restartInput fail: ${it.message}") }
        imeLog("hide by keyboard button ${served.hashCode()}")
    }

    /**
     * round 15-HW: window-level gesture observer — root container เห็น **ทุก** event ก่อนลูก
     * (OnTouchListener บน s.view เชื่อ stream เต็มไม่ได้: พอ WebView ลูก consume แล้ว MOVE/UP อาจ never reach)
     * DOWN = จับ candidate ด้วย hit-test; UP = ถ้า Tap (นิ้วเดียว+ไม่ลาก+ก่อน longpress) → revealIme
     * ห้าม hideSoftInput ตรงนี้ — IME เปิดค้างตอน user scroll review output = พฤติกรรมถูกต้อง
     */
    private fun observeGesture(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gesturePane = paneUnder(ev.x, ev.y)   // root-space ≡ window-space (root คือ content view ทั้งจอ)
                tapGate.down(ev.x, ev.y, ev.eventTime)
                imeUpAtDown = imeUp // backstop snapshot — ดู closeImeIfSneaked
                imeBustedSeen = false
                imeHoldHidden = false // HW-4: gesture ใหม่ = hold-hide state เริ่มใหม่
                imeHideGen++        // เพิกถอน pending retry/hold-timer ของ gesture ก่อน (กันชน revealIme ของ tap ใหม่)
                imeLog("DOWN imeUp=$imeUp pane=${gesturePane != null}")
                // round 15-HW-5 (Honor V6, policy user "press-up ไม่ใช่ press-down"): IME ปิดอยู่ + แตะลง
                // = ลบสถานะ text-editor ทุกชั้นทันที (disabled/onCheckIsTextEditor/IC) — *hide* ตอน DOWN สายไป
                // จริง (Chromium show ที่ DOWN+5ms — measured api35, บทเรียน HW-1) แต่ *prevent* ทัน:
                // การตัดสินใจ long-press-editor ของ Chromium/IMS เกิดที่ ~500ms หลัง DOWN — preempt (sync
                // ณ dispatch) + restartInput ลบมันจากโลกก่อนแล้ว คีย์บอร์ดเหลือทางเกิดเดียว = revealIme (UP tap)
                // หมายเหตุ: auto-reopen ตอน keyboard *เปิด* ยังกันที่ releaseImeHold (transition up→down) ตามเดิม
                gesturePane?.let { if (!imeUp) preemptImeAtDown(it) }
                // round 15-HW-4 (Honor V6): นิ้ว*นิ่ง*หลัง DOWN = stream เงียบ → busted edge (eval ตอน event)
                // ไม่เคยยิง ขณะที่ long-press timer ของ Chromium/JS (~500ms, queue ตัวเอง) ทำงานตามเวลาจริง
                // → ยิง timer ฝั่งเราถามเวลาเองผ่าน TapGate.expired; tick ที่ 2 (+400ms) เก็บ vendor ที่ re-show กลาง hold
                val holdGen = imeHideGen
                gesturePane?.let { s ->
                    for (delay in longArrayOf(imeLongPressMs, imeLongPressMs + 400)) {
                        s.view.postDelayed({
                            if (holdGen == imeHideGen && gesturePane === s &&
                                tapGate.expired(android.os.SystemClock.uptimeMillis())
                            ) {
                                closeImeForSelection(s)
                            }
                        }, delay)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> tapGate.pointerDown() // นิ้วที่สอง = gesture นี้ไม่ใช่ tap แล้ว
            MotionEvent.ACTION_POINTER_UP -> tapGate.pointerUp()
            MotionEvent.ACTION_MOVE -> if (gesturePane != null) tapGate.move(ev.x, ev.y)
            MotionEvent.ACTION_UP -> {
                val s = gesturePane
                gesturePane = null
                imeHideGen++ // HW-4: เพิกถอน hold-timer ที่ pending *ทุก*กรณี (quick tap = reveal แล้วห้ามมี timer ตามมาปิด)
                val tap = tapGate.up(ev.eventTime) == dev.aterminal.render.input.TapGate.Result.Tap
                // tap ลง overlay ที่มี EditText ของตัวเอง (find bar/dialog) = IME flow ของมัน ห้ามไปแย่ง
                if (tap && s != null && currentFocus !is android.widget.EditText) {
                    focusTerminal(s) // Manual Reveal (ADR 0001, round 22): tap ไม่ Reveal อีก — คีย์บอร์ดออกได้ทางปุ่ม ⌨ เท่านั้น
                } else if (s != null) {
                    // non-tap: gesture ที่เริ่มจาก IME ปิด ต้องจบแบบปิด (backstop — ดูฟังก์ชัน)
                    // HW-4: ถ้า gesture นี้คือ long-press select (imeHoldHidden) → ห้าม closeImeIfSneaked
                    // (guard ของมัน protect user-requested = vendor re-show หลัง UP จะรอด) — คีย์บอร์ดต้องปิดอยู่
                    if (imeHoldHidden) closeImeForSelection(s) else closeImeIfSneaked(s)
                    scheduleSneakRetry(s) // round 15-HW-2: Honor stack เปิด *หลัง* UP (viewClicked-style) — ยิงซ้ำอีกครั้ง
                    imeLog("UP tap=false (retry scheduled)")
                } else imeLog("UP tap=$tap pane=null")
            }
            MotionEvent.ACTION_CANCEL -> {
                tapGate.cancel()
                imeHideGen++ // HW-4: เพิกถอน hold-timer เช่นเดียวกับ UP
                gesturePane?.let {
                    if (imeHoldHidden) closeImeForSelection(it) else closeImeIfSneaked(it)
                    scheduleSneakRetry(it)
                }
                gesturePane = null
                imeLog("CANCEL")
            }
        }
        // round 15-HW-2 (Honor V6): early-hide — ทันทีที่ gesture สิ้นสภาพ tap (นิ้วสอง/ลาก/longpress)
        // เก็บ IME ที่ลอบเด้ง *กลาง* gesture ทันที ไม่ต้องรอ UP (keyboard ทับจุดที่นิ้วแตะ = scroll ตาย — tmux retest)
        if (!imeBustedSeen && gesturePane != null && tapGate.busted(ev.eventTime)) {
            imeBustedSeen = true
            gesturePane?.let { closeImeIfSneaked(it) }
            imeLog("busted@${ev.actionMasked} — early hide")
        }
    }

    /**
     * deferred backstop (round 15-HW-2): some IME stacks show *after* our UP-time hide; cancel by next DOWN (imeHideGen)
     * round 15-HW-3 (Honor V6 tmux retest): retry 200ms เดียวสั้นเกิน — Honor stack มี reopen ที่แลนช้ากว่านั้น
     * → decay chain 150/400/900ms (ทุก step check gen; DOWN ใหม่ = imeHideGen++ เพิกถอนทั้ง chain)
     * round 15-HW-4: ยืดถึง 1600ms (vendorIMS ที่ reopen ช้ากว่า 900 — หลัง UP selection UI เปิดอยู่แล้ว, hide ซ้ำไร้ผลข้างเคียง)
     */
    private fun scheduleSneakRetry(s: TerminalSession) {
        val gen = imeHideGen
        val hold = imeHoldHidden // snapshot: flag เปลี่ยนได้ที่ DOWN ถัดไป = ซึ่ง gen++ เพิกถอน chain นี้ไปก่อนแล้ว
        for (delay in intArrayOf(150, 400, 900, 1600)) {
            s.view.postDelayed({ if (gen == imeHideGen) { if (hold) closeImeForSelection(s) else closeImeIfSneaked(s) } }, delay.toLong())
        }
    }

    // HW-5b: ring ของ ATermIme (cap ~400) — export ได้ทุก build (user อนุมัติ 2026-11-04)
    // round 23 task 7: ทางเข้า = ⋮ "Copy IME log" (เดิม long-press "A−" บน status strip ที่ถูกลบ)
    private val imeRing = ArrayDeque<String>()

    private fun imeLog(msg: String) {
        // ring บันทึกทุก build (release ต้องมีข้อมูลให้ ⋮ export); logcat เฉพาะ debuggable เท่านั้น
        if (debugImeLog) android.util.Log.d("ATermIme", msg)
        val line = "${android.os.SystemClock.uptimeMillis()} $msg" // timebase เดียวกับ IME UP/DOWN @ms
        synchronized(imeRing) {
            if (imeRing.size >= 400) imeRing.removeFirst()
            imeRing.addLast(line)
        }
    }

    /** HW-5b: ส่งออก ATermIme ทั้ง ring → clipboard (กัน autoPaste ด้วย guard เดียวกับ copy ปกติ) */
    private fun exportImeLog() {
        val text = synchronized(imeRing) { imeRing.joinToString("\n") }
        if (text.isEmpty()) { toast("No ATermIme log yet"); return }
        val n = synchronized(imeRing) { imeRing.size }
        imeLog("export → clipboard ($n lines)") // บรรทัดท้าย = หลักฐานว่า export เกิดจริง (ติดใน clip ที่ copy ข้างบนไม่ได้ — ตั้งใจ: clip คือ snapshot ก่อนบรรทัดนี้)
        copyTextToClipboard(text)
        toast("IME log copied ($n lines)")
    }

    /**
     * round 15-HW backstop: ถ้า gesture เริ่มตอน IME *ปิด* แล้วระบบ/IME ลอบเปิดกลาง gesture
     * (บน Honor, IME มี stack ของมันเอง — กัน path ที่ยังไม่รู้จัก) ให้ปิดคืนตอนจบ gesture
     * - round 15-HW-3: protect ≡ `imeUpAtDown && imeUserRequested` — "user เปิดไว้ตั้งแต่ก่อน gesture" เท่านั้น
     *   (เดิม imeUpAtDown เดี่ยว ๆ = คุ้มครองแม้ IME ที่ระบบเด้งเองค้าง → รอดจาก hide ทุก gesture เรื่อยไป)
     * - ข้ามเมื่อ focus เป็น EditText (find bar/dialog มี IME flow ของตัวเอง — window token เดียวกัน, hide = ปล้นกัน)
     * - ปกติ __atermAllowFocus gate (terminal.html) กันการ sneak ได้แล้ว — ตัวนี้คือ net ชั้นสอง ไม่ใช่ทางหลัก
     */
    private fun closeImeIfSneaked(s: TerminalSession) {
        // round 15-HW-3: guard เดิม (imeUpAtDown เดี่ยว ๆ) เปิดช่อง IME ที่ระบบลอบเปิด *ค้าง* ตั้งแต่ก่อน DOWN
        // ให้รอด (IME เด้งเองจาก tmux แล้ว user scroll ทับ) — ตอนนี้ protect เฉพาะเคส user สั่งเปิดจริง (imeUserRequested)
        if ((imeUpAtDown && imeUserRequested) || currentFocus is android.widget.EditText) return
        // blur + ปิดวาล์วก่อน hide: ไม่มี focused editor = Chromium ImeAdapter ไม่มี path เรียก show
        // (วาล์วเดิมกันแค่ JS focus(), path native ไม่ผ่าน) — canvas selection ไม่สะเทือน (SelectionService ไม่ใช่ DOM)
        closeFocusValveAllPanes()
        val token = (s.webView ?: s.view).windowToken ?: return
        runCatching { imm?.hideSoftInputFromWindow(token, 0) }
        runCatching { imm?.restartInput(s.webView ?: s.view) } // ลืม viewClicked เก่า (แนว releaseImeHold — stack Honor จำความเดิม)
        imeLog("hide(+blur) ${s.hashCode()}")
    }

    /**
     * round 15-HW-4 (Honor V6, user policy): long-press = โหมดเลือกข้อความ → เก็บ IME ให้อัตโนมัติ
     * **แม้ user เพิ่งเปิดเอง** (user ตัดสิน 2026-11-01: คีย์บอร์ดเด้ง/ค้างตอนกดค้าง = บัง selection UI)
     * ต่าง closeImeIfSneaked ตรงข้าม guard imeUpAtDown&&imeUserRequested — คงไว้เฉพาะ EditText guard
     * (find bar/dialog มี IME flow ของตัวเอง) และตั้ง imeHoldHidden ให้ UP/CANCEL+retry chain ปิดต่ออย่างต่อเนื่อง
     * (vendor IMS ที่ re-show หลัง UP ต้องไม่รอดด้วยสถานะ "user เปิดอยู่")
     * zero copy-regression: copy flow ไม่ต้องการ DOM focus เลย — term.getSelection + ClipboardManager (FINDINGS H)
     */
    private fun closeImeForSelection(s: TerminalSession) {
        if (currentFocus is android.widget.EditText) return
        imeHoldHidden = true
        closeFocusValveAllPanes()
        val token = (s.webView ?: s.view).windowToken ?: return
        runCatching { imm?.hideSoftInputFromWindow(token, 0) }
        runCatching { imm?.restartInput(s.webView ?: s.view) }
        imeLog("hold-hide ${s.hashCode()}")
    }

    /**
     * round 23 task 10 (ADR 0001 + 0002): เปิดเมนู/dialog = user สั่งปิด IME เอง — composite ของ
     * ฝั่ง hide ใน toggleKeyboard (protection สิ้นสุด → ปิดวาล์วทุก pane → hide → restartInput กัน
     * vendor stack เปิดกลับ) + EditText guard เดียวกับ closeImeForSelection (find bar/dialog field
     * มี IME flow ของตัวเอง ห้ามแย่ง; profile form ที่ user tap field เองเปิด IME ใหม่ได้ตามปกติ)
     * ADR 0001-clean: fun นี้ปิดอย่างเดียว — จากนี้ IME เกิดได้ทาง revealIme/user-tap-field เท่านั้น,
     * menu/dialog ห้าม auto-reopen; KeyPopup ที่ focusable แล้วได้ผลเดียวกันโดย popup window ฉก focus (ตั้งใจ)
     * caller: ทุก show-entry ใน ConnectUi + TabBar ∨/⋮ ผ่าน onBeforeMenu
     */
    internal fun closeImeForMenus() {
        if (currentFocus is android.widget.EditText) return
        imeUserRequested = false // menu = user-requested close — protection สิ้นสุดทันที
        closeFocusValveAllPanes()
        val served = imeServedPane ?: activePane() ?: return
        val token = (served.webView ?: served.view).windowToken ?: return
        runCatching { imm?.hideSoftInputFromWindow(token, 0) }
            .onFailure { imeLog("menu hide fail: ${it.message}") } // convention: ห้าม swallow เงียบ
        runCatching { imm?.restartInput(served.webView ?: served.view) }
            .onFailure { imeLog("menu restartInput fail: ${it.message}") }
        imeLog("hide for menu ${served.hashCode()}")
    }

    /**
     * round 15-HW-4 (candidate 2): วาล์ว __atermAllowFocus/ focus เป็น per-WebView แต่ imeServedPane จำได้ทีละ pane
     * → pane อื่น (split) อาจค้าง DOM-focused + วาล์วเปิด → Chromium in-process showSoftInput ข้าม gate ได้
     * ทุกครั้งที่เก็บ IME จึงปิดวาล์ว+blur **ทุก pane ของ tab ที่ active** (selection/copy ไม่ต้องการ focus)
     */
    // HW-5c: วน **ทุก tab** — vendor IMS (Honor) มี viewClicked-reopen บน view ที่ *เคย* เป็น editor
    // แม้ view นั้นอยู่ tab ที่มองไม่เห็น; valve ค้างที่ tab เก่า = target สำรองให้ IMS เด้งคีย์บอร์ดข้าม tab
    private fun closeFocusValveAllPanes() {
        for (id in manager.ids()) {
            val tab = manager.get(id) ?: continue
            for (p in tab.panes) {
                if (p.native) (p.view as? TerminalView)?.textEditorEnabled = false
                else {
                    // HW-5: วาล์ว accessor จะ sync ta.disabled=true ให้ (กัน Chromium native touch-focus ซึ่งไม่ผ่าน wrapper)
                    // + ImeGateWebView: onCheckIsTextEditor=false, IC=null — vendor ไม่มี target ให้ auto-show
                    (p.webView as? ImeGateWebView)?.editorEnabled = false
                    p.js("window.__atermAllowFocus=false;window.term && term.blur();")
                }
            }
        }
    }

    /**
     * round 15-HW-5 (Honor V6): ลบสถานะ text-editor ทุกชั้น *ตั้งแต่แตะลง* เมื่อ IME ปิดอยู่ —
     * DOM disabled/focus (วาล์ว accessor) + View.onCheckIsTextEditor + InputConnection + restartInput
     * (IMS re-query EditorInfo = ลบ viewClicked memory ของ Honor)
     * ผล = คีย์บอร์ด "เกิด" ได้ทางเดียว: revealIme ตอนยกนิ้ว tap (policy user: press-up ไม่ใช่ press-down);
     * Chromium long-press timer / vendor IMS กลางกดค้างไม่มี editor target เหลือเลย
     * - keyboard เปิดอยู่ = ข้ามทั้งบล็อก (caller เช็ค !imeUp) → scroll keep-open policy ของ HW-3 คงเดิม
     * - HW keyboard จริง (release): ข้ามเหมือน releaseImeHold — พิมพ์ physical keys ต้องการ textarea focusable
     */
    private fun preemptImeAtDown(s: TerminalSession) {
        if (currentFocus is android.widget.EditText) return // find bar/dialog มี IME flow ของตัวเอง
        val hwKb = resources.configuration.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS
        val dbg = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (hwKb && !dbg) return
        closeFocusValveAllPanes() // HW-5c: valve-off ทุก pane **ทุก tab** (viewClicked-reopen ข้าม tab)
        if (!s.native) s.js("document.activeElement && document.activeElement.blur && document.activeElement.blur();") // เก็บ focus ค้างที่ element อื่น
        // HW-5c: restartInput ทุก view ที่เคยเป็น editor (ims ลบ EditorInfo/viewClicked memory ของ Honor ต่อ view —
        // restartInput เฉพาะ pane เดียว = tab เก่าที่ user เคยพิมพ์ยังค้างใน memory)
        for (id in manager.ids()) {
            val t = manager.get(id) ?: continue
            for (p in t.panes) runCatching { imm?.restartInput(p.webView ?: p.view) }
                .onFailure { imeLog("restartInput fail tab=$id: ${it.message}") } // convention: ห้าม swallow เงียบ
        }
        imeLog("preempt@DOWN ${s.hashCode()}")
    }

    /**
     * round 15-HW (Honor V6, measured บน api35+Gboard): หลัง IME เคยเปิดแล้วถูกปิด (BACK/ปิดเองของ IME),
     * touch ครั้งถัดไปบน pane เดิม — **รวม scroll** — ทำให้คีย์บอร์ดเด้งเองจากฝั่งระบบ:
     * Chromium (in-process) เห็น editable ยัง focus ระหว่าง touch จึงเรียก showSoftInput เอง
     * (measured: ORIGIN_CLIENT ~5ms หลัง DOWN — xterm SelectionService refocus textarea ทุก mousedown,
     * ตรวจกับ bundle) = ข้าม TapGate เราทั้งหมด
     * → วิธีที่ได้ผล: **วาล์ว __atermAllowFocus** (terminal.html wrap textarea.focus) + ปล่อย focus ทันทีที่
     * IME ปิด (blur DOM / ปิด onCheckIsTextEditor) — DOWN ถัดไปจึงไม่มี target ให้ reopen;
     * tap ถัดไป revealIme เปิดวาล์ว+focus คืนเอง — latency เท่า design ที่ user อนุมัติ
     * - ห้ามเรียกตอน IME เปิด (InputConnection หลุด = คีย์บอร์ดหายกลางพิมพ์) — caller = onImeChanged up→down เท่านั้น
     * - HW keyboard จริง (configuration.keyboard≠NOKEYS): พิมพ์ผ่าน DOM focus ตรง ๆ ไม่มี gesture pop → ห้ามปล่อย
     *   (debug build ข้ามให้ทดสอบบน emulator — emulator report QWERTY เสมอ แม้ hw.keyboard=no;
     *    release: อุปกรณ์มี keyboard จริงจะคงพฤติกรรมเดิม = ยอมรับได้, จด FINDINGS)
     */
    private fun releaseImeHold() {
        val hwKb = resources.configuration.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS
        val dbg = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (hwKb && !dbg) return
        val s = imeServedPane ?: return
        // ปิดวาล์วก่อน blur — กัน xterm refocus (mousedown) ไม่ให้ Chromium มี target show ตอน DOWN ถัดไป
        // HW-4: ทำทุก pane ของ tab (single-slot imeServedPane = ช่องโหว่ split — ดู closeFocusValveAllPanes)
        closeFocusValveAllPanes()
        // round 15-HW-2: บังคับ IME re-query EditorInfo ของ view (ตอนนี้ไม่ใช่ text editor แล้ว) —
        // stack ที่จำ viewClicked เก่า (Honor) จะได้ไม่ reopen ด้วยความจำเดิม
        runCatching { imm?.restartInput(s.webView ?: s.view) }
        imeLog("releaseImeHold ${s.hashCode()}")
    }

    /** pane ใดของ tab active ที่ครอบจุด (x,y) — window coords (getGlobalVisibleRect = พิกัด window) */
    private fun paneUnder(x: Float, y: Float): TerminalSession? {
        val tab = manager.get(manager.activeId) ?: return null
        val rect = android.graphics.Rect()
        for (p in tab.panes) {
            if (p.view.getGlobalVisibleRect(rect) && rect.contains(x.toInt(), y.toInt())) return p
        }
        return null
    }

    // ---------------- tabs & panes ----------------

    /** view tree ของหนึ่ง tab — สร้างครั้งเดียว, WebView ไม่ถูก ย้ายข้าม wrapper/parent อีกเลย */
    private class TabViews(val container: LinearLayout, val w0: FrameLayout, val divider: View, val w1: FrameLayout) {
        /** slot == wrapper (0/1) — ไม่ bind กับ index ใน TerminalTab.panes (ปิด pane 0 แล้ว pane 1 อยู่ w1 ต่อ) */
        val slots = arrayOfNulls<TerminalSession>(2)
        /** orientation ที่ applyLayout จัด dims ให้แล้ว (null = ยังไม่เคย) — container default = HORIZONTAL เลย trust ไม่ได้ */
        var appliedHor: Boolean? = null
    }

    private fun activeTab(): TerminalTab<TerminalSession>? = manager.active()
    private fun activePane(): TerminalSession? = activeTab()?.focusedPane()

    /**
     * tmux/09: ผู้ดูแล focus policy ของ control session (user ruling 11-08: เปิดเฉพาะ tab ที่ focus, ≤1 ตัวทั้งเครื่อง)
     * refreshTabs เรียกเสมอ — identity ของ focused pane ไม่เปลี่ยน = no-op (hot path: ACTION_DOWN ก็เรียก refreshTabs)
     */
    /** invariant เดียวของ "ย้าย strip": stop host ตัวเก่า + ย้าย stripPane + clear snapshot (สอง caller ห้าม copy shape นี้คนละแบบ) */
    private fun detachStrip(newPane: TerminalSession?) {
        stripPane?.stripHost?.stop()
        stripPane = newPane
        windowStripSnap = emptyList() // clear ทันที — snapshot ของ pane เก่าห้ามค้างบน chrome ของ pane ใหม่
    }

    private fun syncStripFocus() {
        val cur = activePane()
        if (cur === stripPane) return
        detachStrip(cur)
        val h = cur?.stripHost
        if (h != null) lifecycleScope.launch { h.start() }
    }

    private fun tabIdOf(s: TerminalSession): Long? {
        for (id in manager.ids()) manager.get(id)?.let { if (it.indexOf(s) >= 0) return id }
        return null
    }

    private fun tabOf(s: TerminalSession): TerminalTab<TerminalSession>? = tabIdOf(s)?.let { manager.get(it) }

    /**
     * สร้าง per-pane session: WebView (config เดียวกับ round 3/4 ทุกบรรทัด) + SessionController ของตัวเอง
     * — bridge/SessionController/pageReady เป็น per-WebView อยู่แล้ว จึง per-pane ได้ทันที (JS layer 0 การแก้)
     */
    // round-14 T4 (bug จริง): xterm 5.5 เรียก Element.replaceChildren (Chromium 86+) —
    // WebView เก่ากว่านั้น (API30 stock = 83) = xterm throw ตั้งแต่ boot → จอดำสนิทไม่มี warn
    // → นโยบาย: WebView major <86 บังคับ native engine เสมอ (user อนุมัติ 2026-10-31)
    private val webviewTooOld: Boolean by lazy {
        val major = WebView.getCurrentWebViewPackage()?.versionName
            ?.substringBefore('.')?.toIntOrNull() ?: 0
        major < 86
    }
    private var webviewWarned = false

    @SuppressLint("SetJavaScriptEnabled")
    private fun createSession(): TerminalSession {
        // round 18: pane ใหม่เลือก renderer ตรงนี้ — log ไว้ prove ได้ว่า pane ไหน engine อะไร (gate/menu toggle)
        Log.i("AtermEngine", "pane renderer=" + if (settings.engine == "native" || webviewTooOld) "native" else "webview")
        if (settings.engine == "native" || webviewTooOld) {
            if (webviewTooOld && settings.engine != "native") {
                Log.i("AtermEngine", "WebView major <86 (replaceChildren ไม่พอ) — fallback native engine")
                if (!webviewWarned) { webviewWarned = true; toast("WebView is too old, using the native engine") }
            }
            return createNativeSession()
        }
        val holder = arrayOfNulls<TerminalSession>(1)
        val wv = createTerminalWebView { holder[0]!! }
        val s = TerminalSession(wv, wv) // ต้องส่ง webView ด้วย — native = (webView == null)
        s.controller = SessionController(
            // ผ่าน s เสมอ ห้าม capture wv: WebView ถูกสลับได้เมื่อ renderer ตาย
            evalJs = { script -> if (s.recovering) s.rendererRecovery.hold(script) else s.js(script); lruTouch(s) }, // byte ผ่าน = pane มี activity
            scope = lifecycleScope,
            onUiStatus = { state, message -> onSessionStatus(s, state, message) },
        )
        holder[0] = s
        return s
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createTerminalWebView(session: () -> TerminalSession): WebView {
        return ImeGateWebView(this).apply { // HW-5: ดูคำอธิบายเต็มที class (gate onCheckIsTextEditor)
            settings.javaScriptEnabled = true
            settings.allowFileAccess = true
            // บทเรียน round 3: WebView disk cache ทำ terminal.html/xterm.js เวอร์ชันเก่า
            // ถูกเสิร์ฟหลัง reinstall — ทุกการทดสอบ asset ต้อง line นี้จริงก่อน (LOAD_NO_CACHE)
            settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            setBackgroundColor(0xFF0C0C0C.toInt())
            isFocusableInTouchMode = true          // defect (a): ต้อง touch-focus ถึงจะมี InputConnection
            // round 15-HW (Honor V6): auto-reopen ของ IME (Chromium ยกเองตอน touch ถ้า editable ยัง focus)
            // กันที่ releaseImeHold — ปล่อย focus ตอน IME ปิด, DOWN ถัดไปจึงไม่มี target ให้ reopen
            // — View.setShowSoftInputOnFocus เป็น hidden API บน View (javap: มีแค่ TextView) จึงไม่ใช่ทาง
            overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.INVISIBLE
            addJavascriptInterface(SessionBridge(session), "Droid")
            webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                    // false = ระบบปิดทั้งแอป ทุก session หลุด — true ได้ก็ต่อเมื่อเลิกใช้ view นี้ทันที
                    val dead = view ?: return true
                    val s = session()
                    Log.w("AtermRenderer", "renderer gone didCrash=${detail?.didCrash()} priority=${detail?.rendererPriorityAtExit()} current=${s.webView === dead}")
                    if (s.webView === dead && !isDestroyed) recoverRenderer(s, dead, detail)
                    else { (dead.parent as? ViewGroup)?.removeView(dead); dead.destroy() }
                    return true
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    val s = session()
                    pushFont(s)
                    // WebView ใหม่ต้องได้ตาราง chord ปัจจุบัน (รวมที่ push ตอน reload ทั้งรอบ — กันตารางเก่า/D7)
                    view?.evaluateJavascript("window.AtermKeys && AtermKeys.setTable(${JSONObject.quote(keyTableJson)});", null)
                    val wv = view ?: return
                    s.pageReady = true
                    if (s.recovering) { finishRendererRecovery(s); return }
                    // flush connect ที่แข่งมาก่อน JS พร้อม (pane ใหม่ — ไม่งั้น bytesแรกของ backend หาย)
                    s.pendingConnect?.let { s.pendingConnect = null; it() }
                    // focus เฉพาะ pane ที่ user กำลังมอง — WebView ที่ load ช้ากว่าห้ามฉก IME
                    if (s === activePane()) focusFollowIme(s)
                    // boot dialog เฉพาะ tab แรก pane เดียวที่ยังว่าง (เหมือน round 4) — split/pane ใหม่ไม่เด้งซ้ำ
                    val tab = tabOf(s)
                    if (s.profile == null && tab != null && tab.panes.size == 1 &&
                        manager.size() == 1 && activePane() === s
                    ) {
                        // R5 (F-4): 400ms นี้ถ้า activity ตาย (relaunch/F-1) = showGuarded ทิ้ง — ไม่ใช่ BadTokenException
                        view.postDelayed({ connectUi.showProfileList() }, 400)
                    }
                }
            }
            loadUrl("file:///android_asset/terminal.html")
        }
    }

    /**
     * renderer ตาย (เช่น ระบบฆ่าตอน memory ต่ำ): สลับ WebView ใหม่เข้าที่เดิม โดย backend/SSH ไม่รู้เรื่อง
     * สิ่งที่หายคือจอและ scrollback ซึ่งอยู่ใน renderer — แจ้ง user ตอนหน้าโหลดเสร็จ
     * renderer ตายซ้ำเกินนโยบาย = ปิด tab แทนการวนสร้างไม่รู้จบ
     */
    private fun recoverRenderer(s: TerminalSession, dead: WebView, detail: android.webkit.RenderProcessGoneDetail?) {
        val parent = dead.parent as? ViewGroup
        val index = parent?.indexOfChild(dead) ?: -1
        val lp = dead.layoutParams
        val visibility = dead.visibility
        parent?.removeView(dead)
        dead.destroy()
        markOn.remove(s) // mark mode อยู่ใน JS ของหน้าเก่า
        if (parent == null || !s.rendererRecovery.allow(android.os.SystemClock.elapsedRealtime())) {
            runCatching { CrashLog.record(this, "webview renderer keeps dying didCrash=${detail?.didCrash()} priority=${detail?.rendererPriorityAtExit()}") }
            s.webView = null // ตัวเก่า destroy แล้ว กัน disposeSession เรียกซ้ำ
            toast("Terminal view keeps crashing, closing this tab")
            tabIdOf(s)?.let { closeTab(it) }
            return
        }
        val fresh = createTerminalWebView { s }
        s.pageReady = false
        s.recovering = true
        s.view = fresh
        s.webView = fresh
        fresh.visibility = visibility
        parent.addView(fresh, index, lp)
        attachPaneTouch(s)
    }

    private fun finishRendererRecovery(s: TerminalSession) {
        s.recovering = false
        val connected = s.controller.activeBackend != null
        val note = if (connected) "Terminal view restarted. The session is still connected, but earlier output was lost."
            else "Terminal view restarted. Earlier output was lost."
        s.js("window.term && term.writeln(${JSONObject.quote("\u001b[2m[$note]\u001b[0m")});")
        s.rendererRecovery.drain().forEach { s.js(it) }
        s.pendingConnect?.let { s.pendingConnect = null; it() }
        if (s === activePane()) focusTerminal(s) // ไม่ Reveal (ADR 0001): renderer ตายเองไม่ควรทำให้คีย์บอร์ดถูกเปิด
        if (connected) {
            // ขนาดเท่าเดิมไม่เกิด SIGWINCH: ขยับ 1 แถวแล้วคืน ให้ tmux/vim วาดจอใหม่ โดยไม่ส่งอะไรเข้า shell
            s.view.postDelayed({
                if (s.rows > 1) s.controller.resize(s.cols, s.rows - 1)
                s.view.postDelayed({ s.controller.resize(s.cols, s.rows) }, 150)
            }, 300)
        }
    }

    /**
     * round 9 N7: native pane = TerminalView (:engine-render) + engine ที่สร้างช้าตอน startConnect (ทราบ historySize)
     *  - bytes: controller.drain (Main) → nativeSink → engine.write + invalidate — ไม่มี JS/base64
     *  - grid: view.onSizeChanged → onGridResize → s.cols/rows + controller.resize (≡ webview fit/onResize)
     *  - boot dialog condition เดียวกับ onPageFinished ฝั่ง webview (tab แรก pane ว่าง) — native ไม่มี page load
     */
    private fun createNativeSession(): TerminalSession {
        val holder = arrayOfNulls<TerminalSession>(1)
        val session = { holder[0]!! }
        val tv = TerminalView(this).apply {
            setBackgroundColor(0xFF0C0C0C.toInt())
            visibility = View.INVISIBLE
            preFeedTransform = { tmuxPrefix.transform(mods.transform(it)) } // round 21: native IME ก็ผ่าน modifier (funnel เดียวกับ webview onInput; tmux/05 pending ครอบ)
            preemptComposition = { mods.anyActive() } // modifier active = tap ถัดไปคือ shortcut → feed ทันที ไม่เข้า preedit
        }
        val s = TerminalSession(tv, null)
        s.controller = SessionController(
            evalJs = { _ -> lruTouch(s) }, // native ไม่ eval JS — lambda นี้ถูกเรียกเฉพาะ path status (ไม่ใช้)
            scope = lifecycleScope,
            onUiStatus = { state, message -> onSessionStatus(s, state, message) },
            nativeSink = { bytes ->
                // T1: capture baseY ก่อนเขียน → engineOutput ตัดสิน sticky(follow)/pinned ≡ xterm
                // OPEN #3: evicted delta — วัดจาก buffer เดิมเท่านั้น (alt-swap กลาง write → 0, clamp เดิมดูแล)
                val eng = session().engine
                val bufRef = eng?.buf
                val prev = bufRef?.baseY ?: 0
                val prevEvict = bufRef?.evictedTotal ?: 0
                eng?.write(bytes)
                val evicted = if (eng != null && eng.buf === bufRef) eng.buf.evictedTotal - prevEvict else 0
                (session().view as? TerminalView)?.let { it.engineOutput(prev, evicted); it.invalidate() }
                lruTouch(s) // byte ผ่าน = pane มี activity
            },
        )
        tv.onFeed = { bytes -> s.controller.write(bytes) }
        tv.onCopy = { text -> copyTextToClipboard(text) } // T2: selection copy ≡ Droid.copyToClipboard ฝั่ง webview
        tv.onReachTop = { requestHistoryPull(s) } // tmux/08: user gesture ชนขอบบน = pull หนึ่งหน้า (fail-soft ใน puller)
        tv.keymap = keyTable // T4
        tv.onAppAction = { runAction(it) } // chord APP-target ≡ Droid.onAction → runAction เดิม (fail-soft toast ในนั้น)
        tv.onGridResize = { c, r ->
            s.historyGen++ // tmux/08: engine.resize (reflow scrollback) เกิดที่ view ก่อน callback นี้ — anchor เก่า invalid
            // round 23 T5 permanent diagnostic: grid vs pty on every resize — a real device can settle
            // the field hypothesis "pty was told cols > grid" (tmux SIGWINCH race) from `adb logcat -s AtermResize`
            Log.i("AtermResize", "native grid ${c}x${r} pty ${s.cols}x${s.rows}")
            s.cols = c; s.rows = r
            s.controller.resize(c, r)
            s.stripHost?.resize(c, r) // tmux/09: control client ไม่เห็น PTY resize — ต้องบอก -C เอง (spike fact 13)
            runOnUiThread {
                // review fix (task 7): TabInfo.cols/rows + header "name (W×H)" เป็น snapshot —
                // ทุก writer ของ s.cols/s.rows ต้อง refreshTabs ด้วย (resize ไม่ใช่ hot-path)
                refreshTabs()
                if (s === activePane()) renderActiveStatus()
            }
        }
        holder[0] = s
        s.pageReady = true // ไม่มี page load — พร้อม connect ได้ทันที (pendingConnect จะ flush เอง)
        tv.post {
            val tab = tabOf(s)
            if (s.profile == null && tab != null && tab.panes.size == 1 &&
                manager.size() == 1 && activePane() === s
            ) tv.postDelayed({ connectUi.showProfileList() }, 400) // R5: self-guard ผ่าน showGuarded เหมือนฝั่ง webview
        }
        return s
    }

    /** lookup scheme เดียวทุก path (paletteFor / schemeFor / colorSchemeJson ต้องตรงกัน — ห้ามหลุดทางใดทางหนึ่ง) */
    private fun schemeForProfile(p: Profile?): Scheme =
        settings.schemes.firstOrNull { it.name == (p?.colorScheme ?: "Campbell") }
            ?: Scheme(name = "Campbell")

    /** palette จาก settings (lookup เดียวกับ colorSchemeJson ของ bridge — ห้ามหลุดกันสองทาง) */
    private fun paletteFor(p: Profile?): Palette = Palette.fromScheme(schemeForProfile(p))

    /** size view ปัจจุบัน (sp→px) — path native อย่างเดียว */
    private fun configureNative(s: TerminalSession, fontFace: String?) {
        val tv = s.view as? TerminalView ?: return
        tv.copyOnSelect = settings.copyOnSelect // ≡ Droid.copyOnSelect() ที่ JS ถามต่อ gesture — native อ่านตอน configure
        tv.preeditEnabled = settings.preeditEnabled // T5 kill switch: false = IME path เดิม byte-for-byte
        tv.imeStrict = ImeSuggestions.strictNow(settings.imeSuggestions, hwKeyboardPresent()) // HW 11-05 (⌨️ ใน ⋮)
        // view เห็น InputConnection = รู้ว่า IME ยัง compose/เติมคำอยู่ → รายงานมา counted ที่นี่ที่เดียว
        tv.onImeAutocomplete = { kind, text -> noteImeAutocomplete(kind, text) }
        // hw-backlog/09: อักขระทาง soft keyevent ไม่ผ่าน commitText = เงียบแล้วนับ log ↔ จอ ไม่ตรง
        // เกณฑ์ (09): พิมพ์ ไก่ → บรรทัด feed รวม ≡ 3 codepoints; hex อย่างเดียว ห้ามมีตัวอักษร (log copy ได้)
        tv.onImeKeyFeed = { cp -> imeLog("imeKey feed len=1 code=0x%04x".format(cp)) }
        tv.onImeTrace = { d -> imeLog("imeSug $d") } // hw-backlog/10: preedit lifecycle (commit-in-composition/finish/preempt/flush-raw/open/close) — detail สร้างที่ view ไม่มีเนื้อหา text; ห้าม throttle (11-11: judgment lines ต้องรอด 500ms window)
        tv.palette = paletteFor(s.profile)
        tv.configure(s.fontSize * resources.displayMetrics.scaledDensity, fontFace)
        // T6 HUD ≡ Droid.findStatus (status strip เดียวกับ webview path; bar = overlay ของ wrapper)
        tv.onFindStatus = { q, i, n ->
            runOnUiThread {
                if (q == null) renderActiveStatus()
                else setStatus("⌕ $q  $i/$n", 0xFF9A9A9A.toInt())
            }
        }
        // T7 HUD ≡ Droid.onMarkMode (ข้อความเดียวกับ JS bridge) + markOn สำหรับ routeKey divert (D6)
        tv.onMarkMode = { active ->
            if (active) markOn.add(s) else markOn.remove(s)
            runOnUiThread {
                if (s === activePane()) {
                    if (active) setStatus("⌖ MARK MODE — ↑↓←→ select, ENTER copy, ESC exit", PANE_FOCUS)
                    else renderActiveStatus()
                }
            }
        }
    }

    // ---------------- find bar (T6 native ≡ aterm-find.js overlay — input/Aa/▲/▼/✕) ----------------

    /** ≡ AtermFind.open(): เปิดซ้ำ = focus ซ้ำ + recompute (ไม่ปิด — close = ✕/ESC เดียวกับ JS) */
    private fun openFind(tv: TerminalView) {
        val wrapper = tv.parent as? FrameLayout ?: return
        (wrapper.findViewWithTag<View>("aterm-find"))?.let {
            it.findViewWithTag<EditText>("aterm-find-input")?.let { e ->
                e.requestFocus()
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(e, InputMethodManager.SHOW_IMPLICIT)
                if (tv.finder.query.isNotEmpty()) tv.findQuery(tv.finder.query)
            }
            return
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF1F1F1F.toInt())
            setPadding(dp(6), dp(4), dp(6), dp(4))
            tag = "aterm-find"
        }
        val input = EditText(this).apply {
            hint = "find…"
            textSize = 14f
            typeface = android.graphics.Typeface.MONOSPACE
            setBackgroundColor(0xFF0C0C0C.toInt())
            setTextColor(0xFFE6E6E6.toInt())
            setHintTextColor(0xFF777777.toInt())
            isSingleLine = true
            tag = "aterm-find-input"
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, _, _ -> tv.findNext(); true } // Enter = findNext (≡ keydown Enter ฝั่ง JS — shift+Enter ไม่มีบน IME mobile, มี ▼/▲)
            setOnKeyListener { _, keyCode, ev ->
                if (keyCode == KeyEvent.KEYCODE_ESCAPE && ev.action == KeyEvent.ACTION_DOWN) {
                    wrapper.removeView(bar); tv.closeFind(); tv.requestFocus(); true
                } else false
            }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) { tv.findQuery(s?.toString() ?: "") } // ≡ JS input listener → recompute(true)
        })
        bar.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        var caseOn = false
        val caseBtn = TextView(this).apply {
            text = "Aa"; setTextColor(0xFFDDDDDD.toInt()); textSize = 14f
            setBackgroundColor(0xFF333333.toInt()); setPadding(dp(10), dp(6), dp(10), dp(6))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) }
            layoutParams = lp
            setOnClickListener {
                caseOn = !caseOn
                setBackgroundColor(if (caseOn) 0xFF0037DA.toInt() else 0xFF333333.toInt()) // ≡ .af-on
                tv.finder.caseSensitive = caseOn
                tv.findQuery(input.text.toString()) // ≡ recompute(true)
            }
        }
        bar.addView(caseBtn)
        for ((label, act) in listOf("▲" to { tv.findPrev() }, "▼" to { tv.findNext() }, "✕" to {
            wrapper.removeView(bar); tv.closeFind(); tv.requestFocus() // ≡ close() + term.focus()
        })) {
            bar.addView(TextView(this).apply {
                text = label; setTextColor(0xFFDDDDDD.toInt()); textSize = 14f
                setBackgroundColor(0xFF333333.toInt()); setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) }
                setOnClickListener { act() }
            })
        }
        wrapper.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        input.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        if (tv.finder.query.isNotEmpty()) tv.findQuery(tv.finder.query) // ≡ open(): if (query) recompute(true) — เปิดซ้ำ retains query (JS ไม่ล้าง)
    }

    /** PaneLru ไม่ thread-safe — evalJs/bridge อาจมาจาก io thread เลย pull กลับ main ก่อน touch */
    private fun lruTouch(s: TerminalSession) {
        if (Looper.myLooper() == Looper.getMainLooper()) lru.touch(s) else root.post { lru.touch(s) }
    }

    /**
     * round 7 (D6): keysbar byte bypass DOM จึงไม่ผ่าน custom key handler —
     * pane ที่ markMode on อยู่ = divert ทุก byte ให้ JS ตัดสิน (match = move/copy/exit, unmatched = exit แล้วส่งกลับ)
     * routeKey คืนทางเดิมเมื่อ mode ปิด — ExtraKeysBar/MiniKeysBar internals ไม่โดนแตะ (seam lambda เดิม)
     */
    private fun routeKey(key: String) {
        // tmux/08b H1: overlay เปิดอยู่ = read-only — bytes จาก bar (⌃C, arrows, tmux keys) และ
        // "app:paste" ห้ามแตะ shell (guard เดียวกับ ⌨ — gate test: OverlayInputGuardTest)
        if (overlayHoldsInput()) return
        // ADR 0002 task 4: ปุ่ม app-kind ของ bar = sentinel "app:<id>" — ต้องเบรก *ก่อน* mods.transform
        // (transform fail-soft กับ multi-char = "app:paste" จะถูกพิมพ์ลง PTY ตรง ๆ ถ้าหลุดผ่าน)
        if (key.startsWith(ExtraKeysBar.APP_ACTION_PREFIX)) {
            when (key.removePrefix(ExtraKeysBar.APP_ACTION_PREFIX)) {
                "paste" -> pasteNow(fromClipboard = true)
                else -> Unit // id อื่น/อนาคต = silent, ห้ามแตะ PTY (bar ส่ง raw, behavior เป็นของฝั่ง app)
            }
            return
        }
        val s = activePane() ?: return
        // round 21: modifier (CTRL/⇧ ค้างหรือ latch) แปลงทุก byte จาก bar — funnel เดียวกับที่ Gboard ใช้
        val t = tmuxPrefix.transform(mods.transform(key)) // tmux/05: pending buffer ครอบ mods (ลำดับตายตัว: C-b C-d = 0x02 0x04)
        val tv = if (markOn.contains(s)) s.view as? TerminalView else null
        if (tv != null) {
            // native (T7): state = MarkStateMachine ใน view — unmatched = view exit(clear) เอง (onMarkMode ถอด markOn) แล้วเรากลับ path write
            if (!tv.markKey(t)) s.controller.write(t)
        } else if (markOn.contains(s)) {
            s.js("window.Aterm && Aterm.markKey(${JSONObject.quote(t)});")
        } else s.controller.write(t)
    }

    /** grammar/merge/validate อยู่ core ทั้งหมด (D1) — warning ลง log แค่ fail-soft; ตารางถูก push ทุก WebView */
    private fun rebuildKeybindings() {
        val r = KeybindingResolver.resolve(settings)
        r.warnings.forEach { android.util.Log.d("ATermKeys", it) }
        keyTableJson = r.table.toJsJson()
        keyTable = r.table
        for (id in manager.ids()) {
            val tab = manager.get(id) ?: continue
            for (p in tab.panes) if (p.pageReady) {
                (p.view as? TerminalView)?.keymap = r.table // T4: native path — ตารางเดียวกับการ push JS
                p.js("window.AtermKeys && AtermKeys.setTable(${JSONObject.quote(keyTableJson)});")
            }
        }
    }

    private fun openTab(): TerminalSession {
        val tab = TerminalTab<TerminalSession>(0L)   // model id ไม่ใช้ — key จริงคือ SessionManager id
        val s = createSession()
        tab.split(s)
        manager.open(tab).forEach { disposeEvictedTab(it) } // tab-cap 4 = double guard (pane cap ยิงก่อนเสมอ)
        val tid = manager.activeId
        tabViews[tid] = buildTabViews(tid)
        attachPane(tid, s)
        lru.add(s)
        evictPanes()
        showActive()
        scheduleSnapshotWrite() // T4: โครง tab เปลี่ยน
        return s
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildTabViews(tabId: Long): TabViews {
        val c = LinearLayout(this)
        val w0 = FrameLayout(this).apply {
            setBackgroundColor(0xFF0C0C0C.toInt())
            layoutParams = LinearLayout.LayoutParams(-1, -1, 1f)
        }
        val w1 = FrameLayout(this).apply {
            setBackgroundColor(0xFF0C0C0C.toInt())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -1, 1f)
        }
        val dv = View(this).apply {
            setBackgroundColor(0xFF3F3F46.toInt())
            visibility = View.GONE
            // drag = resizePane (WT); divider เป็น View ของตัวเอง ไม่ทับ WebView → gesture ไม่ชน long-press copy
            setOnTouchListener { _, e -> onDividerTouch(tabId, e) }
        }
        c.addView(w0); c.addView(dv); c.addView(w1)
        termContainer.addView(c, FrameLayout.LayoutParams(-1, -1))
        return TabViews(c, w0, dv, w1)
    }

    /** place WebView ลง wrapper ที่ว่าง (slot) ครั้งเดียว — จากนี้ไปไม่ย้ายอีก */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachPane(tabId: Long, s: TerminalSession) {
        val tv = tabViews[tabId] ?: return
        // slot แรกที่ว่าง = pane แรกได้อันดับซ้าย/บน (WT); กรณีสวนทาง: ปิด pane 0 แล้ว slot 0 ว่าง =
        // pane ใหม่จากการ split ครั้งถัดไปกลับเข้าซ้ายเสมอ (pane เดิมค้าง w1 ขวา — ไม่ re-parent)
        val slot = if (tv.slots[0] == null) 0 else 1
        tv.slots[slot] = s
        val wrapper = if (slot == 0) tv.w0 else tv.w1
        // WebView VISIBLE เสมอ — การซ่อนระดับ "ทั้ง container" เท่านั้น (container INVISIBLE = subtree
        // ยัง layout → tab ซ่อนยัง fit ตอน rotate ตาม C11); round 5 bug: showActive เดิมลืม set ตัวนี้
        // กลับจาก INVISIBLE ของ createSession = terminal ไม่ draw เลย (จับด้วย CDP visible:false)
        s.view.visibility = View.VISIBLE
        val m = dp(2)
        wrapper.addView(s.view, FrameLayout.LayoutParams(-1, -1).apply { setMargins(m, m, m, m) })
        attachPaneTouch(s)
    }

    private fun attachPaneTouch(s: TerminalSession) {
        s.view.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) onPaneTouch(s)
            false   // return false = view ได้ event เต็ม (long-press copy / mouse round 3–4 คงเดิม)
        }
    }

    /** tap = ย้าย pane focus (WT moveFocus ด้วย pointer) — ไม่ consume event */
    private fun onPaneTouch(s: TerminalSession) {
        val tid = tabIdOf(s) ?: return
        val tab = manager.get(tid) ?: return
        val idx = tab.indexOf(s)
        if (idx < 0) return
        android.util.Log.d("ATermTouch", "pane DOWN tab=$tid idx=$idx")   // device-gate E5 (drag vs focus)
        tab.setFocused(idx)
        lru.touch(s)
        applyPaneVisuals(tid)
        focusTerminal(s)
        renderActiveStatus()
        refreshTabs() // parked (v): chrome/bar อ่าน scheme จาก pane focused — in-tab focus เปลี่ยนต้องตามด้วย (single writer เดิม)
        scheduleSnapshotWrite() // T4: focused pane เปลี่ยน = snapshot ต้องตาม
    }

    /** จุดเดียวที่เขียน orientation/weights/visibility — divider drag ก็เข้ามาทางนี้ (WT resizePane) */
    private fun applyLayout(tabId: Long) {
        val tv = tabViews[tabId] ?: return
        val tab = manager.get(tabId) ?: return
        val hor = tab.orientation == SplitOrientation.HORIZONTAL
        val occ0 = tv.slots[0] != null
        val occ1 = tv.slots[1] != null
        val two = occ0 && occ1
        // modify LayoutParams เดิม (ไม่ replace object): drag ยิงทุก MOVE — same-orientation = แตะ weight อย่างเดียว
        val sizeChanged = tv.appliedHor != hor
        if (sizeChanged) {
            tv.appliedHor = hor
            tv.container.orientation = if (hor) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        }
        tv.w0.visibility = if (occ0) View.VISIBLE else View.GONE
        tv.w1.visibility = if (occ1) View.VISIBLE else View.GONE
        tv.divider.visibility = if (two) View.VISIBLE else View.GONE
        val d = dp(12)
        val dp0 = tv.divider.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(-1, -1).also { tv.divider.layoutParams = it }
        if (sizeChanged || dp0.width != (if (hor) d else -1)) {
            dp0.width = if (hor) d else -1
            dp0.height = if (hor) -1 else d
        }
        // weight = fraction ต่อ pane (clamp 0.25–0.75 อยู่ใน model) — WebView เล็กลง → fit() → onResize เอง
        val p0 = tv.w0.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(-1, -1, 1f).also { tv.w0.layoutParams = it }
        val p1 = tv.w1.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(-1, -1, 1f).also { tv.w1.layoutParams = it }
        if (sizeChanged) {
            p0.width = if (hor) 0 else -1; p0.height = if (hor) -1 else 0
            p1.width = if (hor) 0 else -1; p1.height = if (hor) -1 else 0
        }
        val w0 = if (occ0) (if (two) tab.fraction else 1f) else 0f
        val w1 = if (occ1) (if (two) 1f - tab.fraction else 1f) else 0f
        if (p0.weight != w0 || p1.weight != w1 || sizeChanged) {
            p0.weight = w0
            p1.weight = w1
            tv.container.requestLayout()
        }
    }

    /** pane focused = สี wrapper โผล่ผ่าน margin 2dp ของ WebView (กรอบ accent สไตล์ WT, 0 การแก้ JS) */
    private fun applyPaneVisuals(tabId: Long) {
        val tv = tabViews[tabId] ?: return
        val tab = manager.get(tabId) ?: return
        val two = tab.panes.size == 2
        val foc = tab.focusedPane()
        tv.w0.setBackgroundColor(if (two && tv.slots[0] === foc) PANE_FOCUS else 0xFF0C0C0C.toInt())
        tv.w1.setBackgroundColor(if (two && tv.slots[1] === foc) PANE_FOCUS else 0xFF0C0C0C.toInt())
    }

    private fun onDividerTouch(tabId: Long, e: MotionEvent): Boolean {
        val tv = tabViews[tabId] ?: return false
        val tab = manager.get(tabId) ?: return false
        if (tab.panes.size < 2) return false
        val hor = tab.orientation == SplitOrientation.HORIZONTAL
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragFrac0 = tab.fraction
                dragAxis0 = if (hor) e.rawX else e.rawY
                android.util.Log.d("ATermTouch", "divider DOWN tab=$tabId f=$dragFrac0")   // device-gate E5
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val total = (if (hor) tv.container.width else tv.container.height).coerceAtLeast(1)
                val cur = if (hor) e.rawX else e.rawY
                tab.setFraction(dragFrac0 + (cur - dragAxis0) / total)
                // device-gate E5: log ทุก ~10 MOVE กัน spam — ดู end fraction
                if ((cur - dragAxis0).toInt() % 120 == 0)
                    android.util.Log.d("ATermTouch", "divider MOVE f=${tab.fraction} total=$total")
                applyLayout(tabId)
                return true
            }
            else -> {
                scheduleSnapshotWrite() // T4: divider settle = fraction เปลี่ยน (เขียนเฉพาะตอนจบ gesture)
                return true             // UP/CANCEL: เก็บ gesture ไว้กับ divider
            }
        }
    }

    /** memory valve ตัวเดียวของ app: victim = inactive นานสุด นอกเสียจากเป็น focused pane ของ tab ที่มองอยู่ */
    private fun evictPanes() {
        val guard = activePane()
        val out = lru.evict(if (guard != null) setOf(guard) else emptySet())
        for (s in out) {
            val tid = tabIdOf(s)
            if (tid != null) removePane(tid, s)
            else { lru.remove(s); disposeSession(s) }   // shouldn't happen — fallback กัน leak
        }
        if (out.isNotEmpty()) showActive()
    }

    /** ปิด pane หนึ่งตัว (ยังมีใน model) — tab ว่างเปล่า = ปิดทั้ง tab */
    private fun removePane(tabId: Long, s: TerminalSession) {
        val tv = tabViews[tabId] ?: return
        val tab = manager.get(tabId) ?: return
        val slot = tv.slots.indexOfFirst { it === s }
        val idx = tab.indexOf(s)
        if (slot < 0 || idx < 0) return
        tv.slots[slot] = null
        tab.closePane(idx)
        lru.remove(s)
        disposeSession(s)   // disposeSession removeView จาก wrapper ให้เอง
        if (tab.panes.isEmpty()) {
            closeTab(tabId)
        } else {
            applyLayout(tabId); applyPaneVisuals(tabId)
            if (tabId == manager.activeId) {
                activePane()?.let { focusFollowIme(it) }
                renderActiveStatus()
            }
            refreshTabs()
        }
        scheduleSnapshotWrite() // T4: pane หาย (closeTab branch ด้านในเขียนซ้ำเอง — debounce รวมรอบ)
    }

    /** closeOtherPanes (WT): เก็บเฉพาะ focused — model เด็ดก่อน แล้วเราเก็บกวาด view/lru */
    private fun closeOtherPanes(tab: TerminalTab<TerminalSession>) {
        val tid = manager.activeId
        tab.closeOthers().forEach { s ->
            val tv = tabViews[tid] ?: return@forEach
            val slot = tv.slots.indexOfFirst { it === s }
            if (slot >= 0) tv.slots[slot] = null
            lru.remove(s)
            disposeSession(s)
        }
        showActive()
        scheduleSnapshotWrite() // T4: closeOtherPanes = โครง pane เปลี่ยน
    }

    /**
     * WT splitPane + splitMode "duplicate": copy profile ของ pane focused ลง pane ใหม่
     * pane ต้นทางยังว่าง = เปิด dialog — pane ใหม่มัน focus อยู่แล้ว connectProfile จะลงถูกตัว
     */
    private fun splitPane(o: SplitOrientation) {
        val tab = activeTab() ?: return
        splitPaneWith(o, tab.focusedPane()?.profile)
    }

    /**
     * T4 (round 13): splitPane ที่ระบุ profile เป้าหมายเองได้ (restore = ไม่ต้อง duplicate จาก source)
     * p = null + tab ว่าง = เปิด dialog (ความเดิม round 5)
     */
    private fun splitPaneWith(o: SplitOrientation, p: Profile?, autoConnect: Boolean = true) {
        val tab = activeTab() ?: return
        val tabId = manager.activeId
        if (tab.panes.size >= TerminalTab.MAX_PANES) return
        tab.setOrientation(o)
        val s2 = createSession()
        if (p != null) s2.profile = p // attach ทันที = profile-list boot dialog self-suppress
        tab.split(s2)
        lru.add(s2)
        attachPane(tabId, s2)
        evictPanes()
        showActive()
        scheduleSnapshotWrite()
        // autoConnect=false = caller (restore) จัด dial เอง ผ่าน admission rule — ห้าม dial ข้าม gate
        if (p != null && autoConnect) startConnect(s2, p, interactive = false)
        else if (p == null) connectUi.showProfileList()
    }

    /** long-press pill → เมนู (trigger ที่ user เคาะ); ชื่อทุกข้อ trace WT schema (Panes.kt) */
    private fun showPaneMenu(tabId: Long) {
        closeImeForMenus() // task 10 menu policy — pane menu ก็เป็น dialog (IME ปิดก่อน, ห้ามทับเมนู)
        if (manager.get(tabId) == null) return
        switchTab(tabId)                        // สลับไป tab ที่ user ชี้ก่อน แล้วค่อยออกคำสั่งกับมัน
        val tab = activeTab() ?: return
        val two = tab.panes.size == 2
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (!two) {
            items += "⇄  Split right" to { splitPane(SplitOrientation.HORIZONTAL) }
            items += "⇅  Split down" to { splitPane(SplitOrientation.VERTICAL) }
        } else {
            items += "Close other panes" to { closeOtherPanes(tab) }
        }
        // round 7: mobile substitute ของ chord — เป้าหมายคือ pane ที่ focus ใน tab นี้ (terminal-target execute ใน JS)
        items += "⌕  Find" to {
            val s = activePane()
            if (s?.native == true) (s.view as? TerminalView)?.let { openFind(it) } // T6 native path
            else s?.js("window.AtermFind && AtermFind.open({});")
        }
        items += "⌖  MARK MODE  (markMode)" to {
            val s = activePane()
            if (s?.native == true) (s.view as? TerminalView)?.toggleMark() // T7 native path
            else s?.js("window.AtermKeys && AtermKeys.toggle();")
        }
        // tmux/06: touch choose-tree — ซ่อน entry เมื่อ backend ไม่มี tmux (capability จาก 02: null = fail-soft)
        if (activePane()?.controller?.activeBackend?.tmuxCapabilities != null) {
            items += "≣  tmux sessions…" to { activePane()?.let { tmuxBrowserUi.open(it) } }
        }
        // review fix (task 7): single-tab ไม่มี long-press บน status text แล้ว — "stop auto-reconnect"
        // ของ strip เดิมจึงมาเป็น item เฉพาะตอน pane นี้กำลัง countdown (body เดียวกับ statusLongPress)
        val foc = tab.focusedPane()
        if (foc != null && foc.reconnectJob?.isActive == true) {
            items += "⏹  Stop reconnect" to { statusLongPress() }
        }
        items += "Close tab" to { closeTab(tabId) }
        // task 7: header line "name (146×36)" — ข้อมูล grid ที่ strip เดิมแสดง ย้ายมาอยู่ตรงนี้
        val grid = if (foc != null && foc.cols > 0 && foc.rows > 0) " (${foc.cols}×${foc.rows})" else ""
        android.app.AlertDialog.Builder(this)
            .setTitle("${foc?.profile?.name ?: "new tab"}$grid")
            .setItems(items.map { it.first }.toTypedArray()) { d, w -> d.dismiss(); items[w].second() }
            .showGuarded(this)
    }

    private fun switchTab(id: Long) {
        if (manager.switchTo(id)) {
            showActive()
            activePane()?.let { lru.touch(it) }
            scheduleSnapshotWrite() // T4: focused tab เปลี่ยน
        }
        refreshTabs()
    }

    private fun closeTab(id: Long) {
        val tab = manager.close(id) ?: return
        tabViews.remove(id)?.let { tv ->
            runCatching { (tv.container.parent as? ViewGroup)?.removeView(tv.container) }
            for (p in tv.slots) p?.let { lru.remove(it); disposeSession(it) }
        }
        if (manager.size() == 0) {
            // ปิด tab สุดท้าย = กลับ idle — อย่าเรียก showProfileList ตรง ๆ:
            // blank tab ใหม่จะ auto-เปิด dialog เองที่ onPageFinished (เรียกซ้ำ = dialog เด้งสองรอบ — round 4 bug)
            openTab()
        } else showActive()
        refreshTabs()
        scheduleSnapshotWrite() // T4: โครง tab เปลี่ยน
    }

    /** tab ที่ manager.open evict มา (entry หายจาก manager แล้ว) — หา TabViews ผ่าน identity ของ pane */
    private fun disposeEvictedTab(tab: TerminalTab<TerminalSession>) {
        val key = tabViews.entries.firstOrNull { e ->
            e.value.slots.any { it != null && tab.panes.contains(it) }
        }?.key ?: return
        tabViews.remove(key)?.let { tv ->
            runCatching { (tv.container.parent as? ViewGroup)?.removeView(tv.container) }
            for (p in tv.slots) p?.let { lru.remove(it); disposeSession(it) }
        }
    }

    private fun disposeSession(s: TerminalSession) {
        cancelReconnect(s) // T3: คิว dial ห้ามรอดไป connect pane ที่ตายแล้ว
        cancelAlertWatch(s) // tmux/07: waiter ของ pane ตายพร้อม pane
        runCatching { (s.view.parent as? ViewGroup)?.removeView(s.view) }
        markOn.remove(s)   // round 7: pane ตายตอน markMode on = อย่าค้าง set (กัน routeKey ส่งเข้า WebView ที่ destroy)
        s.controller.close()
        s.webView?.destroy() // native view = TerminalView (ไม่มี destroy contract — detach จาก tree พอ)
    }

    /** สลับ container ทั้ง tab ด้วย visibility (ไม่ re-parent — กัน InputConnection หลุดตาม round 4) */
    private fun showActive() {
        mods.clearLatches() // round 21: latch ของ pane เก่าหมดความหมายเมื่อ layout/scope เปลี่ยน (กัน ✓ ค้างต่าง pane)
        tmuxPrefix.disarm() // tmux/05: Q5 — สลับ tab/pane = pending ยกเลิก (นิ้วตามไปกดที่ pane ใหม่ไม่ได้)
        for (id in manager.ids()) {
            val tv = tabViews[id] ?: continue
            tv.container.visibility = if (id == manager.activeId) View.VISIBLE else View.INVISIBLE
            applyLayout(id)
            applyPaneVisuals(id)
        }
        activePane()?.let { focusFollowIme(it) }
        renderActiveStatus()
        refreshTabs()
        updateTmuxBar() // tmux/05: profile ของ pane ใหม่อาจเปิด/ปิด mode (bar snapshot เปลี่ยนทันที)
    }

    /**
     * ticket tmux/04: จุดเดียวที่รับ title จาก terminal (webview = Droid.onTerminalTitle, native = engine.onOsc)
     * trailing debounce 500ms ต่อ pane: tmux prompt ยิง OSC ถี่ → chrome refresh ≤1 ครั้ง/window, ค่าล่าสุดชนะ
     */
    private val titleHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private fun noteTerminalTitle(s: TerminalSession, raw: String) {
        // offer+arm อยู่ใน lock เดียวกับ pending (gate) — flag กลางๆ ข้าม thread ไม่ได้ (review 11-05: bridge thread เขียน / main ล้าง = race)
        if (!s.titleGate.offer(raw)) return
        if (!s.titleGate.arm()) return
        titleHandler.postDelayed({
            s.titleGate.disarm() // disarm ก่อน flush: offer ที่คาบเกี่ยวต้อง schedule ตัวเองได้ (ไม่งั้น pending ติด)
            if (s.titleGate.flush()) {
                refreshTabs()
                if (s === activePane()) renderActiveStatus()
            }
        }, TITLE_DEBOUNCE_MS)
    }

    // ---------- ticket tmux/05: prefix-pending (client-side buffer — ไม่เคยมี byte ค้างใน PTY) ----------

    /** profile.tmuxKeys = ปิด/เปิดทั้ง bar mode; tmuxPrefix "C-a" = override byte (invalid ที่ form แล้ว = sampai ตรงนี้ไม่ได้) */
    private fun tmuxPrefixByte(p: Profile?): Byte =
        TmuxPrefixState.parseSpec(p?.tmuxPrefix) ?: TmuxPrefixState.DEFAULT_PREFIX

    /** push สถานะลง bar — เรียกเมื่อ focus pane เปลี่ยน / pending transition / dial ใหม่ (bar re-compose แถวจาก snapshot นี้) */
    private fun updateTmuxBar() {
        if (!this::keysBar.isInitialized) return // timeline ตอน onCreate (กัน callback ก่อน bar เกิด)
        val p = activePane()?.profile
        val on = p?.tmuxKeys == true
        if (!on) {
            keysBar.setTmux(null)
            return
        }
        val b = tmuxPrefixByte(p)
        tmuxPrefix.setPrefix(b)
        keysBar.setTmux(
            TmuxBarState(
                prefixLabel = "C-" + ('a' + (b - 1)),
                armed = tmuxPrefix.isArmed(),
                onPrefixTap = { onTmuxPrefixTap() },
                commands = TmuxPreset.quickKeys,
                onCommand = { q -> onTmuxCommand(q) },
            )
        )
    }

    /** tap = armed (ยังไม่ส่ง byte) / tap ซ้ำขณะ pending = literal `C-b C-b` ≡ tmux semantics */
    private fun onTmuxPrefixTap() {
        if (activePane() == null) return
        if (tmuxPrefix.isArmed()) {
            routeKey(tmuxPrefix.tapWhileArmed())
            return
        }
        val tok = tmuxPrefix.arm()
        tmuxHandler.postDelayed({ tmuxPrefix.onTimeout(tok) }, TMUX_PENDING_MS)
    }

    /** quick-key tap = ขอ prefix จาก state (null = race หลัง timeout — หายเงียบ, ห้ามหลุด byte) */
    private fun onTmuxCommand(q: TmuxPreset.QuickKey) {
        val pre = tmuxPrefix.beginCommand() ?: return
        routeKey(pre + q.afterPrefix)
    }

    private fun refreshTabs() {
        syncStripFocus() // tmux/09: focus เปลี่ยน (tab/pane/split) = ย้าย control session — refreshTabs คือ choke point เดียวที่ทุก path วิ่งผ่าน
        tabSnap = manager.ids().mapNotNull { id ->
            val tab = manager.get(id) ?: return@mapNotNull null
            val foc = tab.focusedPane()
            val states = tab.panes.map { it.controller.state }
            TabInfo(
                id = id,
                // ticket tmux/04: title ที่ terminal ส่ง (OSC 0/2 ผ่าน gate debounced) ชนะ profile — ≡ desktop terminal
                title = foc?.titleGate?.title ?: foc?.profile?.tabTitle ?: foc?.profile?.name ?: "new tab",
                // pill = state รวมทั้ง tab: pane หลัง connect อยู่ก็เห็นเขียว (dot ของ tab ไม่ใช่ของ focused pane)
                state = when {
                    SessionController.State.CONNECTED in states -> SessionController.State.CONNECTED
                    SessionController.State.CONNECTING in states -> SessionController.State.CONNECTING
                    else -> foc?.controller?.state ?: SessionController.State.IDLE
                },
                error = tab.panes.any { it.error != null },
                // task 7: grid ของ pane focused → long-press header "name (146×36)" (webview: onResize,
                // native: onGridResize เป็นผู้เขียน s.cols/rows — data flow เดียวกับ strip เดิม)
                cols = foc?.cols ?: 0,
                rows = foc?.rows ?: 0,
            )
        }
        activeTabId = manager.activeId
        // task 7: input ของเมนู ∨/⋮ เขียนรอบเดียวกัน (toggle/save/delete ล้วนผ่าน refreshTabs — single writer)
        // parked (n): filter ผ่าน Settings.visibleProfiles() แหล่งเดียวกับ ConnectUi (ห้าม filterNot ซ้ำที่นี่)
        val visible = settings.visibleProfiles()
        // task 9: chrome ตาม scheme ของ pane active — lookup เดียว paletteFor (ห้าม path ที่สอง, ดู KDoc มัน);
        // คำนวณตรงนี้ครั้งเดียวต่อ snapshot ไม่ใช่ตอน recompose (statusText recompose ทั้งแถบ ~1 Hz)
        val pal = paletteFor(activePane()?.profile)
        barSnap = TopBarSnapshot(
            profiles = visible.map { it.name ?: it.guid ?: "?" },
            activeProfile = activePane()?.profile?.name,
            keepCpuAwake = settings.keepCpuAwake,
            engine = settings.engine,
            updateChecks = settings.updateChecks,
            imeSuggestions = settings.imeSuggestions,
            historyAvailable = activePane()?.historySource != null, // 08b (single writer เดียวกับ snapshot เดิม)
            chrome = ChromePalette.from(pal.defaultBg, pal.defaultFg),
        )
        // 08b: tab สลับ/ปิด = overlay (ของ pane เก่า) ต้องปิดตาม — กันดู history ผิด pane
        if (historyOverlay != null && historyOverlaySession?.let { tabIdOf(it) } != manager.activeId) closeHistoryOverlay()
        applyChrome(barSnap.chrome)
        window.decorView.keepScreenOn = tabViews.values.any { tv ->
            tv.slots.any { it?.controller?.state == SessionController.State.CONNECTED }
        }
        syncKeepAlive()
    }

    /** bg ที่ root/tabBar ทาไว้แล้ว (Unspecified = ยังไม่เคย) — กัน invalidate ทั้ง window ฟรี ๆ ดู [applyChrome] */
    private var chromeBgApplied = Color.Unspecified

    /**
     * task 9: ดัน chrome เข้า view ที่ Compose access ไม่ถึง — root (เนื้อรอบ ๆ/ใต้ bar) + ตัว ComposeView
     * เอง (padding area) + Keys Bar; barBg ≡ terminal bg ทำให้แถบละลายนี่งกับขอบ pane (anchor เดียวที่เป๊ะ)
     * ผู้เรียกเดียว = refreshTabs (single writer ของ snapshot — ทุก path สลับ tab/save/reload ผ่านที่นี่)
     */
    private fun applyChrome(c: ChromeColors) {
        // perf 11-04: View.setBackgroundColor = setBackground(...) → requestLayout + invalidate ทั้ง window
        // = ปลุก native onDraw ทั้ง grid; refreshTabs วิ่งทุก ACTION_DOWN ใน pane และทุก step ของ resize
        // (rotate/IME slide/divider drag) แต่สีมักเท่าเดิม → ทาเฉพาะตอนสีเปลี่ยนจริง (≡ guard ใน ExtraKeysBar.setChrome)
        if (chromeBgApplied != c.barBg) {
            chromeBgApplied = c.barBg
            val bg = c.barBg.toArgb()
            root.setBackgroundColor(bg)
            tabBar.setBackgroundColor(bg)
        }
        keysBar.setChrome(c) // self-guard ข้างใน (paint ของปุ่ม)
    }

    private fun syncKeepAlive() {
        val panes = tabViews.values.flatMap { it.slots.filterNotNull() }.filter { it.profile?.type != "echo" }
        val state = { w: SessionController.State -> panes.count { it.controller.state == w } }
        val decision = KeepAlivePolicy.decide(
            connected = state(SessionController.State.CONNECTED),
            connecting = state(SessionController.State.CONNECTING),
            // ไม่ดู reconnectJob: ระหว่าง probe มันเป็น null ทั้งที่ยัง reconnect อยู่ ถ้า service หยุดตรงนั้นจะเริ่มใหม่จาก background ไม่ได้
            reconnecting = panes.count {
                it.controller.state == SessionController.State.DISCONNECTED && it.error == null &&
                    !it.reconnect.stoppedByUser && isRetryable(it)
            },
            keepCpuAwake = settings.keepCpuAwake,
        )
        SessionKeepAliveService.sync(this, decision, lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
        if (decision.run) askNotificationPermissionOnce()
    }

    /** ไม่อนุญาตก็ยังใช้งานได้ แค่ไม่เห็น notification จึงถามครั้งเดียวแล้วไม่รบกวนอีก */
    private fun askNotificationPermissionOnce() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        val prefs = getSharedPreferences("ui", Context.MODE_PRIVATE)
        if (prefs.getBoolean("asked_notifications", false)) return
        prefs.edit().putBoolean("asked_notifications", true).apply()
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
    }

    /** round 18: สลับ renderer สำหรับ pane ใหม่ (engine ถูกอ่านตอนสร้าง pane — tab เดิมไม่ย้าย) */
    internal fun toggleEngine() {
        settings = settings.copy(engine = RendererToggle.next(settings.engine))
        persistSettings()
        refreshTabs() // task 7: label "Renderer: …" ใน ⋮ อ่านจาก barSnap
        toast(if (settings.engine == "native") "New panes use the native engine" else "New panes use WebView")
    }

    internal fun toggleKeepCpuAwake() {
        settings = settings.copy(keepCpuAwake = !settings.keepCpuAwake)
        persistSettings()
        syncKeepAlive()
        refreshTabs() // task 7: label "Keep CPU awake" ใน ⋮ อ่านจาก barSnap
        toast(if (settings.keepCpuAwake) "CPU stays awake while connected. Uses more battery." else "CPU may sleep while the screen is off")
    }

    // ---- Update Check (round 23 amendment — GLOSSARY §Distribution) ----

    private fun toggleUpdateChecks() {
        settings = settings.copy(updateChecks = !settings.updateChecks)
        persistSettings()
        refreshTabs() // label 🌐 ใน ⋮ อ่านจาก barSnap
        toast(if (settings.updateChecks) "Update checks on — GitHub Releases, once a day" else "Update checks off — check manually anytime")
    }

    // ---- IME suggestions (HW 11-05, user request) ----

    /**
     * ⋮ → ⌨️ สลับนโยบาย "เดาคำให้" ของ IME ทั้งแอป — app ขอ `NO_SUGGESTIONS` มาตลอดแต่ IME หลัก
     * ไม่เคารพ (strip ยังโชว์ + เติมคำให้อัตโนมัติตอนกด space = ส่งอักษรที่ user ไม่ได้พิมพ์เข้า PTY)
     * flag ที่แรงกว่าทำให้ IME หยุด compose = พิมพ์ไทยไม่ได้ จึงต้องเป็น choice ที่ user กดสลับเอง
     * ค่าถูก persist แล้ว re-apply ทุก pane ของทั้งสอง renderer (A/B บนเครื่องจริงได้ในไม่ถึงวินาที)
     */
    internal fun toggleImeSuggestions() {
        settings = settings.copy(imeSuggestions = ImeSuggestions.next(settings.imeSuggestions))
        persistSettings()
        applyImeSuggestions()
        refreshTabs() // label ⌨️ ใน ⋮ อ่านจาก barSnap
        toast(ImeSuggestions.label(settings.imeSuggestions))
    }

    /**
     * settings.imeSuggestions → ทุก pane (native = [TerminalView.imeStrict], webview = ImeGateWebView)
     * physical keyboard เปลี่ยน (เสียบ/ถอด → onConfigurationChanged) ต้องเรียกใหม่: strictOnHardware
     * ตัดสินจาก hwKeyboardPresent() ตอนเรียก = ห้าม cache ผลไว้ที่อื่น
     */
    private fun applyImeSuggestions() {
        val strict = ImeSuggestions.strictNow(settings.imeSuggestions, hwKeyboardPresent())
        for (id in manager.ids()) manager.get(id)?.let { tab ->
            for (p in tab.panes) {
                if (p.native) (p.view as? TerminalView)?.let { it.imeStrict = strict }
                else (p.view as? ImeGateWebView)?.let { w -> w.strictIme = strict; w.refreshIme() }
            }
        }
    }

    /**
     * ⌨️ Keyboard settings… — การตัดสินใจจริงอยู่ที่ IME ไม่ใช่ app (flag ของเราเป็นแค่คำขอ)
     * fallback chain: หน้า subtype ของ IME ปัจจุบัน → รายการ IME → บอกล่ามือ (บาง vendor ไม่มีหน้าแรก)
     */
    private fun openKeyboardSettings() {
        toast("In the keyboard app: Text correction → turn off Auto-replace and Show suggestion strip")
        for (action in listOf(
            android.provider.Settings.ACTION_INPUT_METHOD_SUBTYPE_SETTINGS, // javap: มี ACTION_ นำหน้า (ไม่มี variant ห้วน)
            android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS,
        )) {
            if (runCatching { startActivity(Intent(action).addCategory(Intent.CATEGORY_DEFAULT)) }.isSuccess) return
        }
        toast("Could not open it — open your keyboard app's settings (Text correction) manually")
    }

    /** key ของ prefs "ui": จำว่า *IME ตัวไหน* ถูกพาไปหน้าตั้งค่าไปแล้ว (one nudge ต่อ IME, ไม่ใช่ต่อ session) */
    private fun prefs() = getSharedPreferences("ui", Context.MODE_PRIVATE)

    /**
     * IME ไม่เชื่อ flag ของเรา = app แก้ให้ไม่ได้ (ไม่มี API ตั้งค่าของ app อื่น) สิ่งที่ทำได้คือ
     * พา user ไปหน้าของ IME เอง — แต่จะพาไปทุกครั้งที่จับได้เลย = ก่อกวนคนที่พิมพ์ปกติ
     * จึงนับหลักฐานก่อน (ImeAutocomplete.HINT_AFTER ครั้ง) แล้วเตือนครั้งเดียวต่อ IME ตลอดเครื่อง
     */
    private var imeStrikes = 0

    /** elapsedRealtime ms ของ signal composition ล่าสุด — BURST นับเฉพาะที่ตามหลังมัน (ดู ImeAutocomplete.BURST_WINDOW_S) */
    private var lastCompositionAt = 0L

    /**
     * จุดรวมสัญญาณของสอง renderer: native = [TerminalView.onImeAutocomplete],
     * webview = `Droid.onImeComposing` + burst ที่ [SessionBridge.onInput]
     * (Chromium เป็นเจ้าของ InputConnection เอง = ฝั่ง webview วัดที่ PTY write ไม่ใช่ InputConnection)
     * เรียกจากเส้น JS ได้ — งานทั้งหมด (clipboard, prefs, dialog) ต้องอยู่ main thread
     */
    internal fun noteImeAutocomplete(kind: ImeAutocomplete.Kind, text: String, composing: Boolean = false) {
        runOnUiThread {
            val hintedFor = prefs().getString(PREF_IME_HINT, null)
            val imeId = currentImeId()
            val now = android.os.SystemClock.elapsedRealtime()
            if (kind == ImeAutocomplete.Kind.COMPOSITION) lastCompositionAt = now
            // NaN = ไม่เคยเห็น composition เลย (ห้ามตีความเป็น "0 วินาที")
            val since = if (lastCompositionAt == 0L) Double.NaN else (now - lastCompositionAt) / 1000.0
            val strict = ImeSuggestions.strictNow(settings.imeSuggestions, hwKeyboardPresent())
            val counts = ImeAutocomplete.isSuggestion(kind, strict, text, composing, clipText(), since)
            // HW 11-05 follow-up (Honor: dialog ไม่เด้งเลย) = ต้องแยก "IME ไม่ดื้อ" ออกจาก
            // "เราวัดไม่ถึง" (strict ปิดอยู่ / bridge ไม่ยิง / composing ค้าง true) จึงบันทึก *การตัดสิน*
            // ทุกครั้งลง IME log ที่ user คัดลอกเองได้ — เกณฑ์คือห้าม text ลง log (IME log ถูก copy ออก
            // นอกเครื่องได้) จึงบันทึกความยาวเท่านั้น
            // round 27 (hw-backlog/10): บล็อกนี้ต้องอยู่ *ก่อน* hint-suppression return — IME ที่เตือน
            // ไปแล้วเคยทำให้ ring บอดทั้งที่พิมพ์ไทยจริง (0 BURST/COMPOSITION lines); dialog ยังเงียบ
            // เหมือนเดิม (return ถัดไป) = zero dialog behavior change, log ได้บรรทัดเพิ่มเท่านั้น
            imeLog("imeSug $kind len=${text.length} verdict=${if (counts) "count" else "ignore"} strict=$strict comp=$composing since=$since strikes=$imeStrikes ime=${imeId?.substringBefore('/') ?: "NONE"}")
            if (hintedFor != null && hintedFor == imeId) return@runOnUiThread // เตือนตัวนี้แล้ว = เงียบตลอด (เฉพาะ dialog — บรรทัด log ข้างบนถูกบันทึกแล้ว)
            if (!counts) return@runOnUiThread
            imeStrikes++
            if (!ImeAutocomplete.shouldHint(imeStrikes, hintedFor, imeId)) return@runOnUiThread
            imeStrikes = 0
            prefs().edit().putString(PREF_IME_HINT, imeId).apply() // commit ก่อน show: crash กลาง dialog ก็ไม่เด้งซ้ำ
            imeLog("imeSug hint shown for $imeId")
            showImeSuggestionHint()
        }
    }

    /** identity ของ IME ที่กำลังใช้ (null = อ่านไม่ได้ = ห้ามเด้ง เพราะเราจะระงับมันในอนาคตไม่ได้) */
    private fun currentImeId(): String? = runCatching {
        android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)
    }.getOrNull()

    private fun clipText(): String {
        val clip = clipboard().primaryClip ?: return ""
        if (clip.itemCount == 0) return ""
        return runCatching { clip.getItemAt(0).coerceToText(this).toString() }.getOrNull() ?: ""
    }

    /**
     * ต้องบอกสวิตช์ที่จะปิดไว้ในตัว dialog เอง — user กำลังจะถูกพาออกจากแอปไปเจอหน้าจอ IME
     * dialog นี้ไม่สัญญาว่าจะแก้ให้ (การตัดสินใจอยู่ที่ IME) มันพาไปถูกที่เท่านั้น
     */
    private fun showImeSuggestionHint() {
        closeImeForMenus() // policy task 10: dialog ทุกตัวปิด IME ก่อน (focus/IME race)
        android.app.AlertDialog.Builder(this)
            .setTitle("Keyboard still suggests")
            .setMessage(
                "A-Terminal asked your keyboard not to suggest words, and it kept going — " +
                    "auto-completion sends characters you never typed into the terminal.\n\n" +
                    "Only the keyboard app itself can turn this off:\n" +
                    "Text correction → off: Auto-replace, Show suggestion strip."
            )
            .setPositiveButton("Open keyboard settings") { _, _ -> openKeyboardSettings() }
            .setNegativeButton("Not now", null)
            .showGuarded(this)
    }

    /**
     * funnel เดียวของ manual+auto (Q1/Q3): fetch → persist stamp (ทุกผล รวม fail — auto ไม่ retry รัว) →
     * manual: toast เสมอ / auto: เด้งเมื่อ shouldNotify, background = pending (Q11)
     */
    private fun checkUpdates(manual: Boolean) {
        if (updateCheckInFlight) {
            // F2 (review): manual ระหว่าง auto in-flight = คำตอบต้องไม่ถูกกลืน — จำไว้ ตอบแบบ manual ตอนผลกลับ
            if (manual) updateCheckManualQueued = true
            return
        }
        if (UpdateCheck.parseVersion(appVersion) == null) {
            // F3 (review): อ่าน version ตัวเองไม่ได้ = ไม่มี baseline — ห้ามตอบ "up to date" หลอก user
            ConnectionLog.d("update check skipped unparseable versionName")
            if (manual) toast("Couldn't check for updates")
            return
        }
        updateCheckInFlight = true
        updateCheckManualQueued = false
        val stamp = System.currentTimeMillis()
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    UpdateCheck.eligibleNewer(UpdateCheck.parseReleases(UpdateCheck.fetch(UpdateCheck.FEED_URL)), appVersion)
                }
            }
            updateCheckInFlight = false
            val answered = manual || updateCheckManualQueued // F2: auto ที่ถูก manual มาถามซ้อน = นับเป็น manual
            updateCheckManualQueued = false
            settings = settings.copy(lastUpdateCheckAt = stamp)
            persistSettings()
            outcome
                .onSuccess { newer ->
                    ConnectionLog.d("update check ok newer=${newer.map { it.tag }}")
                    when {
                        newer.isEmpty() -> if (answered) toast("You're up to date (v$appVersion)")
                        answered -> showUpdateNotice(newer) // manual = user ถามเอง — ไม่เคารพ dismissed
                        settings.updateChecks && UpdateCheck.shouldNotify(newer.first().tag, settings.dismissedUpdateTag) ->
                            // F5: อ่าน opt-out ตอนผลกลับ — toggle Off ระหว่าง fetch = ต้องไม่เด้ง
                            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) showUpdateNotice(newer)
                            else pendingUpdate = newer
                        else -> Unit // dismissed release เดิม / opt-out = เงียบ (ครั้งเดียวต่อ release, Q2)
                    }
                }
                .onFailure {
                    ConnectionLog.d("update check failed ${it.javaClass.simpleName}")
                    if (answered) toast("Couldn't check for updates — check your connection")
                }
        }
    }

    /**
     * Update Notice (GLOSSARY): mark dismissed **เมื่อดialogขึ้นจริงเท่านั้น** (F6: showGuarded ทิ้ง dialog
     * ตอน activity ตาย = ยังไม่เคยเห็น release นี้ ห้ามเงียบตลอดไป — ครั้งถัดไปได้);
     * Download = เปิด browser_download_url ของ asset .apk ตรง ๆ (ถึงไฟล์ apk ในหนึ่งแตะ — HW 11-04)
     * View release = หน้า release; ทางติดตั้งยังเป็น browser ตามเดิมทุกประการ ไม่มี in-app installer (Q4-ก) —
     * feed ไม่มี apk = fallback ปุ่มเดียว View release
     */
    private fun showUpdateNotice(newer: List<UpdateCheck.Release>) {
        pendingUpdate = null
        val top = newer.first()
        closeImeForMenus() // policy task 10: dialog ทุกตัวจาก path นี้ปิด IME ก่อนเหมือนกัน
        val body = UpdateCheck.cumulativeChangelog(newer)
        val builder = android.app.AlertDialog.Builder(this)
            .setTitle("Update available — ${top.tag}")
            .setMessage(if (body.isBlank()) "No release notes." else body)
        if (top.apkUrl.isNotEmpty()) {
            builder.setPositiveButton("Download ${top.tag}") { _, _ -> openReleaseUrl(top.apkUrl) }
                .setNeutralButton("View release") { _, _ -> openReleaseUrl(top.url) }
        } else {
            builder.setPositiveButton("View release") { _, _ -> openReleaseUrl(top.url) }
        }
        val shown = builder.setNegativeButton("Later", null).showGuarded(this)
        if (shown != null) { // F6: mark = เคยเห็นแล้ว (ครั้งเดียวต่อ release ไม่ว่าตอบปุ่มไหน)
            settings = settings.copy(dismissedUpdateTag = top.tag)
            persistSettings()
        }
    }

    private fun openReleaseUrl(url: String) {
        if (url.isEmpty()) { toast("no release link"); return }
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
            .onFailure { toast("no browser app found") }
    }

    /** ปุ่มบน notification: ปิดทุก pane แต่คง tab ไว้ ให้แตะ status bar เพื่อต่อใหม่ได้ */
    private fun disconnectAllSessions() {
        for (tv in tabViews.values) for (p in tv.slots) p?.let {
            cancelReconnect(it)
            cancelAlertWatch(it) // tmux/07: "ปิดทุก session" ต้องรวม waiter
            it.controller.close()
            it.everConnected = false // user ตัดเอง: เปิดแอปครั้งหน้าห้ามต่อกลับอัตโนมัติ
        }
        scheduleSnapshotWrite()
        refreshTabs()
        renderActiveStatus()
    }

    private fun onSessionStatus(s: TerminalSession, state: SessionController.State, message: String?) {
        // ไม่ใช้ message: มี host ติดมา ใช้เฉพาะ code/ชนิดของเหตุ
        val close = s.controller.lastCloseReason
        ConnectionLog.d("pane ${paneTag(s)} $state code=${s.controller.lastError?.code} " +
            "close=${when (close) { is CloseReason.Normal -> "normal"; is CloseReason.Error -> "error"; null -> null }} retryable=${(close as? CloseReason.Error)?.retryable}")
        if (state == SessionController.State.CONNECTED || state == SessionController.State.CONNECTING) s.error = null
        if (state == SessionController.State.IDLE) s.error = null
        // T3 (round 12): auto-reconnect hook — ตัดสินจาก state transition เท่านั้น
        when (state) {
            SessionController.State.CONNECTED -> {
                cancelReconnect(s)
                s.reconnect.noteConnected() // ปลดทั้ง backoff count และ user-stop
                s.manualDial = false
                s.dialGen++ // T4: ปิดยุครุ่นเดิม — dial in-flight ที่เหลือ (ถ้ามี) ตายเงียบ
                if (!s.everConnected) { s.everConnected = true; scheduleSnapshotWrite() } // T4 restore: ผู้มีสิทธิ์ reconnect เกิดแล้ว
                Log.d("AtermRC", "connected gen=${s.dialGen} (policy reset)")
            }
            SessionController.State.IDLE -> cancelReconnect(s) // close()/retry ของ user = คิวเก่ายกเลิก
            SessionController.State.DISCONNECTED -> {
                cancelAlertWatch(s) // tmux/07: connection ตาย = waiter เก่าหมดความหมาย (dial ใหม่ arm เองหลัง probe)
                // จำผิดไว้ = ถามใหม่ไม่ได้อีกเลย จึงลืมเฉพาะกรณีนี้ แตะ status bar แล้วจะถามใหม่
                if (s.controller.lastError?.code == BackendError.Code.KEY_PASSPHRASE) s.profile?.keyAlias?.let { secrets.setKeyPassphrase(it, null) }
                // re-pin (round 16): mismatch จาก manual dial = ผู้ใช้ยืนรอคำตอบอยู่ — เสนอยืนยัน fingerprint ใหม่
                // (manualDial = false ทันที = ผล manual ถูก consume แล้ว, DISCONNECTED ซ้ำจะไม่ stack dialog)
                if (RepromptPolicy.shouldPrompt(s.controller.lastError?.code, s.manualDial)) {
                    s.manualDial = false
                    offerReprompt(s)
                }
                maybeScheduleReconnect(s)
            }
            SessionController.State.CONNECTING -> Unit
        }
        refreshTabs()
        if (s === activePane()) renderActiveStatus()
    }

    private fun isRetryable(s: TerminalSession): Boolean = s.controller.lastError?.retryable
        ?: (s.controller.lastCloseReason as? CloseReason.Error)?.retryable ?: false

    private fun paneTag(s: TerminalSession): String = Integer.toHexString(System.identityHashCode(s))

    /** T3: ยกเลิก countdown ที่ค้าง (tab/pane จะตาย หรือ user ยึดการควบคุมเอง) */
    private fun cancelReconnect(s: TerminalSession) {
        s.reconnectJob?.cancel()
        s.reconnectJob = null
        s.countdownSec = 0
    }

    /**
     * T3: DISCONNECTED → คิว dial ใหม่ตาม backoff ของ pane (user อนุมัติ: auto + banner)
     * กติกา MITM เด็ดขาด: retryable=false (AUTH_FAILED / HOST_KEY_MISMATCH / CloseReason.Normal)
     * → policy คืน null = หยุดถาวร ห้าม dial ซ้ำเงียบ; long-press stop ก็คืน null เช่นกัน
     * (auto path ผ่าน startConnect(interactive=false) — ห้ามเด้ง SAF/password/TOFU จาก countdown)
     */
    private fun maybeScheduleReconnect(s: TerminalSession) {
        val p = s.profile ?: return
        if (s.error != null) return // connect-flow error (TOFU refused ฯลฯ) = ไม่เข้า state machine
        val retryable = isRetryable(s)
        s.controller.lastError?.takeIf { retryable && s.manualDial }?.let { e ->
            // เหมือนตอนยังมี probe: ต่อเองแล้วไม่ได้ = แจ้งแล้วหยุด ไม่ retry ไปเรื่อยจน notification ค้าง
            s.manualDial = false
            renderError(s, e.message)
            return
        }
        val delayMs = s.reconnect.nextDelayMs(retryable)
        cancelReconnect(s) // คิวเก่า (ถ้ามี) ต้องตายก่อน — กัน dial ซ้อน
        if (delayMs == null) return // fatal หรือ user-stop → banner แดงเดิม (+ "auto off")
        // T4: gen ใหม่ = dial/race เก่าที่ in-flight ถูก invalidate (stale dial ห้าม openSession)
        val gen = ++s.dialGen
        Log.d("AtermRC", "schedule delay=${delayMs}ms attempts=${s.reconnect.attempts} retryable=$retryable gen=$gen")
        s.reconnectJob = lifecycleScope.launch {
            var remain = delayMs
            while (remain > 0 && isActive) {
                s.countdownSec = ((remain + 999) / 1000).toInt()
                if (s === activePane()) renderActiveStatus()
                val tick = minOf(1000L, remain)
                delay(tick)
                remain -= tick
            }
            if (!isActive) return@launch // ถูก cancel (tap/IDLE/dispose) ระหว่างทาง
            s.reconnectJob = null
            s.countdownSec = 0
            if (gen != s.dialGen) { Log.d("AtermRC", "countdown superseded gen=$gen cur=${s.dialGen}"); return@launch }
            Log.d("AtermRC", "dial now gen=$gen")
            startConnect(s, p, interactive = false, autoRetry = true, gen = gen)
        }
    }

    // ---------------- connect ----------------

    /**
     * entry ของ ConnectUi: pane focused ที่ "ว่างเปล่า" อยู่ = ใช้ตัวเดิม (blank tab เดียวก็ case นี้),
     * ถ้าไม่ว่าง = เปิด tab ใหม่ (ความหมายปุ่ม "+" เท่ากับ round 4 — split ไม่ผ่าน dialog)
     */
    internal fun connectProfile(p: Profile) {
        val cur = activePane()
        val s = if (cur != null && cur.profile == null && cur.error == null &&
            cur.controller.state == SessionController.State.IDLE
        ) cur else openTab()
        startConnect(s, p)
    }

    /**
     * interactive=true = user เป็นคน tap/connect เอง → เด้ง SAF/password ได้ทันที
     * interactive=false = auto จาก splitPane duplicate / reconnect countdown — key หายต้อง fail-soft เป็น error
     * (round 5 observation: SAF เด้งกลางคันตอน split = รบกวนมาก)
     * autoRetry=true = dial มาจาก reconnect countdown — probe fail (network ยังไม่กลับ) = ต่อ countdown
     * ไม่ใช่ error จบวง; split duplicate ใช้ autoRetry=false (fail-soft เหมือนเดิม)
     */
    private fun startConnect(s: TerminalSession, p: Profile, interactive: Boolean = true, autoRetry: Boolean = false, gen: Int = -1) {
        // T4: manual connect (gen<0) = รุ่นใหม่ทันที (นับรุ่นเก่า + countdown ทิ้ง); auto dial = ใช้ gen ของ countdown
        val myGen = if (gen >= 0) gen else ++s.dialGen
        if (gen >= 0 && gen != s.dialGen) return // superseded ก่อน countdown จะทันถูก cancel
        s.profile = p
        // tmux/05 (review fix): dial = connection ใหม่ pending เดิมหมดความหมาย (Q5) — แต่ dial ของ pane
        // *เบื้องหลัง* (auto-reconnect countdown ของ tab อื่น) ห้ามล้าง pending ของ pane ที่ user เปิดอยู่
        if (s === activePane()) {
            tmuxPrefix.disarm()
            updateTmuxBar() // tmux/05: openTab → showActive วิ่งก่อน profile ถูก set = bar เห็น null → ต้อง refresh ตรงนี้ด้วย (ทุก dial path)
        }
        s.error = null
        s.fontSize = p.fontSize
        s.fontFace = p.fontFace
        pushFont(s)
        if (s.native) {
            configureNative(s, p.fontFace)
            // engine ถูกสร้างช้าตรงนี้ (ทราบ historySize จาก profile) — grid = view ปัจจุบัน
            if (s.engine == null) {
                val tv = s.view as TerminalView
                s.engine = TerminalEngine(tv.gridCols, tv.gridRows, p.historySize).also { tv.attachEngine(it) }
                s.historyGen++ // tmux/08: engine/buffer ใหม่ = anchor ทั้งหมดของ puller เก่า invalid
                // tmux/04: native twin ของ term.onTitleChange — engine มี onOsc มาแต่ round 9
                // tmux/03 ต่อ: consumer รับครบ title + OSC52 + colour queries (dispatcher = routeNativeOsc)
                s.engine?.onOsc = { code, text -> routeNativeOsc(s, code, text) }
                // tmux/03: คำตอบ query (DA1/DA2/DSR) ที่ engine สร้าง ต้องถึง pty — wiring ตัวแรกที่เคยหลุด
                s.engine?.onResponse = { resp -> s.controller.write(resp) }
                s.cols = tv.gridCols; s.rows = tv.gridRows
                s.view.postInvalidate()
            }
        }
        refreshTabs()
        when (p.authMethod) {
            "password" -> {
                val saved = p.guid?.let { secrets.password(it) }
                if (saved == null && !interactive) {
                    // T3: auto path ห้ามเด้ง dialog — fail-soft, user tap เมื่อพร้อม
                    renderError(s, "No saved password. Tap the status bar to enter it.")
                    return
                }
                if (saved != null) startSession(s, p, saved, null, null, autoRetry, myGen)
                else connectUi.promptPassword(p) { pw, remember ->
                    if (remember) p.guid?.let { secrets.setPassword(it, pw) }
                    startSession(s, p, pw, null, null, autoRetry, myGen)
                }
            }
            "key" -> {
                val alias = p.keyAlias?.takeIf { secrets.hasKey(it) }
                if (alias == null && !interactive) {
                    renderError(s, "Key not found on this device. Tap the status bar to import it.")
                    return
                }
                if (alias == null) {
                    importKeyThenConnect(s, p, autoRetry, myGen) // key หาย/ยังไม่ import
                    return
                }
                connectWithKey(s, p, alias, interactive, autoRetry, myGen)
            }
            else -> startSession(s, p, null, null, null, autoRetry, myGen)   // echo/none
        }
    }

    private fun importKeyThenConnect(s: TerminalSession, p: Profile, autoRetry: Boolean, gen: Int) {
        connectUi.pickKey { alias ->
            val p2 = p.copy(keyAlias = alias)
            saveProfile(p2)
            connectWithKey(s, p2, alias, interactive = true, autoRetry, gen)
        }
    }

    /** ตรวจไฟล์ก่อนต่อ เพื่อถาม passphrase ก่อนเปิด connection และไม่ให้ไฟล์เสียเข้า backoff */
    private fun connectWithKey(s: TerminalSession, p: Profile, alias: String, interactive: Boolean, autoRetry: Boolean, gen: Int) {
        lifecycleScope.launch {
            val check = withContext(Dispatchers.IO) {
                runCatching { secrets.loadKey(alias).let { b -> SshBackend.inspectKey(b).also { b.fill(0) } } }
                    .onFailure { ConnectionLog.d("key load failed ${it.javaClass.name}") }
                    .getOrDefault(KeyCheck.INVALID)
            }
            if (gen != s.dialGen) return@launch
            val source: () -> ByteArray = { secrets.loadKey(alias) }
            when (check) {
                KeyCheck.OK -> startSession(s, p, null, source, null, autoRetry, gen)
                KeyCheck.INVALID ->
                    if (interactive) { toast("This key can't be read here. Import it again."); importKeyThenConnect(s, p, autoRetry, gen) }
                    else renderError(s, "This key can't be read on this device. Tap the status bar to import it again.")
                KeyCheck.NEEDS_PASSPHRASE -> {
                    val saved = secrets.keyPassphrase(alias)
                    when {
                        saved != null -> startSession(s, p, null, source, saved, autoRetry, gen)
                        !interactive -> renderError(s, "Key passphrase needed. Tap the status bar to enter it.")
                        else -> connectUi.promptPassphrase { pw, remember ->
                            if (remember) secrets.setKeyPassphrase(alias, pw)
                            startSession(s, p, null, source, pw, autoRetry, gen)
                        }
                    }
                }
            }
        }
    }

    private fun startSession(
        s: TerminalSession, p: Profile, password: String?, privateKey: (() -> ByteArray)?, keyPassphrase: String?,
        autoRetry: Boolean = false, gen: Int = -1,
    ) {
        if (p.type == "termux" && packageManager.getLaunchIntentForPackage("com.termux") == null) {
            renderError(s, "Termux not installed — type=termux needs Termux + sshd on 127.0.0.1:8022")
            return
        }
        val host: String?
        val port: Int
        when (p.type) {
            "echo" -> { openSession(s, EchoBackend(), p); return }
            "termux" -> { host = "127.0.0.1"; port = 8022 }
            else -> {
                host = p.host ?: run { renderError(s, "profile missing host"); return }
                port = p.port
            }
        }
        // TOFU two-phase เฉพาะ host ที่ยังไม่มี pin: probe (IO) -> UI decide (main) -> real connect
        // ห้ามให้ dialog รออยู่บน MINA ioThread (เคยเป็น InterruptedException บน device)
        // มี pin แล้วไม่ probe: verifier ตรวจตอน connect จริงอยู่แล้ว (ไม่ตรง = HOST_KEY_MISMATCH ไม่ retry)
        lifecycleScope.launch {
            if (secrets.hostPin(host, port) == null) {
                val probed = runCatching { withContext(Dispatchers.IO) { SshBackend.probeHostKey(host, port) } }
                if (probed.isFailure) {
                    // T3: dial จาก countdown และ network ยังไม่กลับ = ต่อ countdown (banner เหลือง) ไม่ใช่ error จบวง
                    if (autoRetry) {
                        if (gen == s.dialGen) maybeScheduleReconnect(s) // superseded = ปล่อยให้คิวรุ่นใหม่ดูแลเอง
                        else Log.d("AtermRC", "stale dial dropped (probe fail) gen=$gen cur=${s.dialGen}")
                        return@launch
                    }
                    renderError(s, probed.exceptionOrNull()?.message ?: "host-key probe failed")
                    return@launch
                }
                val (algo, key) = probed.getOrThrow()
                val fp = SshBackend.fingerprint(key)
                if (gen != s.dialGen) { // T4: กัน dialog/แดง ของ dial ที่ถูกรุ่นใหม่แทนแล้ว
                    Log.d("AtermRC", "stale dial dropped (post-probe) gen=$gen cur=${s.dialGen}"); return@launch
                }
                val ok = withContext(Dispatchers.Main) { connectUi.tofuDialog(host, port, algo, fp) }
                if (!ok) {
                    s.error = "connection refused (host key not accepted)"
                    refreshTabs(); renderActiveStatus()
                    return@launch
                }
                secrets.putHostPin(host, port, RepromptPolicy.pinValue(algo, fp))
            }
            // real connect: compare pin — synchronous + cheap, ไม่มี UI ข้าม thread
            val verifier: (java.net.SocketAddress, java.security.PublicKey) -> Boolean =
                { _, k -> secrets.hostPin(host, port) == RepromptPolicy.pinValue(SshBackend.sshKeyType(k), SshBackend.fingerprint(k)) }
            val tag = paneTag(s)
            val diag: (String) -> Unit = { ConnectionLog.d("ssh $tag $it") }
            val backend = if (p.type == "termux")
                // round 6: type=termux = TermuxBackend (contract) + delegate SshBackend ตัวเดิมผ่าน factory
                TermuxBackend(port) { h, pt -> SshBackend(h, pt, p.user, privateKey, password, verifier, diagnostics = diag, keyPassphrase = keyPassphrase) }
            else SshBackend(host, port, p.user, privateKey, password, verifier, diagnostics = diag, keyPassphrase = keyPassphrase)
            if (gen != s.dialGen) { // T4 gate สำคัญ: ห้ามเปิด shell รุ่นเก่า (probe ชนะแข่งตอน network หายไป)
                Log.d("AtermRC", "stale dial dropped (pre-open) gen=$gen cur=${s.dialGen}"); return@launch
            }
            s.manualDial = !autoRetry
            openSession(s, backend, p)
        }
    }

    /**
     * re-pin (round 16): host ที่ pin แล้ว key เปลี่ยน (server ลงใหม่/rotate key) ผู้ใช้ติดตาย — ไม่มีทางล้าง pin
     * จึง probeหากุญแจจริงของ server แล้วให้ผู้ใช้ยืนยัน old/new fingerprint (RepromptPolicy — มี test):
     *  - Accept → เปลี่ยน pin + startConnect รุ่นใหม่ (เทียบเท่าแตะ status bar เอง, auth ครบผ่าน flow เดิม)
     *  - Reject / dialog ไม่ขึ้น / probe fail → คง error แดง (policy หยุดถาวรอยู่เองเพราะ retryable=false)
     * ห้ามเรียกจาก auto countdown — shouldPrompt ตรวจ manualDial ให้แล้ว (กฎเดิม: countdown ห้ามเด้ง dialog)
     */
    private fun offerReprompt(s: TerminalSession) {
        val p = s.profile ?: return
        val host: String?
        val port: Int
        when (p.type) {
            "termux" -> { host = "127.0.0.1"; port = 8022 } // key ของ sshd ใน Termux เปลี่ยนได้จริงเมื่อ reinstall
            else -> { host = p.host; port = p.port }
        }
        if (host == null) return
        val oldPin = secrets.hostPin(host, port) ?: return // ไม่มี pin = ไม่ใช่กรณี re-pin (TOFU คุมอยู่)
        val old = RepromptPolicy.parsePin(oldPin)
            ?: run { ConnectionLog.d("reprompt skipped: corrupt pin record for $host:$port"); return }
        val gen = s.dialGen
        lifecycleScope.launch {
            val probed = runCatching { withContext(Dispatchers.IO) { SshBackend.probeHostKey(host, port) } }
            if (probed.isFailure) {
                // network/-server ขัดข้องต่อ = คง error แดงเดิม ไม่เพิ่ม dialog ผู้ใช้ tap ใหม่เมื่อพร้อม
                ConnectionLog.d("reprompt probe failed: ${probed.exceptionOrNull()?.message}")
                return@launch
            }
            val (algo, key) = probed.getOrThrow()
            if (gen != s.dialGen) { // T4-style guard: ผู้ใช้ tap dial ใหม่ระหว่าง probe = ปล่อยรุ่นใหม่ดูแล
                Log.d("AtermRC", "stale reprompt dropped (post-probe) gen=$gen cur=${s.dialGen}")
                return@launch
            }
            val fp = SshBackend.fingerprint(key)
            val ok = withContext(Dispatchers.Main) { connectUi.rePinDialog(host, port, old.first, old.second, algo, fp) }
            if (gen != s.dialGen) {
                Log.d("AtermRC", "stale reprompt dropped (post-dialog) gen=$gen cur=${s.dialGen}")
                return@launch
            }
            if (ok) {
                secrets.putHostPin(host, port, RepromptPolicy.pinValue(algo, fp))
                ConnectionLog.d("reprompt accepted $host:$port $algo $fp")
                startConnect(s, p, interactive = true) // gen ใหม่ = ล้างแดง, auth (password/key) ผ่าน flow เดิม
            } else {
                ConnectionLog.d("reprompt rejected $host:$port")
                s.error = "connection refused (host key change not accepted)" // เหมือน pattern tofu-refuse: ไม่เข้า state machine
                refreshTabs()
                renderActiveStatus()
            }
        }
    }

    private fun openSession(s: TerminalSession, backend: TerminalBackend, p: Profile) {
        val go = {
            s.controller.connect(
                backend,
                StartupArgs(p.commandline, p.startingDirectory, s.cols, s.rows, p.environment),
            ) {
                // ESC c = full reset ≡ term.reset (probe ris)
                if (s.native) s.engine?.write(byteArrayOf(0x1b, 0x63)) else s.js("window.term && term.reset();")
            }
        }
        // tmux/07: ตั้งผู้ฟัง probe ก่อน dial — probe สำเร็จ (caps != null) ค่อย arm alert watcher (ห้าม arm blind)
        backend.onTmuxProbe = { caps ->
            runOnUiThread { // listener ยิงจาก probe thread
                s.alertJob?.cancel()
                s.alertJob = null
                if (caps != null && (p.type == "ssh" || p.type == "termux")) {
                    s.alertJob = lifecycleScope.launch {
                        TmuxAlertWatcher(
                            backend,
                            onAlert = { alert -> handleTmuxAlert(s, backend, p, alert) },
                            onWarn = { ConnectionLog.d("tmux alert watcher: $it") }, // §Threading: swallow ของ watcher ต้องลง log
                        ).run()
                    }
                    // tmux/08: gesture at top-edge อนุญาตเมื่อ probe ยืนยันว่ามี tmux เท่านั้น (gate เดียวกับ 07 — ห้าม arm blind)
                    s.historyPuller = HistoryPuller(
                        backend = backend,
                        target = { dev.aterminal.core.TmuxHistory.sessionFromCommandline(p.commandline ?: "") }, // custom cmdline = null = server-current
                        appDepths = { historyDepths(s) },
                        generation = { s.historyGen },
                        onInject = { lines -> injectHistoryPage(s, lines) },
                        onStatus = { loading -> if (loading) toast("Loading history…") },
                        onWarn = { ConnectionLog.d("tmux history: $it") },
                    )
                    // tmux/08b: overlay ใช้ source เดียวกัน (probe-armed เท่านั้น — affordance ใน ⋮ ดู flag นี้)
                    s.historySource = HistorySource(
                        backend = backend,
                        target = { dev.aterminal.core.TmuxHistory.sessionFromCommandline(p.commandline ?: "") },
                    )
                    // tmux/09: host window strip — probe-armed เหมือน 07/08b แต่ start เมื่อ pane นี้ *ถูก focus* เท่านั้น
                    // (target เดียวกับ history: cmdline ต้องระบุ session ชัด — fail-soft เงียบถ้าไม่มี; ≤1 ตัวทั้งเครื่องโดยโครงสร้าง)
                    s.stripHost = WindowStripHost(
                        open = { cmd, c, r -> backend.openControlTransport(cmd, c, r) },
                        target = { dev.aterminal.core.TmuxHistory.sessionFromCommandline(p.commandline ?: "") },
                        size = { s.cols to s.rows },
                        onWindows = { list ->
                            runOnUiThread { if (activePane() === s) windowStripSnap = list } // stale pane = ทิ้ง
                        },
                        onWarn = { ConnectionLog.d("tmux strip: $it") },
                    )
                    if (activePane() === s) lifecycleScope.launch { s.stripHost?.start() }
                } else {
                    s.historyPuller = null
                    s.historySource = null
                    s.stripHost = null
                }
            }
        }
        // pane ใหม่: user tap เร็วกว่า loadUrl จบ ได้ — อย่าทิ้ง bytes แรกของ backend (round 4 bug)
        if (s.pageReady) go() else s.pendingConnect = go
    }

    /** tmux/07: pane ตาย/disconnect = ปิด waiter (watcher retry บน connection ที่ปิดแล้ว = timer เปล่า ๆ ห้ามคงอยู่)
     *  tmux/08: puller ตายพร้อม backend เดียวกัน — dial ใหม่ arm หลัง probe เอง */
    private fun cancelAlertWatch(s: TerminalSession) {
        s.alertJob?.cancel()
        s.alertJob = null
        s.historyPuller = null
        s.historySource = null
        if (historyOverlaySession === s) closeHistoryOverlay() // 08b: session ตาย = overlay ของมันต้องปิดตาม
        // tmux/09: control session ต้องตายพร้อม backend เดียวกัน (connection ปิด = channel ปิดตามอยู่แล้ว — stop เพื่อ clear snapshot ทันที)
        if (stripPane === s) detachStrip(null) // host ของ stripPane ถูก stop ใน helper แล้ว
        s.stripHost?.stop() // idempotent — ครอบคลุม host ของ pane ที่ไม่ได้ focus ด้วย
        s.stripHost = null
    }

    /**
     * tmux/08: caller ที่ขอบบน (native onReachTop / webview Droid.historyEdge) —
     * puller ไม่ถูก arm (echo / probe ไม่เจอ tmux) หรือ pull ก่อนหน้ายังแล่น = drop เงียบ ๆ
     * (cmdline custom ยัง arm — แค่ target=null = server-current)
     */
    private fun requestHistoryPull(s: TerminalSession) {
        val puller = s.historyPuller ?: return
        lifecycleScope.launch { puller.pull() } // main-thread contract (busy flag ของ puller ไม่ synchronize)
    }

    // ---- tmux/08b: history overlay (read-only, b1) ----
    private var historyOverlay: HistoryOverlay? = null
    private var historyOverlaySession: TerminalSession? = null

    /**
     * H1 (Honor 11-10, build 0.5.13): overlay เป็น read-only ด้วย requestFocus() อย่างเดียว — ซึ่ง
     * ไม่กัน IME ที่ focus ค้างใน WebView (Gboard commit เข้า view ที่ focus ไม่ใช่ view ที่มองเห็น)
     * และ ไม่กัน bytes จาก keys bar — policy ที่แท้จริง: overlay เปิด = menu surface, ทุก funnel
     * (toggleKeyboard/routeKey) yield ด้วย gate นี้; BT keyboard = known-gap เดียวกับเมนูทั้ง app
     */
    private fun overlayHoldsInput(): Boolean = historyOverlay != null

    private fun closeHistoryOverlay() {
        historyOverlay?.close()
        historyOverlay = null
        historyOverlaySession = null
    }

    /**
     * เปิด overlay ของ pane active (⋮ → 🕘 — affordance มีได้เฉพาะ puller-armed)
     * overlay ใหม่ทุกครั้งที่เปิด (depth เริ่ม 0 = หน้าแรกคือ tail ของ history เสมอ);
     * หนึ่ง OverlayPager ต่อ overlay (instance เดียวข้าม gesture — delivered สะสมจริง; fresh ต่อ pull =
     * ทุก gesture re-fetch page 1 แล้ว re-prepend = device bug 11-08 ที่เจอตอน matrix)
     * instance ใหม่ต่อ open = pageSize/ratio ของ live path ไม่ sticky ข้าม window (ตามเจตนาเดิม)
     */
    private fun openHistoryOverlay() {
        // menu policy ของตัวเอง (H1): ปิด IME + ปิดวาล์วทุก pane ณ เปิด — ไม่พึ่ง onBeforeMenu ของ ⋮
        // ทางเดียว (caller อนาคต/ path อื่นต้องได้ policy เท่ากัน); idempotent กับ ⋮ ที่ยิงมาก่อนแล้ว
        closeImeForMenus()
        val s = activePane() ?: return
        val src = s.historySource ?: return
        val ov = HistoryOverlay(host = this, container = termContainer, chrome = barSnap.chrome)
        ov.setTitle("tmux history — ${src.target() ?: "server"}")
        val previous = historyOverlay
        historyOverlay = ov
        historyOverlaySession = s
        previous?.close()
        ov.open()
        val pageId = ov.idSnapshot() // อ่านหลัง open (open = id ขยับ): close/reopen ระหว่างแล่น = ผลทั้งหน้าถูกทิ้ง
        val live = { ov.idSnapshot() == pageId } // callback ทั้งหมด belong overlay นี้ — toast/log ห้ามตามหลัง close (§Threading)
        val pager = OverlayPager(
            backend = src.backend,
            target = src.target,
            onPrepend = { if (live()) ov.prependPage(it) },
            onTrimBottom = { if (live()) ov.trimBottom(it) },
            onStatus = { loading -> if (live() && loading) toast("Loading history…") },
            onWarn = { if (live()) ConnectionLog.d("tmux overlay: $it") },
        )
        ov.onPull = { pager.pull() }
        ov.onWarn = { if (live()) ConnectionLog.d("tmux overlay: $it") } // view-level fail-soft ต้องลง log (มาตรฐาน swallow)
        // IME ถูก closeImeForMenus() ปิดแล้วตั้งแต่ก่อนเปิด ⋮ (policy task 10) — overlay ไม่ต้องซ้ำ
        lifecycleScope.launch { ov.onPull() } // หน้าแรกเปิดปุ๊บโผล่ปั๊บ (gesture = หน้าถัด ๆ ไป)
    }

    /**
     * tmux/08: (logical, display) ของ scrollback ฝั่ง app — capture ฝั่ง tmux นับ logical (`-J`),
     * window ต้อง clamp ด้วย display depth ของเรา; null = renderer ไม่พร้อม (puller abort ทั้งรอบ)
     *  - native: นับ !isWrapped ช่วง [0, baseY) — ช่วง history เท่านั้น (viewport ≡ tmux viewport ไม่ใช่ history)
     *  - webview: evaluateJavascript round-trip → Droid.historyDepths (9k iteration ฝั่ง JS, async จริง)
     */
    private suspend fun historyDepths(s: TerminalSession): Pair<Int, Int>? {
        if (s.native) {
            val b = s.engine?.buf ?: return null
            var logical = 0
            for (i in 0 until b.baseY) if (!b.lines[i].isWrapped) logical++
            return logical to b.baseY
        }
        return withTimeoutOrNull(1_500) {
            try {
                suspendCancellableCoroutine<Pair<Int, Int>?> { c ->
                    s.historyDepthsCont = c
                    c.invokeOnCancellation { if (s.historyDepthsCont === c) s.historyDepthsCont = null }
                    s.js("window.atermHistoryDepths && atermHistoryDepths();")
                }
            } finally {
                s.historyDepthsCont = null
            }
        }
    }

    /** tmux/08: inject หนึ่งหน้า — native = parse → prependHistory (view content-lock); webview = patched xterm API */
    private fun injectHistoryPage(s: TerminalSession, lines: List<String>) {
        if (lines.isEmpty()) return
        if (s.native) {
            val tv = s.view as? TerminalView ?: return
            val cols = s.engine?.cols ?: tv.gridCols
            // unit = display fragmentsหลัง re-wrap ที่ cols ของ app (1 logical → >1 เมื่อ wrap) — kept/evicted ต้องนับหน่วยเดียวกัน
            val parsed = parseHistoryText(lines, cols)
            val kept = tv.injectHistory(parsed)
            ConnectionLog.d("history inject native page=${lines.size} parsed=${parsed.size} kept=$kept (cap evicted ${parsed.size - kept})")
            if (kept > 0) toast("Loaded ${lines.size} older lines")
        } else {
            val json = org.json.JSONArray(lines).toString()
            s.js("window.atermPrependHistory && atermPrependHistory($json);")
            // ไม่มี completion toast ฝั่ง webview — JS คืนค่าไม่ได้ = "Loaded" จะเป็นคำลวง (scrollback ฝั่ง JS เต็ม/cap refuse หมดก็เงียบ)
            ConnectionLog.d("history inject webview page=${lines.size}")
        }
    }

    /**
     * tmux/07: ถูกปลุกโดย hook — แปลงชื่อ session (payload) → `$id` (identity ที่ attach ได้)
     * แล้ว post notification ที่ tap = กลับเครื่อง/โฟกัสแท็บนั้น (resolve fail = ยัง notify, tap แค่เปิดแอป)
     * exec fail กลางทาง = เงียบรอบนี้ (waiter re-arm เอง; alert ที่หลุดดีกว่า notification เก่าผิดตัว)
     */
    private fun handleTmuxAlert(s: TerminalSession, backend: dev.aterminal.core.TerminalBackend, p: dev.aterminal.core.Profile, alert: dev.aterminal.core.TmuxAlerts.Alert) {
        lifecycleScope.launch {
            val listing = runCatching { TmuxBrowser(backend).sessions() }
            val sessionId = listing.getOrNull()?.getOrNull()?.let { dev.aterminal.core.TmuxAlerts.sessionIdNamed(it, alert.session) }
            if (sessionId == null) { // §Threading: swallow ต้องมี log — "ชื่อไม่มีใน list" (renamed/gone) กับ "exec fail" ต้องแยกได้จาก log
                val cause = listing.exceptionOrNull() ?: listing.getOrNull()?.exceptionOrNull()
                ConnectionLog.d(
                    "tmux alert: id unresolved for '${alert.session}'" +
                        (if (cause != null) " cause=${cause.javaClass.simpleName}" else " (renamed or gone)") +
                        " — tap = bring-to-front",
                )
            }
            postTmuxAlertNotification(p, alert, sessionId)
        }
    }

    /** channel + heads-up; id ต่อ notification = counter (ไม่ใช่ hash — กันชนของเก่าที่ user ยังไม่แตะ) */
    private fun postTmuxAlertNotification(p: dev.aterminal.core.Profile, alert: dev.aterminal.core.TmuxAlerts.Alert, sessionId: String?) {
        val nm = getSystemService(android.app.NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(TMUX_ALERT_CHANNEL) == null) { // idempotent — create ครั้งแรกที่ใช้ (minSdk 29 = channel API มีแน่)
            nm.createNotificationChannel(
                android.app.NotificationChannel(TMUX_ALERT_CHANNEL, "Tmux alerts", android.app.NotificationManager.IMPORTANCE_HIGH),
            )
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return // user เลือกไม่อนุญาต (flow เดิม REQ_NOTIFICATIONS) = ห้ามเด้งขออนุญาตใหม่ทุก alert
        val intent = android.content.Intent(this, MainActivity::class.java).apply {
            action = ACTION_TMUX_ALERT
            putExtra(EXTRA_ALERT_PROFILE, p.guid)
            putExtra(EXTRA_ALERT_SESSION_ID, sessionId)
            flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = android.app.PendingIntent.getActivity(
            this, 0, intent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = android.app.Notification.Builder(this, TMUX_ALERT_CHANNEL) // builder เดียวกับ SessionKeepAliveService (minSdk 29 = channel มีแน่)
            .setSmallIcon(android.R.drawable.stat_notify_chat) // resource ระบบ — icon เฉพาะตัวตามหลัง
            .setContentTitle(dev.aterminal.core.TmuxAlerts.title(alert))
            .setContentText(dev.aterminal.core.TmuxAlerts.text(alert))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        val id = ++alertNotifyId // เพิ่มต่อตัวใน process; ข้าม restart ไม่ชนกันเพราะ seed ตามเวลา (ดู decl)
        nm.notify(id, n)
        ConnectionLog.d("tmux alert: ${alert.type} ${alert.session}/${alert.window} id=$sessionId")
    }

    /**
     * tmux/07 tap path: focus live tab ของ profile เดิมก่อน; ไม่มีแท็บเป็น ๆ = เปิดแท็บใหม่ attach ด้วย $id
     * (attach ชื่อ ห้าม — name rename ได้หลัง alert; sessionId null = resolve fail, ปล่อยเป็น bring-to-front)
     */
    private fun openAlertTarget(profileGuid: String?, sessionId: String?) {
        connectUi.dismissProfileList() // boot picker ของ empty tab ค้างทับ pane ที่เพิ่ง dial (วัด device 11-07)
        val existing = manager.ids().firstOrNull { id ->
            manager.get(id)?.panes?.any { it.profile?.guid != null && it.profile?.guid == profileGuid } == true
        }
        if (existing != null) {
            ConnectionLog.d("alert tap: focus existing tab of ${profileGuid?.take(8)}")
            switchTab(existing)
            return
        }
        val p = settings.profiles.list.firstOrNull { it.guid != null && it.guid == profileGuid }
            ?: run {
                ConnectionLog.d("alert tap: profile ${profileGuid?.take(8)} not in settings (deleted?) — bring-to-front only")
                return
            }
        if (sessionId != null) {
            connectProfile(p.copy(commandline = dev.aterminal.core.TmuxListing.attachCommandline(sessionId)))
        } else {
            connectProfile(p)
        }
    }

    // ---------------- T4: session restore (round 13) ----------------
    // ขอบเขต = โครง tab/pane + profile + auto-reconnect (ไม่ใช่ scrollback — out of scope ตามแผน)
    // MITM rule ผูกอยู่ที่นี่: admission ต้องมี pin ใน SecretsStore — pin หาย = TOFU เป็น human decision ห้าม dial เงียบ

    private fun snapshotFile() = File(filesDir, "session-restore.json")
    private fun restoreAttemptFile() = File(filesDir, "session-restore-attempt")

    /** debounce ~500ms — โครงเปลี่ยนถี่ (drag divider) ห้าม write ทุก event */
    private fun scheduleSnapshotWrite() {
        if (!settings.restoreSessions) return
        restoreHandler.removeCallbacks(restoreWrite)
        restoreHandler.postDelayed(restoreWrite, 500)
    }

    private fun flushSnapshotNow() {
        restoreHandler.removeCallbacks(restoreWrite)
        runCatching {
            if (!settings.restoreSessions) { snapshotFile().delete(); return }
            val s = collectSnapshot()
            if (s == null) snapshotFile().delete() else AtomicText.write(snapshotFile(), SessionRestore.encode(s))
        }.onFailure { Log.w("AtermRestore", "snapshot write failed: ${it.message}") }
    }

    /** เก็บเฉพาะ pane everConnected + guid ครบ; tab ที่ไม่มี pane ผ่านเกณฑ์ = หาย; รวมเกิน cap = trim ท้าย */
    private fun collectSnapshot(): SessionRestore.Snapshot? {
        val tabs = ArrayList<SessionRestore.RestoreTab>()
        var focusedTab = 0
        for (id in manager.ids()) {
            val tab = manager.get(id) ?: continue
            val keep = tab.panes.filter { it.everConnected && it.profile?.guid != null }
            if (keep.isEmpty()) {
                if (id == manager.activeId) focusedTab = tabs.size.coerceAtLeast(0)
                continue
            }
            val slots = keep.map { it.profile!!.guid!! }
            val foc = keep.indexOf(tab.focusedPane()).coerceAtLeast(0)
            tabs.add(SessionRestore.RestoreTab(slots, tab.orientation, tab.fraction, foc))
            if (id == manager.activeId) focusedTab = tabs.size - 1
        }
        if (tabs.isEmpty()) return null
        return SessionRestore.trimToPaneCap(SessionRestore.Snapshot(tabs, focusedTab))
    }

    /** TOFU-safe admission: host ที่ auto-dial ต้องเคย pin ไว้แล้ว (echo ไม่มี host = ปลอดภัยโดย structure) */
    private fun autoDialAdmissible(p: Profile): Boolean = when (p.type) {
        "echo" -> true
        "termux" -> secrets.hostPin("127.0.0.1", 8022) != null
        else -> { val h = p.host; h != null && secrets.hostPin(h, p.port) != null } // local: smart cast ข้าม module ไม่ได้
    }

    /**
     * คืน true = boot จาก snapshot (ข้าม blank tab) — ไฟล์ one-shot: ลบทิ้งก่อนเสมอ กัน repeat ถ้า restore พัง
     * crash-loop breaker: ถ้า boot ต่อเนื่อง < 15s จาก attempt ก่อน = ข้าม restore ครั้งนึง (กัน dial storm วน)
     */
    private fun restoreSessionsFromFile(): Boolean {
        if (!settings.restoreSessions) return false
        val f = snapshotFile()
        val text = runCatching { if (f.isFile) f.readText() else null }.getOrNull()
        f.delete()
        val snap = text?.let { SessionRestore.decode(it) } ?: return false
        val af = restoreAttemptFile()
        val now = System.currentTimeMillis()
        val last = runCatching { af.readText().toLongOrNull() ?: 0L }.getOrDefault(0L)
        if (now - last in 0 until CRASH_LOOP_WINDOW_MS) {
            Log.i("AtermRestore", "crash-loop breaker: boot ${now - last}ms หลัง attempt ก่อน → boot ปกติ")
            return false
        }
        runCatching { af.writeText(now.toString()) }
        var panes = 0
        var order = 0
        var focusTabId = 0L
        for ((idx, t) in snap.tabs.withIndex()) {
            val guids = t.slots.mapNotNull { g -> settings.profiles.list.firstOrNull { it.guid == g } }
            if (guids.size != t.slots.size) {
                Log.i("AtermRestore", "tab dropped/หด (guid หายจาก settings): ${t.slots} → ${guids.map { it.guid }}")
            }
            if (guids.isEmpty()) continue
            val s0 = openTab()
            s0.profile = guids[0] // ทันที = auto profile-list (:onPageFinished) self-suppress
            if (guids.size >= 2) splitPaneWith(t.orientation, guids[1], autoConnect = false)
            val tid = manager.activeId
            val tab = manager.get(tid) ?: continue
            tab.setFraction(t.fraction)
            tab.setFocused(t.focused.coerceIn(0, tab.panes.size - 1))
            applyLayout(tid); applyPaneVisuals(tid)
            if (idx == snap.focusedTab) focusTabId = tid
            for ((k, p) in guids.take(tab.panes.size).withIndex()) {
                val pane = tab.panes[k]
                if (!autoDialAdmissible(p)) {
                    renderError(pane, "no host pin — not auto-connecting (TOFU = human decision) — tap to choose")
                    continue
                }
                panes++
                restoreHandler.postDelayed({
                    if (pane.profile === p) startConnect(pane, p, interactive = false, autoRetry = true)
                }, 100L * (++order)) // stagger กัน dial/storm พร้อมกันทุก pane
            }
        }
        if (order == 0 && panes == 0) return false
        if (focusTabId != 0L) switchTab(focusTabId)
        Log.i("AtermRestore", "restored: tabs=${snap.tabs.size} dialQueued=$panes focusTab=${snap.focusedTab}")
        return true
    }

    // ---------------- settings persistence ----------------

    private fun loadSettings(): Settings {
        val f = File(filesDir, "settings.json")
        return try {
            // ไฟล์ว่าง = ค้างจากการเขียนแบบเก่าที่ถูกขัดจังหวะ: ไม่มีอะไรให้กู้ เริ่มจากค่าเริ่มต้นดีกว่าแอปไม่มี profile
            if (!f.exists() || f.length() == 0L) assets.open("settings.defaults.json").bufferedReader().use { AtomicText.write(f, it.readText()) }
            SettingsLoader.parse(f.readText())
        } catch (e: Exception) {
            Settings() // settings พังอย่าให้ app ตาย (forward-compat แบบ WT)
        }
    }

    /**
     * ADR 0002: isEnabled ของ back callback ต้องตาม settings.backAsEscape ทันที — ทุก in-app mutation
     * ผ่าน persistSettings เป็น funnel เดียว (reload ที่ watcher เป็นอีกทาง, sync ที่นั่นด้วย)
     */
    private fun syncBackAsEscape() { backCallback?.isEnabled = settings.backAsEscape }

    private fun persistSettings() {
        syncBackAsEscape() // สลับ flag จาก settings UI = มีผลกับปุ่ม Back ทันที ไม่ต้อง restart
        runCatching {
            val text = SettingsLoader.render(settings)
            lastSettingsHash = SettingsSync.sha256(text)   // ต้อง set ก่อน watcher เห็นไฟล์
            AtomicText.write(File(filesDir, "settings.json"), text)
        }
    }

    /** ผู้ใช้สั่ง import เอง (SettingsUi): validate ก่อนแตะของเดิม, ผ่าน = normalize กลับลงไฟล์ */
    internal fun applyImportedSettings(text: String) {
        when (SettingsSync.decide(text, null)) {
            SettingsSync.Decision.Invalid -> toast("Import rejected: settings.json is invalid. Your current settings are unchanged.")
            else -> {
                settings = SettingsLoader.parse(text)
                persistSettings()
                refreshTabs()
                renderActiveStatus()
                rebuildKeybindings()
                toast("imported settings.json")
            }
        }
    }

    internal fun saveProfile(p: Profile) {
        settings = settings.copy(profiles = settings.profiles.copy(
            list = settings.profiles.list.filterNot { it.guid == p.guid } + p))
        persistSettings()
        refreshTabs()
    }

    internal fun deleteProfile(p: Profile) {
        settings = settings.copy(profiles = settings.profiles.copy(
            list = settings.profiles.list.filterNot { it.guid == p.guid }))
        persistSettings()
        p.guid?.let { secrets.setPassword(it, null) }
        p.keyAlias?.let { secrets.deleteKey(it) }
        refreshTabs()
    }

    // ---------------- clipboard ----------------

    private fun clipboard() = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private fun pasteNow(fromClipboard: Boolean, text: String? = null) {
        val s = activePane() ?: return
        // อ่าน system clip ก่อน; ถ้าถูกล้าง (ดู armClipboard) ก็ใช้สำเนาล่าสุดที่ app copy ไว้
        val sys = clipboard().primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()
        val t = text ?: sys ?: lastSetClip?.takeIf { s.controller.activeBackend != null }
            ?: run { toast("Clipboard empty"); return }
        val out = if (settings.trimPaste) t.trimEnd(' ', '\n', '\r') else t
        // tmux/05 (review fix): paste = block input ไม่ใช่ keystroke → fail-soft: ทิ้ง prefix, pending จบ,
        // ห้าม prepend (single-char paste ก็คือ paste) — branch native เขียนตรงไม่ผ่าน transform ใด ๆ
        // (ฝั่ง webview มี guard ซ้ำที่ onInput src=paste แล้ว — JS round-trip แล่นทีหลัง disarm ตรงนี้)
        tmuxPrefix.disarm()
        if (s.native) {
            // bracketed paste รับผิดชอบที่ input path (xterm ทำใน JS paste handler) — engine มี mode แล้ว
            val wrap = s.engine?.modes?.bracketedPaste == true
            s.controller.write(if (wrap) "\u001b[200~$out\u001b[201~" else out)
        } else s.js("window.Aterm && Aterm.paste(${JSONObject.quote(out)});")
    }

    // ---------------- status / helpers ----------------

    private fun renderActiveStatus() {
        val tab = manager.active()
        val s = tab?.focusedPane()
        if (s == null) { setStatus("≡ no session", 0xFF9A9A9A.toInt()); return }
        val paneTag = if (tab != null && tab.panes.size == 2) " [${tab.focused + 1}/${tab.panes.size}]" else ""
        val name = s.profile?.name ?: "new tab"
        val err = s.error
        when {
            err != null -> setStatus("✗ $err — tap to retry$paneTag", 0xFFFF6B6B.toInt())
            s.profile == null -> setStatus("≡ new tab — tap to connect$paneTag", 0xFF9A9A9A.toInt())
            else -> when (s.controller.state) {
                SessionController.State.IDLE -> setStatus("≡ not connected — tap to connect$paneTag", 0xFF9A9A9A.toInt())
                SessionController.State.CONNECTING -> setStatus("… connecting to $name$paneTag", 0xFFFFD76A.toInt())
                SessionController.State.CONNECTED -> setStatus("● $name  (${s.cols}×${s.rows})$paneTag", 0xFF6ADF7A.toInt())
                SessionController.State.DISCONNECTED -> {
                    val detail = s.controller.lastError?.let { "${it.code}: ${it.message}" } ?: "disconnected"
                    when {
                        s.reconnectJob?.isActive == true -> setStatus(
                            "↻ lost — retry in ${s.countdownSec}s (attempt ${s.reconnect.attempts}) — tap=now, long-press=stop$paneTag",
                            0xFFFFD76A.toInt())
                        s.reconnect.stoppedByUser -> setStatus(
                            "✗ $detail — auto-reconnect off, tap to retry$paneTag", 0xFFFF6B6B.toInt())
                        else -> setStatus("✗ $detail — tap to retry$paneTag", 0xFFFF6B6B.toInt())
                    }
                }
            }
        }
    }

    private fun renderError(s: TerminalSession, msg: String) {
        s.error = msg
        runOnUiThread {
            refreshTabs()
            if (s === activePane()) renderActiveStatus()
        }
    }

    // task 7: status line เดิม = TextView ตอนนี้ = snapshot ที่ top bar v2 read (single-row chrome)
    private fun setStatus(text: String, color: Int) = runOnUiThread {
        statusSnap = text to (color.toLong() and 0xFFFFFFFFL)
    }

    /** gesture เดิมของ status strip: tap = retry บน pane เดิมเมื่อ IDLE/DISCONNECTED/error, ไม่งั้น = picker */
    private fun statusTap() {
        val s = activePane()
        val p = s?.profile
        // IDLE + มี profile = กด Disconnect all ไว้ แตะแล้วต่อ pane เดิม ไม่เปิด tab ใหม่
        if (s != null && p != null && (s.error != null || s.controller.state == SessionController.State.DISCONNECTED ||
                s.controller.state == SessionController.State.IDLE)) {
            // T3: tap ระหว่าง countdown = "retry ตอนนี้" — ยกเลิกคิวกัน dial ซ้ำสองรอบ
            cancelReconnect(s)
            startConnect(s, p) // tap = retry บน pane เดิม (ไม่เปิดใหม่)
        } else connectUi.showProfileList()
    }

    /** T3: long-press = ปิด auto-reconnect ของ pane นี้จน CONNECTED ใหม่ (user อนุมัติ — gesture เดิมของ strip) */
    private fun statusLongPress() {
        val s = activePane() ?: return
        cancelReconnect(s)
        s.reconnect.userStop()
        if (s === activePane()) renderActiveStatus()
    }

    /** ∨ picker → ความหมายเดิมของ connectProfile: pane ว่าง = ใช้ตัวเดิม, ไม่ว่าง = tab ใหม่ */
    private fun newTabFromProfileName(name: String) {
        val p = settings.visibleProfiles().firstOrNull { (it.name ?: it.guid) == name } ?: return
        connectProfile(p)
    }

    /**
     * ⋮ overflow → handler เดิมทั้งหมด (round 23 task 7): เมนูเป็นทางเข้าใหม่ ห้ามมี logic ใหม่ที่นี่
     * (exportImeLog = ทางเข้าเดียวหลังจาก strip ถูกลบ — ดู ManualRevealGuardTest)
     */
    private fun runOverflow(id: OverflowItemId) {
        when (id) {
            OverflowItemId.keepCpuAwake -> toggleKeepCpuAwake()
            OverflowItemId.renderer -> toggleEngine()
            OverflowItemId.fontMinus -> zoom(-2)
            OverflowItemId.fontPlus -> zoom(2)
            OverflowItemId.copyConnectionLog -> copyConnectionLog()
            OverflowItemId.copyImeLog -> exportImeLog()
            OverflowItemId.exportSettings -> settingsUi.export()
            OverflowItemId.importSettings -> settingsUi.import()
            OverflowItemId.licenses -> connectUi.showLicenses()
            OverflowItemId.checkUpdates -> checkUpdates(manual = true)
            OverflowItemId.updateChecksToggle -> toggleUpdateChecks()
            OverflowItemId.imeSuggestions -> toggleImeSuggestions()
            OverflowItemId.keyboardSettings -> openKeyboardSettings()
        }
    }

    private fun zoom(delta: Int) {
        val s = activePane() ?: return
        s.fontSize = (s.fontSize + delta).coerceIn(8, 28)
        pushFont(s)
        if (s.native) configureNative(s, s.profile?.fontFace)
        // M2.3: persist เข้า profile ของ pane นี้ — restart แล้ว font คงเดิม
        s.profile?.let { saveProfile(it.copy(fontSize = s.fontSize)) }
    }

    // pinch-to-zoom (round 23 task 8) ตัดออก 11-04 ตาม user decision หลัง HW gate:
    // re-render ต่อ step ตามไม่ทันบนเครื่องจริงทั้งสอง renderer (native หนักสุด) — สอง wave
    // (batch persist, coalesce 150ms) ยังไม่ผ่านเกณฑ์; font size = ปุ่ม A± ในเมนู ⋮ เท่านั้น
    // git history: "feat(round 23): pinch" + PinchGate (pure core + JVM tests) ถ้า want กลับ

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    // R5: like ConnectUi.toast — don't toast onto a dying activity
    internal fun toast(msg: String) {
        if (canShowDialog(isFinishing, isDestroyed)) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == ConnectUi.REQ_KEY) connectUi.onActivityResult(requestCode, resultCode, data)
        else settingsUi.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        ConnectionLog.d("activity onDestroy finishing=$isFinishing config=$isChangingConfigurations changing=0x${Integer.toHexString(changingConfigurations)} sessions=${connectedPaneCount()}")
        connectionDiagnostics?.stop()
        connectionDiagnostics = null
        SessionKeepAliveService.onDisconnectAll = null
        flushSnapshotNow() // T4: graceful kill (back/swipe) = เก็บ snapshot รุ่นล่าสุดก่อนตาย
        settingsWatcher?.stop()
        settingsWatcher = null
        titleHandler.removeCallbacksAndMessages(null) // tmux/04: pending title flush ห้ามรันหลัง destroy (refreshTabs เขียน Compose state)
        tmuxHandler.removeCallbacksAndMessages(null) // tmux/05: pending timeout ก็ likewise
        KeyPopup.dismiss() // fix wave B1: static open-popup survives Activity death — no-op when nothing is open
        clipListener?.let { clipboard().removePrimaryClipChangedListener(it) } // M2.2
        clipListener = null
        for (id in manager.ids().toList()) {
            val tab = manager.close(id) ?: continue
            tabViews.remove(id)?.let { tv ->
                runCatching { (tv.container.parent as? ViewGroup)?.removeView(tv.container) }
                for (p in tv.slots) p?.let { disposeSession(it) }
            }
        }
        // session ตายไปกับ Activity แล้ว ไม่เหลืออะไรให้ service ดูแล
        SessionKeepAliveService.sync(this, KeepAlivePolicy.decide(0, 0, 0, false), canStart = false)
        super.onDestroy()
    }

    // ---------------- keybinding dispatch (round 7) ----------------

    /**
     * APP-target ตาม ActionCatalog — เรียก method เดิมของ pane/tab (ไม่เพิ่ม behaviour ใหม่บน model)
     * TERMINAL-target (scroll/selectAll/copy/find/findMatch/markMode/sendInput/clearBuffer) วิ่งใน JS เอง (aterm-keys.js)
     */
    private fun runAction(c: Command) {
        val name = Command.nameOf(c) ?: return toast("Invalid command")
        val tab = activeTab()
        val tabId = manager.activeId
        when (name) {
            "newTab" -> { openTab(); connectUi.showProfileList() }
            "closeTab" -> closeTab(manager.activeId)
            "nextTab", "prevTab" -> {
                val ids = manager.ids()
                if (ids.size > 1) {
                    val i = ids.indexOf(manager.activeId)
                    switchTab(ids[(i + if (name == "nextTab") 1 else ids.size - 1) % ids.size])
                }
            }
            "switchToTab" -> { // WT: index 0-based
                val i = c.intArg("index") ?: return toast("switchToTab needs an index")
                manager.ids().getOrNull(i)?.let { switchTab(it) }
            }
            "splitPane" -> {
                splitPane(if (c.strArg("split") == "down") SplitOrientation.VERTICAL else SplitOrientation.HORIZONTAL)
                c.doubleArg("size")?.let { sz ->    // WT splitPane.size = สัดส่วน pane ใหม่ → fraction
                    activeTab()?.let { t -> t.setFraction(sz.toFloat()); applyLayout(tabId) }
                }
            }
            "closePane" -> activePane()?.let { removePane(tabId, it) }
            "closeOtherPanes" -> tab?.let { closeOtherPanes(it) }
            "toggleSplitOrientation" -> { tab?.toggleOrientation(); applyLayout(tabId) }
            "moveFocus" -> tab?.let { t ->
                // mobile 2-pane cap: left/right/up/down/previous = สลับอีก pane เท่ากัน (trace: WT FocusDirection subset)
                if (t.panes.size == 2 && t.setFocused(1 - t.focused)) {
                    t.focusedPane()?.let { lru.touch(it); focusFollowIme(it) }
                    applyPaneVisuals(tabId)
                    renderActiveStatus()
                    refreshTabs() // parked (v): ≡ onPaneTouch — chrome ตาม pane focused (keybinding path)
                }
            }
            "resizePane" -> tab?.let { t ->
                val dir = c.strArg("direction")
                val d = if (dir == "left" || dir == "up") -0.1f else 0.1f
                t.setFraction(t.fraction + d)
                applyLayout(tabId)
            }
            "duplicateTab" -> { // WT duplicateTab = เปิด tab ด้วย profile ของ pane focused (fail-soft like split)
                val p = activePane()?.profile
                val s2 = openTab()
                if (p != null) startConnect(s2, p, interactive = false) else connectUi.showProfileList()
            }
            "adjustFontSize" -> zoom(c.intArg("delta") ?: 1)
            "resetFontSize" -> activePane()?.let { zoom(settings.profiles.defaults.fontSize - it.fontSize) }
            "paste" -> pasteNow(fromClipboard = true)
            "scrollUp", "scrollDown", "scrollUpPage", "scrollDownPage", "scrollToTop", "scrollToBottom" -> {
                // TERMINAL-target scroll ops — native path = ScrollState (T1); webview ทำใน JS เองผ่าน chord ไม่เคยถึงที่นี่
                (activePane()?.view as? TerminalView)?.scrollOp(name)
            }
            "find" -> { // T6: native = overlay bar ใน wrapper; webview = AtermFind (เดิม)
                val s = activePane()
                if (s?.native == true) (s.view as? TerminalView)?.let { openFind(it) }
                else s?.js("window.AtermFind && AtermFind.open({});")
            }
            "findMatch" -> { // native: direction ≡ WT FindMatchAction; webview ทำใน JS ไม่ถึง branch นี้
                val s = activePane()
                if (s?.native == true) {
                    (s.view as? TerminalView)?.let { if (c.strArg("direction") == "prev") it.findPrev() else it.findNext() }
                }
            }
            "markMode" -> { // T7 native = MarkStateMachine ใน view; webview execute ใน JS เอง (chord ไม่ถึง branch นี้)
                val s = activePane()
                if (s?.native == true) (s.view as? TerminalView)?.toggleMark()
                else s?.js("window.AtermKeys && AtermKeys.toggle();")
            }
            "clearBuffer" -> {
                val what = c.strArg("clear") ?: "all"
                val s = activePane()
                if (s?.native == true) { if (what != "scrollback") s.engine?.write(byteArrayOf(0x1b, 0x63)) }
                else s?.js("window.Aterm && Aterm.clearBuffer(${JSONObject.quote(what)});")
            }
            else -> toast("Not supported yet: $name")   // UNSUPPORTED = fail-soft (catalog D3)
        }
    }

    // ---------------- JS -> Kotlin ----------------

    /**
     * bridge ต่อ WebView (JS: Droid) — ชื่อ JS เดียวกับ round 3/4 ทุกตัว (terminal.html ไม่รู้ว่ามีหลาย pane)
     * session ส่งเป็น getter เพราะ bridge ถูก attach ตอน createSession ก่อน TerminalSession มี controller
     */
    inner class SessionBridge(private val session: () -> TerminalSession) {
        /** JS รายงาน composition (terminal.html → Droid.onImeComposing) — ใช้แยก "คำที่ IME เติม" ออกจาก "คำที่ compose อยู่" */
        @Volatile private var composing = false
        private var funnelProven = false
        // hw-backlog/07 watch item (HW 11-11 Honor: drag ~10 ครั้ง = 301 skip lines กลืน 400-ring ใน 67s
        // จน eviction บรรทัด judgement) → แผนสำรองที่เขียนรอไว้ในตั๋ว: บรรทัดแรกต่อ source ต่อ 500ms
        private val skipLoggedAt = HashMap<String, Long>()

        @JavascriptInterface
        // round 21: transform ก่อน write = Gboard ใต้ CTRL/⇧ ให้ผลเหมือน bar (user flow: กด CTRL ค้าง + ตัวอักษร)
        // HW 11-05 follow-up: [source] = ค่าที่ JS ติดป้ายมากับก้อน (ime/bar/paste) — funnel นี้รับทุก
        // upstream byte ไม่ใช่แค่สิ่งที่ user พิมพ์ จึงห้ามถือว่าทุกก้อนเป็นหลักฐานของ IME
        fun onInput(text: String, source: String?) {
            // review 07: `source` เป็น free text จาก JS — log ต้อง bound จึง pin เฉ่าป้ายที่รู้จัก
            // (ป้ายแปลกหน้า = ไม่เชื่อว่าเป็น ime = fail-soft ทิศเดียวตามกติกาเดิม)
            val src = (source ?: ImeAutocomplete.SRC_IME).let {
                if (it == ImeAutocomplete.SRC_IME || it == ImeAutocomplete.SRC_BAR || it == ImeAutocomplete.SRC_PASTE) it else "other"
            }
            // hw-backlog/15: Gboard แทรก ◌ (U+25CC) เข้า text เมื่อขึ้นต้นด้วย combining mark — ฝั่ง webview
            // Chromium ถือ IC เอง (ImeGateWebView ไม่ครอบ) ◌ จึงไหลผ่าน DOM มาถึง funnel นี้; choke point
            // ก่อน controller.write = ตรงนี้. strip เฉพาะ src=ime: paste คือคลิปบอร์ดของ user ห้ามแตะ,
            // bar/other ไม่ใช่ข้อความคีย์บอร์ด (fail-soft: ห้ามกลืน bytes ที่ไม่ได้มาจาก IME)
            // block audit ข้างล่างจงใจใช้ `text` ดิบ — ◌ เป็นหลักฐานว่า IME ไม่เคารพ flag (hw-backlog/09/10)
            val ime = if (src == ImeAutocomplete.SRC_IME) DottedCircle.strip(text) else text
            if (ime.length != text.length) imeLog("imeSug dotted-circle n=${text.length - ime.length} src=$src")
            if (!funnelProven) { // หลักฐานว่า bridge ฝั่ง webview มีชีวิต (แยก "IME ไม่ดื้อ" จาก "เราไม่ได้ยิน")
                funnelProven = true
                imeLog("imeSug webview funnel alive (first write len=${text.length} src=$src)")
            }
            // สัญญาณ IME จริง = ก้อนจาก textarea เท่านั้น และต้องไม่มี control byte (mouse report
            // `ESC[<32;42;12M` ของ drag ใน tmux = 12 ตัวอักษร 9 ก้อน = เคยทำให้ log หลอก)
            // hw-backlog/07: ก้อนที่ถูกคัดทิ้งต้องทิ้งร่องรอยใน log ด้วย — ทำเงียบแล้วคนอ่าน log
            // ยังต้องเดาว่าก้อนที่เห็นมาจากไหน (Honor 11-05 เสียเวลาไปหนึ่งรอบ) one drag ≈ 9 skip lines
            // = load ใหม่บน ring 400 ที่ budget เดิม (≲40 บรรทัด) เคยจ่ายไว้แล้วด้วย writes ที่ผ่านการพิจารณา
            if (text.length > 1) {
                val ctrl = !ImeAutocomplete.plausibleImeText(text) // control byte = protocol traffic ไม่ใช่คำที่ IME แทรก
                if (src == ImeAutocomplete.SRC_IME && !ctrl) {
                    noteImeAutocomplete(ImeAutocomplete.Kind.BURST, text, composing) // HW 11-05
                } else {
                    // protocol traffic ติดกันรัว (drag = ~30 reports) = พิมพ์เฉพาะบรรทัดแรกต่อป้ายต่อ 500ms
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - (skipLoggedAt[src] ?: -SKIP_LOG_THROTTLE_MS) >= SKIP_LOG_THROTTLE_MS) { // ?: ตัวลบ = บรรทัดแรกผ่านเสมอ (MIN_VALUE = ลบแล้ว overflow)
                        skipLoggedAt[src] = now
                        imeLog("imeSug skip len=${text.length} src=$src ctrl=$ctrl") // ห้ามใส่ตัว text (IME log ออกนอกเครื่องได้)
                    }
                }
            }
            // round 21: transform ก่อน write = Gboard ใต้ CTRL/⇧ ให้ผลเหมือน bar (tmux/05: pending ครอบชั้นนอก)
            // review fix: ก้อน src=paste (Aterm.paste ติดป้าย) = block input → disarm ทิ้ง prefix เสมอ
            // (JS round-trip แล่นหลัง disarm ที่ pasteNow แล้ว — กันเค้าวาง pending *ระหว่าง* แล่น: ESC[200~ ห้ามโดน prepend)
            val m = mods.transform(ime)
            val r = if (src == ImeAutocomplete.SRC_PASTE) { tmuxPrefix.disarm(); m } else tmuxPrefix.transform(m)
            lruTouch(session()); session().controller.write(r)
        }

        /**
         * HW 11-05: terminal.html ส่งทุก compositionstart/update (data = "" ตอน end) —
         * Chromium เป็นเจ้าของ InputConnection เอง เราจึงวัดฝั่ง webview ได้ตรงนี้กับที่ PTY write เท่านั้น
         */
        @JavascriptInterface
        fun onImeComposing(data: String) {
            if (data.isEmpty()) { composing = false; return }
            if (composing) return // นับครั้งเดียวต่อ region (≡ native ที่วัด !preEdit.active) — update ของคำเดิมห้ามสะสม strike
            composing = true
            noteImeAutocomplete(ImeAutocomplete.Kind.COMPOSITION, data, true)
        }

        @JavascriptInterface
        // round 21: ข้อความที่ค้างใน preedit ตอน modifier ถูกกด = text ที่ user พิมพ์ *ก่อน* modifier
        // ต้องไป raw (ไม่ transform, ไม่ consume latch) — ไม่งั้น 'j' ที่พิมพ์ค้างไว้จะกลายเป็น Ctrl+J
        // แล้ว latch ยังโดนกินอีก (วัดจริงบน emulator 2026-11-04)
        fun onFlush(text: String) {
            if (text.isEmpty()) return
            // hw-backlog/15: preedit ค้างฝั่ง JS = typed text เสมอ (◌ นำได้เหมือน onInput src=ime) — strip no-gate
            val t = DottedCircle.strip(text)
            if (t.length != text.length) imeLog("imeSug dotted-circle n=${text.length - t.length} src=flush")
            // tmux/05 (review fix): flush = ตัวอักษรที่ user พิมพ์จริง (preedit ค้างก่อน modifier กด)
            // = funnel หนึ่งตาม Q3 → pending ต้องครอบ (single-char flush = command key) — mods ยังข้ามตาม round 21
            lruTouch(session()); session().controller.write(tmuxPrefix.transform(t))
        }

        @JavascriptInterface
        fun onBinaryBytes(b64: String) {
            // R4: mouse report X10/VT200 (ไม่มี 1006) มาทาง term.onBinary = latin1 byte >127 พังผ่าน
            // String bridge — JS base64 มา, decode เป็น bytes แล้ว write ตรง (SGR/1006 ไม่ผ่านทางนี้)
            val bytes = runCatching { java.util.Base64.getDecoder().decode(b64) }.getOrNull() ?: return
            session().controller.write(bytes)
        }

        @JavascriptInterface
        fun onResize(cols: Int, rows: Int) {
            val s = session()
            // round 23 T5 permanent diagnostic (webview twin of onGridResize): JS-fit grid vs current pty
            Log.i("AtermResize", "webview grid ${cols}x${rows} pty ${s.cols}x${s.rows}")
            s.cols = cols; s.rows = rows
            s.historyGen++ // tmux/08 twin ของ onGridResize: xterm reflow (webview) = anchor เก่าของ puller invalid (Q3)
            s.controller.resize(cols, rows)
            s.stripHost?.resize(cols, rows) // tmux/09 twin: บอก -C ของ control client ด้วย (PTY size ไม่ propagate)
            runOnUiThread {
                // review fix (task 7): TabInfo.cols/rows + header "name (W×H)" เป็น snapshot —
                // ทุก writer ของ s.cols/s.rows ต้อง refreshTabs ด้วย (resize ไม่ใช่ hot-path)
                refreshTabs()
                if (s === activePane()) renderActiveStatus()
            }
        }

        /**
         * ticket tmux/04: terminal.html hook `term.onTitleChange` (OSC 0/2) — debounce ต่อ pane
         * ผ่าน noteTerminalTitle (untrusted: sanitize/cap อยู่ที่ gate ไม่ใช่ JS)
         */
        @JavascriptInterface
        fun onTerminalTitle(title: String) {
            noteTerminalTitle(session(), title)
        }

        @JavascriptInterface
        fun colorSchemeJson(): String {
            val scheme = settings.schemes.firstOrNull { it.name == (session().profile?.colorScheme ?: "Campbell") }
                ?: return "{}"
            return schemeJson(scheme)
        }

        @JavascriptInterface
        fun copyOnSelect(): Boolean = settings.copyOnSelect

        @JavascriptInterface
        fun copyToClipboard(text: String) = copyTextToClipboard(text)

        /** tmux/03: webview OSC52 (terminal.html registerOscHandler → Droid.osc52) — payload ดิบส่วนหลัง `52;`
         *  ≡ native path ทุกอย่าง (handleOsc52 เดียวกัน; query ตอบเข้า pty ไม่วนกลับเข้า JS) */
        @JavascriptInterface
        fun osc52(payload: String) = handleOsc52(session(), payload)

        /** tmux/08: user ปัดถึง ydisp==0 (terminal.html term.onScroll) — เข้า main ให้ lifecycleScope ของ puller เห็น single-thread เดียว */
        @JavascriptInterface
        fun historyEdge() { runOnUiThread { requestHistoryPull(session()) } }

        /** tmux/08: ผลวัด depths จาก atermHistoryDepths() — resume continuation ที่ historyDepths() รอไว้ */
        @JavascriptInterface
        fun historyDepths(logical: Int, display: Int) {
            val s = session()
            runOnUiThread {
                val c = s.historyDepthsCont ?: return@runOnUiThread
                s.historyDepthsCont = null
                c.resumeWith(kotlin.Result.success(logical to display))
            }
        }

        @JavascriptInterface
        fun backendType(): String = session().profile?.type ?: "none"

        @JavascriptInterface
        fun openConnect() { runOnUiThread { connectUi.showProfileList() } }

        // ---------- round 7: chord dispatch + markMode + find status ----------
        /** JS match แล้ว target=app/unsupported → ส่ง cmdJson (shape เดียวกับตารางที่ inject ลงไป) กลับมา */
        @JavascriptInterface
        fun onAction(cmdJson: String) {
            val c = CommandCodec.parseCommandJson(cmdJson)
            runOnUiThread { runAction(c) }
        }

        /** JS เป็นเจ้าของ state — Kotlin จำเฉพาะ "pane ไหน mark on" เพื่อ divert keysbar bytes (routeKey) */
        @JavascriptInterface
        fun onMarkMode(active: Boolean) {
            val s = session()
            if (active) markOn.add(s) else markOn.remove(s)
            runOnUiThread {
                if (s !== activePane()) return@runOnUiThread
                if (active) setStatus("⌖ MARK MODE — ↑↓←→ select, ENTER copy, ESC exit", PANE_FOCUS)
                else renderActiveStatus()
            }
        }

        /** {q,i,n} จาก find bar; "" = ปิด find — status strip เดิม (ไม่เพิ่ม view ใหม่) */
        @JavascriptInterface
        fun findStatus(json: String) {
            runOnUiThread {
                if (json.isEmpty()) { renderActiveStatus(); return@runOnUiThread }
                val o = runCatching { JSONObject(json) }.getOrNull() ?: return@runOnUiThread
                setStatus("⌕ ${o.optString("q")}  ${o.optInt("i")}/${o.optInt("n")}", 0xFF9A9A9A.toInt())
            }
        }
    }

    /** tmux/03: lookup เดียวกับ paletteFor/colorSchemeJson — สีที่ OSC query ตอบ = สีที่ renderer วาดจริง */
    private fun schemeFor(s: TerminalSession): Scheme = schemeForProfile(s.profile)

    /**
     * tmux/03: consumer ของ native engine — title (tmux/04) + OSC 52 + colour query (10/11/12/4 form `?`)
     * callback วิ่งบน thread ที่เขียน engine (pty reader) → งาน clipboard ต้องผ่าน main thread เสมอ;
     * ฝั่ง webview ≡ terminal.html registerOscHandler + SessionBridge.osc52 (decoder ตัวเดียวกัน OscClipboard)
     * ฝั่ง webview xterm.js ตอบ DA/colour query เองแล้ว — native ≡ ด้วย engine onResponse + ฟังก์ชันนี้
     */
    private fun routeNativeOsc(s: TerminalSession, code: Int, text: String) {
        when (code) {
            0, 2 -> noteTerminalTitle(s, text)
            52 -> handleOsc52(s, text)
            10, 11, 12 -> if (text == "?") {
                val scheme = schemeFor(s)
                val hex = when (code) {
                    11 -> scheme.background
                    12 -> scheme.cursorColor ?: scheme.foreground
                    else -> scheme.foreground
                }
                TerminalReports.colorReportOrNull(code, hex)?.let { s.controller.write(it) }
            }
            4 -> { // `N;?` = query → ตอบสี palette ตัวเดียวกับที่ renderer วาด; form set (ไม่ใช่ `?`) = native ยังไม่รองรับ (parity gap จดในตั๋ว)
                val parts = text.split(";")
                if (parts.size == 2 && parts[1] == "?") {
                    val idx = parts[0].toIntOrNull() ?: return
                    schemeFor(s).paletteColor(idx)?.let { hex ->
                        TerminalReports.indexedColorReportOrNull(idx, hex)?.let { s.controller.write(it) }
                    }
                }
            }
            else -> {} // OSC อื่น = ignore เหมือนเดิม
        }
    }

    /**
     * tmux/03: OSC52 สอง renderer ใช้ entry เดียว — write = copyTextToClipboard (guard autoPaste + retry ครบ);
     * query = อ่าน clipboard เฉพาะ foreground (privacy: บังคับด้วย uiResumed, ไม่ใช่แค่ claim)
     * reply = encodeReply (echo target, terminators BEL ≡ `Ms` ของ tmux) เขียนเข้า pty ตรง ๆ
     */
    private fun handleOsc52(s: TerminalSession, payload: String) {
        val osc = OscClipboard.decodePayload(payload)
        if (osc == null) { // payload แปลงไม่ได้ = ทิ้งเงียบแต่ต้องเห็นใน log (รับเรื่อง user ได้)
            ConnectionLog.d("osc52 payload rejected (decode) len=${payload.length}")
            return
        } // trace = target/query/ขนาดเท่านั้น ห้าม log เนื้อหา clipboard (privacy)
        ConnectionLog.d("osc52 target=${osc.target} query=${osc.query} bytes=${osc.data.size}")
        runOnUiThread { // ทั้งงาน = main thread (toast ใน copyTextToClipboard + clipboard API — KDoc ของ routeNativeOsc)
            if (!osc.query) { copyTextToClipboard(String(osc.data, Charsets.UTF_8)); return@runOnUiThread }
            if (!uiResumed) return@runOnUiThread // privacy (ticket 03): background = ห้ามแตะ clipboard เลย (บังคับ, ไม่ใช่ only-asserted)
            val text = runCatching {
                clipboard().primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
            }.onFailure { ConnectionLog.d("osc52 query clip read failed: ${it.javaClass.name}") }
                .getOrNull() ?: return@runOnUiThread // ไม่มี clip = เงียบตามสัญญา (vim รับ timeout เอง)
            val bytes = text.toByteArray(Charsets.UTF_8)
            val reply = OscClipboard.encodeReply(osc.target, bytes) // null = clip เกินเพดาน reply (MAX_REPLY_BYTES)
            if (reply == null) ConnectionLog.d("osc52 reply skipped: clipboard too large bytes=${bytes.size}")
            else s.controller.write(reply)
        }
    }

    /**
     * setPrimaryClip + re-arm: บน emulator ที่ WebView provider = com.android.chrome,
     * renderer (uid ของ chrome, ไม่มี window focus) จะ probe clipboard ทุก event รอบ ๆ
     * (long-press/selection/menu) → ClipboardService "Denying ... Clearing clipboard" =
     * system clip โดนล้างทันทีหลังเรา set (ตรวจพบ round 3: copy แล้ว clip หายทั้งก้อน)
     * — re-arm เฉพาะเมื่อ clip กลายเป็นว่าง (ว่าง = ระบบล้าง; ถ้ามี text อื่น = user copy จาก app อื่น ห้ามทับ)
     *
     * clipboard entry เดียวกันของสอง path: JS bridge (webview) + TerminalView.onCopy (native, T2)
     * internal = tmux/04 preset dialog (ConnectUi) ใช้ entry เดียวกัน — กัน clip-denial re-arm หายไปตาม path
     */
    internal fun copyTextToClipboard(text: String) {
        lastCopiedByApp = text
        lastSetClip = text
        runOnUiThread { armClipboard(text) }
        toast("Copied")
    }

    private fun armClipboard(text: String, attempt: Int = 0) {
        clipboard().setPrimaryClip(ClipData.newPlainText("A-Terminal", text))
        if (attempt >= 3) return
        root.postDelayed({
            val cur = clipboard().primaryClip
            if (cur == null || cur.itemCount == 0) armClipboard(text, attempt + 1)
        }, 300L * (attempt + 1))
    }

    private fun schemeJson(s: dev.aterminal.core.Scheme): String = JSONObject().apply {
        put("foreground", s.foreground); put("background", s.background)
        put("cursorColor", s.cursorColor ?: ""); put("selectionBackground", s.selectionBackground ?: "")
        put("black", s.black); put("red", s.red); put("green", s.green); put("yellow", s.yellow)
        put("blue", s.blue); put("purple", s.purple); put("cyan", s.cyan); put("white", s.white)
        put("brightBlack", s.brightBlack); put("brightRed", s.brightRed)
        put("brightGreen", s.brightGreen); put("brightYellow", s.brightYellow)
        put("brightBlue", s.brightBlue); put("brightPurple", s.brightPurple)
        put("brightCyan", s.brightCyan); put("brightWhite", s.brightWhite)
    }.toString()

    companion object {
        private const val REQ_NOTIFICATIONS = 4101
        private const val PREF_IME_HINT = "imeHintShownFor" // HW 11-05: จำ IME ที่ถูกพาไปตั้งค่าแล้ว
        private const val SKIP_LOG_THROTTLE_MS = 500L // hw-backlog/07: skip line ≤1 ครั้งต่อ source ต่อหน้าต่างนี้
        private const val PANE_FOCUS = 0xFF3DA0FF.toInt()   // กรอบ focused pane (accent เดียวกับ theme)
        private const val CRASH_LOOP_WINDOW_MS = 15_000L    // T4: boot ใหม่ไวเกินไปหลัง restore attempt = ข้าม restore ครั้งเดียว
        private const val TITLE_DEBOUNCE_MS = 500L          // tmux/04: trailing window ของ OSC title → pill
        private const val TMUX_PENDING_MS = 5_000L          // tmux/05: timeout ของ prefix-pending (Q5 — client-side cancel เท่านั้น)
        // tmux/07: notification + deep-link contract (PendingIntent ฝั่ง post ต้องใช้ key ชุดเดียวกับ onNewIntent)
        private const val TMUX_ALERT_CHANNEL = "tmux_alerts"
        private const val ACTION_TMUX_ALERT = "dev.aterminal.app.action.TMUX_ALERT"
        private const val EXTRA_ALERT_PROFILE = "alert_profile_guid"
        private const val EXTRA_ALERT_SESSION_ID = "alert_tmux_session_id"
    }
}

/** profile test ของเราเอง — echo กลับทุก byte, ไม่ต้องมี network (scaffold demo) */
class EchoBackend : TerminalBackend {
    override val type = "echo"
    override var onData: (ByteArray) -> Unit = {}
    override var onClosed: (CloseReason) -> Unit = {}
    override suspend fun connect(startup: StartupArgs) {
        onData("A-Terminal echo backend — type anything (${startup.cols}x${startup.rows})\r\n".toByteArray())
    }
    // echo = display ไม่ใช่ PTY จริง: xterm ส่ง Enter เป็น CR เดี่ยว ๆ → raw echo ทำให้ทุกบรรทัดทับ col 0
    // (ONLCR ของ termios ไม่มีใน scaffold) — normalize CR → CRLF ระดับ byte (safe กับ multibyte UTF-8)
    override fun write(data: ByteArray) {
        if (data.isEmpty()) return
        val out = java.io.ByteArrayOutputStream(data.size + data.size / 8 + 2)
        for (b in data) { out.write(b.toInt()); if (b == 13.toByte()) out.write(10) }
        onData(out.toByteArray())
    }
    override fun resize(cols: Int, rows: Int) {}
    override fun close() { onClosed(CloseReason.Normal) }
}

/**
 * round 15-HW: root container + window-level touch observer — dispatchTouchEvent ของ parent
 * วิ่งก่อนลูกเสมอจึงเห็นทุก event ครบ stream (รวม POINTER_* และ UP ที่ลูก consume ไปแล้ว);
 * onGesture ถูกเรียกกับ *ทุก* event เสมอ เป็นอันดับแรก ไม่มีข้อยกเว้น (ruling d — tap-gate/IME
 * machine ของ ADR 0001 ห้ามกระทบ: ดู ManualRevealGuardTest)
 *
 * (round 23 task 8 pinch-to-zoom เคยอยู่ที่นี้ — ตัดออก 11-04 ตาม user decision: re-render per
 * step ไม่ทันบนเครื่องจริงทั้งสอง renderer; font size กลับไปทางปุ่ม A± ในเมนู ⋮ เท่านั้น)
 */
private class GestureRoot(
    context: android.content.Context,
    private val onGesture: (android.view.MotionEvent) -> Unit,
) : LinearLayout(context) {
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        onGesture(ev) // ruling d: sacred — ทุก event, ก่อนเสมอ, ไม่มีเงื่อนไข
        return super.dispatchTouchEvent(ev)
    }
}

/**
 * round 15-HW-5 (Honor V6, policy user: "คีย์บอร์ดเกิดได้เฉพาะตอนปล่อยนิ้ว tap" ≡ press-up ไม่ใช่ press-down):
 * vendor IMS/Chromium ตัดสิน auto-show (long-press editor UI) จาก onCheckIsTextEditor ของ view ที่ touch ลง
 * — ไม่ผ่าน JS ของเราเลย จึงกันด้วย focus valve (terminal.html) ไม่ครบ → gate ระดับ View เพิ่ม:
 * editorEnabled=false (เขียนที่ preempt@DOWN / closeFocusValveAllPanes — เปิดคืนเฉพาะ revealIme)
 * = view ไม่ใช่ text editor + ไม่มี InputConnection ให้ IMS เกาะ → คีย์บอร์ด *เกิด* ได้ทางเดียวคือ revealIme
 * gesture/select/copy ของ terminal ไม่อ่าน flag นี้เลย (≡ บทเรียน textEditorEnabled ฝั่ง native ที่ proof แล้ว HW-4)
 */
private class ImeGateWebView(context: android.content.Context) : WebView(context) {
    @Volatile var editorEnabled = true
    /** HW 11-05: host ตั้งตาม settings.imeSuggestions (⌨️ ใน ⋮) — เขียนทับ inputType ที่ Chromium รายงาน */
    @Volatile var strictIme = false
    override fun onCheckIsTextEditor(): Boolean = editorEnabled && super.onCheckIsTextEditor()
    override fun onCreateInputConnection(outAttrs: android.view.inputmethod.EditorInfo): android.view.inputmethod.InputConnection? {
        val ic = if (editorEnabled) super.onCreateInputConnection(outAttrs) else null
        // helper textarea ของ xterm เป็น text ธรรมดา → IME ยังเดาให้ แม้ page ปิด autocorrect
        // mode "รหัสผ่านผ่านตา" = แบบที่ IME ส่วนใหญ่เลิกเดา (ฝั่ง native วัดแล้วว่าเลิก compose ด้วย
        // = พิมพ์ไทยไม่ได้) user จึงเลือกเองได้ ทั้งสอง renderer ผ่านทาง ⌨️ เดียวกัน
        if (ic != null && strictIme) {
            outAttrs.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        return ic
    }

    /** ให้ IME อ่าน EditorInfo ใหม่ตอน strict เปลี่ยนระหว่างคีย์บอร์ดเปิดอยู่ */
    fun refreshIme() {
        runCatching {
            context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.restartInput(this)
        }
    }
}

/** true = view นี้อยู่ใต้ WebView ของ terminal (รวม surrogate EditText ที่ Chromium สร้างถือ IC — tmux/05 fix) */
private fun android.view.View.hostedInTerminalWebView(): Boolean {
    var v: android.view.View? = this
    while (v != null) {
        if (v is ImeGateWebView) return true
        v = v.parent as? android.view.View
    }
    return false
}
