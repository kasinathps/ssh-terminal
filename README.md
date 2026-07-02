# SSH Terminal (Android)

A simple Android SSH terminal app written in Kotlin, using the [JSch](https://github.com/mwiede/jsch) library to open an interactive shell channel over SSH.

## Features
- Authentication:
  - **Password** (optional — leave blank when using a key)
  - **Public key** — pick a private key file via the system file picker; it's copied into app-private storage and registered with JSch via `addIdentity(path, passphrase)`. Passphrase field supports encrypted keys.
  - **Agent forwarding** — checkbox requests `Channel.setAgentForwarding(true)` for the shell channel (useful when the remote host should be able to re-use your forwarded agent).
- **Host key verification (TOFU)** — first connection shows an AlertDialog with the key type + fingerprint; accepted keys are stored hashed in `known_hosts` in the app's private storage. A changed key triggers a mismatch warning; the user can accept or reject and the connection only proceeds after acceptance.
- **Port forwarding** — "Port forwards" button opens a dialog to add **local** (`session.setPortForwardingL`) or **remote** (`session.setPortForwardingR`) forwards; tap an existing forward to remove it. Backed by JSch.
- **Full terminal emulation via xterm.js** running in a `WebView` — colors, alt-screen, cursor-control, mouse modes, themes. Keystrokes go straight to the SSH channel (so `vi`, `top`, `htop`, `less`, arrow completion all work).
- PTY resize (`setPtySize` + `stty` backup) on view resize.
- Soft-key bar: `ESC`, `TAB`, `CTRL-C`, arrow keys.
- Live streamed terminal output.
- Connect / Disconnect toggle.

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
        MainActivity.kt              (UI + glue; soft-key bar)
        SshViewModel.kt              (AndroidViewModel; session state)
        SshClient.kt                (JSch shell session)
      assets/xterm/
        index.html                   (xterm.js + bridge)
        xterm.js                     (5.3.0)
        xterm-addon-fit.js
        xterm.css
      res/
        layout/activity_main.xml
        values/strings.xml
        values/colors.xml
        values/styles.xml            (AppTheme)
```

## Build
Open the `ssh/` folder in Android Studio (Koala+ / 2024.1.1), which will generate the Gradle wrapper jar on first import. Then from CLI:

```bash
gradlew :app:assembleDebug
# APK -> app/build/outputs/apk/debug/app-debug.apk
```

Requires **JDK 17** (for the Gradle build) and Android SDK 34 (compileSdk).
- Gradle 8.7, AGP 8.5.2, Kotlin 2.0.21, coroutines 1.8.1.
- AndroidX: core-ktx 1.13.1, appcompat 1.7.0, material 1.12.0, lifecycle 2.8.4.

## Usage
1. Enter Host, Port (default 22), Username, Password.
2. Tap **Connect**.
3. Type commands in the input box and press **Enter** or **Send**.
4. Tap **Disconnect** to close the session.

## Notes / Limitations
- The terminal is rendered by **xterm.js 5.3.0** running inside a `WebView` (`assets/xterm/`). Server output is forwarded with `term.write(...)` and keystrokes are sent back over a `@JavascriptInterface` bridge — `vim`, `top`, `htop`, colors, alt-screen and arrow-based completion all work.
- PTY resize: JSch has no `SIGWINCH`, so on resize / first open `SshClient` calls `ChannelShell.setPtySize(...)` and also issues `stty cols R rows C\n` as a backup. Some apps don't pick up runtime `stty` changes until they redraw (e.g. press `Ctrl+L` in `vim`).
- Host key verification uses **TOFU** (trust on first use). On first connect a dialog shows the key fingerprint; accepting writes it to `filesDir/known_hosts` with `HashKnownHosts=yes`. On later connects matching keys are accepted silently; a changed key raises a warning dialog and the connection aborts unless the user explicitly accepts.
- Soft-key bar: `ESC`, `TAB`, `CTRL-C` (sends `\u0003` / SIGINT), arrow keys.
- Agent forwarding requires an actual SSH agent at the client side; on stock Android there isn't one, so enabling the box only flips the server-side `request-pty` flag. It's useful when chaining from a host that already has an agent.
- Remote (`-R`) port forwarding needs `AllowTcpForwarding`/`GatewayPorts` enabled on the server; otherwise the server rejects the request.