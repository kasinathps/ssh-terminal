# SSH Terminal (Android)

A full-featured Android SSH terminal app written in Kotlin, using the [JSch](https://github.com/mwiede/jsch) library for SSH connectivity and [xterm.js](https://xtermjs.org) 5.3.0 for terminal emulation inside a WebView.

## Features

### Connection
- **Password** and **public-key** authentication (private key file picked via system file picker, copied to app-private storage, registered with JSch via `addIdentity(path, passphrase)`; passphrase field supports encrypted keys).
- **Agent forwarding** — checkbox requests `Channel.setAgentForwarding(true)` for the shell channel.
- **Host key verification (TOFU)** — first connection shows a dialog with key type + fingerprint; accepted keys are stored hashed in `known_hosts`. A changed key triggers a mismatch warning. Host keys can be cleared via the **Forwards → Host Keys** button (visible when disconnected).
- **One-tap reconnect** — after a disconnect, a "Reconnect" button appears that reuses the last auth (password/key held in ViewModel memory, not persisted).
- **Cancellable connect** — the Connect button becomes "Cancel" while connecting; tapping it interrupts the in-flight handshake. Connect timeout is 5s.
- **Keepalive** — `serverAliveInterval=15s`, `serverAliveCountMax=3`.
- **Error feedback** — connect/forward failures surface as Toasts, not just terminal text.

### Terminal
- **Full xterm.js emulation** — colors, alt-screen, cursor control, mouse modes. `vim`, `top`, `htop`, `less`, arrow completion all work.
- **PTY resize** (`setPtySize`) on view resize.
- **Live streamed output** with a 256 KB rolling buffer (prevents unbounded memory growth on long sessions).
- **Tap to focus + scroll to bottom** — tapping the terminal brings up the keyboard and jumps to the latest output.
- **Double-tap** does the same.

### Touch scrolling
- **GPU-composited transform scrolling** — during drag/fling, `.xterm-rows` is moved via `translate3d()` (zero re-render per frame). `scrollTop` is synced periodically (every 2 row heights) so content fills in without blank gaps.
- **Momentum fling** — velocity-based deceleration (0.88 friction) with boundary clamping.
- **Tap threshold** — 8px; finger jitter doesn't trigger scroll or prevent tap registration.
- xterm.js's own touch handlers (which do laggy `scrollTop += delta`) are fully blocked via capture-phase `stopImmediatePropagation` on the root element.

### Text selection & copy
- **SEL toggle button** — when active, dragging on the terminal highlights text via `term.select()` (multi-line, buffer-absolute coordinates). On release, the selection is copied to the clipboard with a "Copied N chars" toast.
- When SEL is off, touch = scroll only (no accidental text selection).

### Soft-key bar
- **Row 1**: `ESC`, `TAB`, `CTRL` (sticky modifier), `ALT` (sticky modifier), `CTRL-C`.
- **Row 2**: `PgUp`, `PgDn`, `Home`, `End`.
- **Row 3**: full-width compose box + `Send` button.
- **Row 4**: `SEL` toggle, `▲ ▼ ◄ ►` arrows (with key-repeat on hold).

### Compose box
- **Live-forward** — each character typed in the compose box is sent to the shell immediately (not buffered until Send). Backspace sends `\b`. Send emits `\n`.
- **Tab autocomplete** — the TAB button sends `\t` and refreshes the compose box from the terminal's cursor line (using `baseY + cursorY` for buffer-absolute coordinates).
- **Bidirectional sync** — typing in the xterm terminal mirrors to the compose box; Tab/arrows/history navigation refresh the compose from the terminal.
- **Ctrl/Alt modifiers** — tap CTRL (or ALT), then type a character in the compose box or terminal → sends the control code (e.g. Ctrl+A = `\u0001`, Alt+X = `\u001Bx`). Modifier auto-clears after one keystroke.
- **Alt-screen awareness** — full-screen apps (vim, htop, less) switch to the alternate buffer. The compose box detects this and stops mirroring (since raw-mode apps don't echo), preventing stale text.
- **Mid-line edit resync** — if the user edits text in the middle of the compose box (not at the end), the full line is re-sent via Ctrl-U + retype so the shell's line matches exactly.
- **IME autocomplete disabled** — `textVisiblePassword|textNoSuggestions` prevents the keyboard's suggestion bar from injecting unwanted text.

### Port forwarding
- **Local** (`-L`) and **remote** (`-R`) forwards via JSch.
- Direction-neutral labels ("Listen port" / "Target host" / "Target port") — no confusing field-swap.
- Tap a forward to remove it (with confirmation dialog).
- Active forwards are cleared on disconnect.

## Project Structure
```
ssh/
  build.gradle                       (project)
  settings.gradle
  gradle.properties
  app/
    build.gradle
    proguard-rules.pro
    src/main/
      AndroidManifest.xml
      java/com/example/sshclient/
        MainActivity.kt              (UI, touch, soft-key bar, compose sync)
        SshViewModel.kt              (AndroidViewModel; session state, error events)
        SshClient.kt                 (JSch shell session, cancellable connect)
      assets/xterm/
        index.html                   (xterm.js + touch scroll + selection + bridge)
        xterm.js                     (5.3.0, DOM renderer)
        xterm-addon-fit.js
        xterm.css
      res/
        layout/activity_main.xml
        values/strings.xml
        values/colors.xml
        values/styles.xml            (AppTheme, KeyBarButton)
        drawable/ic_launcher_foreground.xml
        drawable/ic_launcher_background.xml
        mipmap-anydpi-v26/ic_launcher.xml
        mipmap-anydpi-v26/ic_launcher_round.xml
        mipmap/ic_launcher.xml        (legacy fallback)
        mipmap/ic_launcher_round.xml
```

## Build
The Gradle wrapper is included (`gradlew`, `gradlew.bat`, `gradle-wrapper.jar`). From CLI:

```bash
gradlew :app:assembleDebug
# APK -> app/build/outputs/apk/debug/app-debug.apk
```

Or open the `ssh/` folder in Android Studio (Koala+ / 2024.1.1).

Requires **JDK 17** (for the Gradle build) and Android SDK 34 (compileSdk).
- Gradle 8.7, AGP 8.5.2, Kotlin 2.0.21, coroutines 1.8.1.
- AndroidX: core-ktx 1.13.1, appcompat 1.7.0, material 1.12.0, lifecycle 2.8.4.
- minSdk 24, targetSdk 34.

## Usage
1. Enter Host, Port (default 22), Username, Password (or pick a private key file).
2. Tap **Connect**. (Button shows "Cancel" during the handshake — tap to abort.)
3. Type commands in the compose box (live-forwarded to the shell) or directly in the terminal (tap to bring up keyboard).
4. Use the soft-key bar for ESC, TAB, CTRL/Alt modifiers, arrows, Page Up/Down, Home/End.
5. Tap **SEL** to enter text-selection mode — drag to select, release to copy.
6. Tap **Disconnect** to close the session. A **Reconnect** button appears for one-tap reconnect.
7. **Forwards** button (always available) manages port forwards and host keys.

## Notes / Limitations
- The terminal is rendered by **xterm.js 5.3.0** (DOM renderer, the only renderer bundled in this build) running inside a `WebView`. Server output is forwarded with `term.write(...)` and keystrokes are sent back over a `@JavascriptInterface` bridge.
- **Touch scrolling** uses a GPU-composited `translate3d` transform on `.xterm-rows` during the gesture, with periodic `scrollTop` syncs (every 2 row heights) to trigger xterm's row re-render. This avoids per-frame canvas/DOM re-renders while keeping content visible during fast swipes.
- **Text selection** computes buffer-absolute row coordinates from `vp.scrollTop / rowHeight` (not xterm's `baseY`, which updates asynchronously and can be stale right after a scroll commit).
- **Alt-screen detection**: `term.buffer.active.type` is checked after each `term.write()`. When it switches to `'alternate'`, the compose box stops mirroring chars (full-screen apps consume them without echo).
- PTY resize: JSch has no `SIGWINCH`, so `ChannelShell.setPtySize(...)` is called on resize. Some apps don't pick up runtime changes until they redraw (e.g. press `Ctrl+L` in `vim`).
- Host key verification uses **TOFU** (trust on first use). Host keys can be cleared via **Forwards → Host Keys** (only when disconnected).
- Agent forwarding requires an actual SSH agent at the client side; on stock Android there isn't one, so enabling the box only flips the server-side `request-pty` flag.
- Remote (`-R`) port forwarding needs `AllowTcpForwarding`/`GatewayPorts` enabled on the server.
- The compose box's Ctrl/Alt modifier mapping: `a-z`/`A-Z` → `\u0001`-`\u001A`; `[` → ESC, `\` → FS, `]` → GS, `^` → RS, `_` → US, space → NUL, `?` → DEL.
