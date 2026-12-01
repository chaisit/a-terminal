# Changelog

## 0.5.20

### Thai typing

- **A stray dotted circle (◌) no longer sneaks into the shell when you start a Thai word with a
  combining mark.** Gboard prefixes a display-help character (U+25CC) when a composition begins with
  a vowel or tone mark above or below the line — and that helper used to be forwarded to the shell
  ahead of the visible text. On screen the word looked right, but the bytes the shell received began
  with the invisible helper, so the first command of a line failed with no message. The helper is now
  removed from keyboard input before it reaches the shell, in both renderers and at every position in
  the text; paste from the clipboard is never modified. Verified on the device that reproduced it: the
  shell receives exactly the intended bytes and a line starting with a combining mark runs.


## 0.5.19

One fix, on top of 0.5.18: its Thai correction fix missed one case, and the duplicated word came
back on a real device. v0.5.18 is deprecated in favor of this release.

### Thai typing

- **The correction dance no longer duplicates the word in the case 0.5.18 missed.** Gboard's edit
  starts by finishing the composing text — and that finish step itself used to close the correction
  window it had just opened, before the retract arrived. The retract then fell through to a single
  backspace and the corrected word was appended after the original, duplicating it — the same
  symptom 0.5.18 was meant to end. The flush that follows a finish now counts as part of the dance,
  so the window stays alive and the retract replaces the finished text as intended. Verified on the
  same device and keyboard that reproduced the bug: the delete removes exactly the finished word and
  the correction lands once.

## 0.5.18

The fix round on Thai input with real keyboards, found on real devices (Honor Magic V6 with Gboard,
Samsung Tab S10+ with the stock Samsung keyboard).

### Thai typing

- **Gboard's Thai correction no longer types the word twice.** When Gboard finishes a Thai word and
  then edits it — retracting the word it just sent and re-suggesting a corrected version — the native
  renderer used to append the corrected copy instead of replacing the first one. It now replays the
  correction as a delta: the retract deletes what was already sent and the corrected tail is typed
  once, exactly once. The correction window closes itself on any other input (keys bar, paste,
  chords) so an edit that is interrupted mid-flight can't reach into the wrong word.
- **A stray backspace per correction is gone.** The same Gboard edit sent a `deleteSurroundingText`
  request with both lengths zero — a marker, not a delete. It used to fall through to the plain
  backspace path and fire a real DEL into the shell; the zero-length call is now a no-op, matching
  the InputConnection contract.
- **Backspacing a finished word keeps working while a correction is open.** The delete deletes once,
  the correction window shrinks to match, and further edits still replace the right text.

### Diagnostics

The IME log (the **A−** export) got honest enough to settle device arguments:

- Every `InputConnection` entry is traced with real arguments (`deleteSurroundingText before=…
  after=…` instead of a hardcoded `len=0`), so a keyboard's correction dance is readable from the log.
- Preedit lifecycle events (open/close/finish/replace) are logged on every path that feeds the
  terminal — the paths that used to move text in silence are now the loudest lines in the log.
- Characters that arrive as raw key events (some Samsung keyboards deliver Thai this way) are logged
  as code points.
- Rejected multi-character writes log one skip line per source per 500 ms instead of one per write —
  a ten-drag burst that used to eat the whole log ring in under a minute now leaves the interesting
  lines alive.

### Known limitations

- Tapping a Thai tone mark as the very first key on the stock Samsung keyboard (honeyboard) can drop
  the character before it ever reaches the app — the keyboard itself never calls the input
  connection, so no terminal app can recover it. Gboard Thai is unaffected; as a workaround, type a
  consonant first or use Gboard.

## 0.5.14

Everything that landed since 0.5.12 ships here: the rest of the tmux set, plus two fixes found in
real-device testing of the unreleased 0.5.13 build along the way.

### tmux

- **Copy from tmux into Android.** When a profile sets `set-clipboard on` (the setup snippet does),
  a copy-mode selection in tmux now reaches the Android clipboard: paste it into any other app, or
  back into the terminal with **⚡**. Terminal query replies (cursor position, colours) are answered
  quietly, so vim/htop start clean instead of printing junk.
- **Read history past the scrollback.** While attached to a tmux session, the **⋮** menu grows
  **🕘 Older history**: a read-only overlay of the server-side history that pages in more as you
  scroll to its top edge, and closes itself when the session dies.
- **A window strip for touch.** The same session also grows a row of pills under the top bar — one
  per tmux window, marker on the active one, tap to switch. It appears only for tmux-attached panes
  (zero height everywhere else), scrolls horizontally when narrow, clears itself on tab switch,
  and rebuilds from the live connection after a reconnect.

### fixes

- Typing while the history overlay is open no longer leaks into the shell — the overlay is
  genuinely read-only now (both the keyboard button and the keys bar stand down while it is up).
- Switching tabs no longer drops and redials the SSH connection (a control-channel close was
  doing socket I/O on the main thread; the tab dot stopped flashing red→yellow→green on every tap).

## 0.5.12

Everything that landed since 0.5.10 ships here: a tmux interop set. The 0.5.11 build in between was
tested on real devices but was never published.

### tmux

- **Your session survives the connection.** A profile can now run a command instead of the plain
  login shell: put `tmux new -A -s main` in the new **Command** field and every redial — after a
  dropped network, a closed app, a flight — rejoins the same tmux session instead of starting over.
  Detaching inside tmux ends the connection as a clean exit, not an error.
- **A setup snippet you copy, never auto-applied.** The session editor's **📋 tmux setup…** button
  shows a short `.tmux.conf` snippet (window titles on, mouse on) with a copy button. The app never
  writes to your server's config; you paste it where you want it.
- **Tab titles follow your tmux windows.** When tmux (or any program) sets the terminal title with
  OSC 0/2, the tab pill renames itself to match — with a debounce, so fast window switching does
  not flicker the strip.
- **tmux keys mode.** Check **📟 tmux keys** on a profile and the keys bar grows a **prefix**
  button: tap it (the tmux prefix — `C-b`, or any `C-x` you set in the profile, e.g. `C-a`), then
  tap a key from the quick-keys row that replaces the bar: `% c d z n p w x [ s ,` and arrows —
  split, new window, detach, zoom, window nav, copy-mode, choose-tree, rename, pane selection. On
  narrow screens the row keeps the first keys visible and folds the rest behind **⋯**. Nothing is
  sent until the second tap; any other input, paste, or a 5-second timeout cancels cleanly.
- The app probes the server's tmux version once per connection and quietly keeps version-gated
  features off when the server is too old — nothing to configure.

## 0.5.10

Everything that landed since 0.5.2 ships here. The builds in between were tested on real devices but
were never published, so their changes are collected in this one release.

### Keyboard suggestions

- **Autocomplete and the suggestion strip are off by default.** The terminal now asks the keyboard for
  no suggestions at all, so a word you did not type stops landing at the cursor. **⋮ → ⌨️ Keyboard
  suggestions** cycles the policy whenever you like: **strict** (never suggest), **strict on HW kb**
  (strict only while a physical keyboard is connected) and **app default**.
- **The cost, said out loud:** while **strict** is active, some keyboards also stop composing — so a
  language that needs a composing sequence (Thai, Hindi, …) cannot be typed on the touch keyboard.
  Switch to **strict on HW kb** or **app default** if you need composing.
- **If your keyboard ignores the request, the app walks you to the switch.** An app cannot change
  another app's settings, and some keyboards keep suggesting anyway. After seeing it twice, you get a
  dialog naming the switches to turn off (on Gboard: **Text correction → Auto-replace** and **Show
  suggestion strip**) with a button that opens your keyboard's settings page. Once per keyboard, ever.
- **⌨️ Keyboard settings…** in the **⋮** menu opens that page on demand, no detection needed.

### Native renderer

- **Drawing is measurably faster on high-DPI screens.** The renderer used to shape text once per
  character cluster on every frame; it now draws a run of same-styled cells in one pass and repaints
  only what actually changed, so a screenful of Thai text or a blinking cursor no longer costs
  thousands of layout calls per frame.
- **Box drawing stays aligned next to Thai text.** A run containing a glyph the bundled font does not
  carry was measured with the wrong advance, which pushed a closing `│` a few pixels to the left. The
  renderer now measures each run's real width and falls back to cell-by-cell anchoring only when it
  does not match the grid — box-heavy screens (htop, vim) keep the single-pass path.
- Two further fixes here are for regressions introduced and fixed inside this same unpublished
  stretch (a `drawText` range argument that is an exclusive end, not a count, threw on one device;
  and the per-cluster shaping above was itself a slowdown before it was fixed). No released version
  had either symptom.

## 0.5.2

- **Update notices now download the APK with one tap.** The "Update available" dialog has a new
  primary button, **Download v.X.Y.Z**, which opens the APK file directly in your browser — no more
  hunting for the asset on the release page. **View release** is still there as a secondary button
  (and remains the only button for releases without a downloadable APK). Installing still happens
  through your browser as before; the app never installs anything itself.

## 0.5.1

- **Pinch-to-zoom has been removed.** The two-finger font-size gesture added in 0.5.0 could not be
  made smooth on real devices — the terminal has to re-layout every text line on each step of the
  gesture, and even after two rounds of optimization it stayed visibly behind your fingers in both
  renderers. Rather than ship something that feels laggy, it is cut for now. Font size still lives
  in **⋮** (**A−** / **A+**), and regular two-finger scrolling and text selection are untouched.

## 0.5.0

- **The top bar is one row now.** The status strip moved into the tab row: session pills, the status
  line, the **∨** new-session menu and the new **⋮** overflow menu all share a single row, and the
  terminal gained the freed rows back. Everything the old strip could do lives in **⋮** — font size,
  keep-CPU-awake, log copy, settings export/import, renderer switch — and your installed version is
  printed at the bottom of that menu.
- **The keys bar always fits the screen.** It now stretches edge to edge, and keys that no longer fit
  fold into a **⋯** popup instead of scrolling out of reach — every key is at most two taps away.
  Rotating the device re-fits the bar. A **⚡ paste** button is back in the bar.
- **Pinch with two fingers to change the font size**, like a map app.
- **Back now sends Escape** while a session is open and the keyboard is down (like Termux's back-key),
  so a stray Back press no longer leaves the app; it still closes the keyboard and dialogs first, and
  you can turn the behaviour off via `backAsEscape` in settings.json.
- **Menus never hide behind the keyboard** — opening any menu closes the on-screen keyboard first.
- **Update check.** A-Terminal now checks GitHub Releases at most once a day and tells you when a new
  version is out, showing the release notes of every version you skipped in one dialog; **View
  release** opens the download page in your browser (the app never installs anything itself). You can
  also check any time from **⋮ → Check for updates**, and switch the automatic check off with
  **🌐 Update checks**.
- With a physical keyboard connected, the keys bar can hide itself to give the grid more room
  (opt in via `hideKeysBarOnHardwareKeyboard` in settings.json).
- Bar menus, popups and dialogs now follow your terminal colour scheme, and the native renderer draws
  Thai upper/lower marks without clipping, keeps table columns straight, and places its scrollbar in
  its own reserved slot.

## 0.4.8

- **The on-screen keyboard only appears when you ask for it.** Tapping the terminal — or starting a
  session, switching tabs, closing a pane — no longer pops it up by itself. The new **⌨ button** at the
  right end of the keys bar is now the only way it opens, and tapping it again closes the keyboard. If
  the keyboard is open when you switch panes, it stays open and follows to the new pane. Forms and
  dialogs keep the system's normal behaviour.
- **⌨ and ⏎ (Enter) now sit in a pinned zone** at the right edge of the keys bar, outside the horizontal
  scroll: always visible, always one tap away — in both the full bar and the compact landscape bar. ⏎
  sends a real terminal Enter and respects a latched CTRL/⇧ exactly like a physical key combination.
- Long-pressing the **A−** button (the hidden diagnostics gesture) now copies a keyboard event log to
  the clipboard in every build, including this one — useful when reporting keyboard bugs. The log
  contains keyboard events only, never terminal content or credentials.

## 0.4.7

- **CTRL and SHIFT in the keys bar are real modifiers now.** Hold CTRL and type — from the keys bar or
  the on-screen keyboard — to send Ctrl+letter while held, exactly like a physical keyboard; a quick tap
  arms the modifier for the next key only, and tapping again disarms it. ⇧ works the same way (the next
  letter is typed uppercase). This covers every letter plus `[ \ ]` (Ctrl+\[ = Esc), so combos like
  Ctrl+D work without adding a button per combo. Input that cannot carry a modifier (Thai text, pastes,
  arrow keys) is passed through untouched and the modifier is never applied to a later key by mistake.
- WebView panes gained 2–3 rows of height: the size calculation no longer reserves space for a bar that
  has not existed for several releases.
- The native (experimental) renderer now matches WebView for bold ANSI colours, the filled block cursor,
  hidden text (SGR 8) and overlines.
- Fixed characters typed just before pressing a modifier occasionally being duplicated or lost — both
  renderers now resolve the on-screen keyboard's in-progress composition instead of letting a later
  commit re-send it.

## 0.4.6

- The **New session** menu has a **Renderer** item: tap it to switch new panes between the WebView engine
  (default) and the native Kotlin engine, without hand-editing `settings.json`. Existing panes keep the
  renderer they were opened with. The native renderer is experimental — WebView remains the default and
  is the better-rendered of the two today.

## 0.4.5

Everything added since 0.3.0:

- SSH sessions survive backgrounding: while a session is open a foreground service keeps the process and
  network alive, and an app-level keepalive stops real networks from silently dropping idle connections.
- Device rotation, window resize and split layout changes no longer close running sessions.
- Private keys are encrypted at rest (AES-256-GCM under an Android Keystore key) instead of stored plainly.
- Re-pin flow: when a pinned host's key changes you are shown the old and the new fingerprint and can accept
  the new key instead of being locked out of the profile. Auto-reconnect never prompts — a mid-session key
  change stays a hard error, so a real interception is not papered over.
- Pinned hosts are no longer probed before login, which removes the failed-login noise servers used to see.
- New **Copy connection log** menu item to collect a connection timeline for debugging.

## 0.3.0

First public release.
