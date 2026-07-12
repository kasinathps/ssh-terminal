package com.example.sshclient

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.JavascriptInterface
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.sshclient.databinding.ActivityMainBinding
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: SshViewModel by viewModels()
    private val prefs by lazy { getSharedPreferences("ssh_session", 0) }

    private var keyPath: String? = null
    private var lastContentLength = 0
    private var keyDialog: AlertDialog? = null

    private val repeatHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var repeatToken = 0

    private companion object {
        private const val REPEAT_INITIAL_DELAY_MS = 350L
        private const val REPEAT_INTERVAL_MS = 90L
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        restoreSelectedKey()
        restoreSessionFields()
        setupWebView()
        setupObservers()
        setupKeyBar()

        binding.connectButton.setOnClickListener {
            if (viewModel.isConnected.value || viewModel.isConnecting.value) disconnect() else connect()
        }
        binding.keyFileButton.setOnClickListener { pickKeyFile() }
        binding.forwardButton.setOnClickListener { showForwardDialog() }
        binding.reconnectButton.setOnClickListener { viewModel.reconnect() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        binding.terminalWebView.settings.javaScriptEnabled = true
        binding.terminalWebView.settings.domStorageEnabled = true
        binding.terminalWebView.settings.allowFileAccess = true
        // xterm has its own scroll surface; hide the WebView's scroll bars so
        // they don't double up / intercept touch pans.
        binding.terminalWebView.isVerticalScrollBarEnabled = false
        binding.terminalWebView.isHorizontalScrollBarEnabled = false
        binding.terminalWebView.setBackgroundColor(0xFF1E1E1E.toInt())
        binding.terminalWebView.addJavascriptInterface(SshBridge(), "SshBridge")
        binding.terminalWebView.loadUrl("file:///android_asset/xterm/index.html")
    }

    inner class SshBridge {
        @JavascriptInterface
        fun send(data: String) {
            if (data.length == 1) {
                val c = data[0]
                // Check BEFORE sendKey clears the modifiers.
                val modifierArmed = ctrlActive || altActive
                sendKey(c)
                if (modifierArmed) {
                    // The sent sequence was transformed (Ctrl/Alt); mirroring
                    // the original char would drift the compose box. Refresh
                    // from the terminal instead so compose matches the shell.
                    runOnUiThread {
                        refreshComposeFromTerminal(delayMs = 100, promptLen = lastPromptLen)
                    }
                } else {
                    mirrorToCompose(c)
                }
            } else {
                viewModel.send(data)
                // Multi-char escape sequence (arrow, function key, etc.) →
                // refresh compose from the terminal after the shell responds.
                runOnUiThread {
                    if (data.startsWith("\u001B")) {
                        refreshComposeFromTerminal(delayMs = 250, promptLen = lastPromptLen)
                    }
                }
            }
        }

        /** Mirror a single character typed in the xterm terminal into the
         *  compose box so both stay in sync. Guarded by [syncing] so the
         *  TextWatcher doesn't re-send it to the shell (it's already sent).
         *  Skipped in alt-screen mode (full-screen apps consume chars
         *  without echo). */
        private fun mirrorToCompose(c: Char) {
            if (altScreenActive) return
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (c) {
                    '\b', 0x7F.toChar() -> {
                        syncing = true
                        val len = binding.composeInput.text.length
                        if (len > 0) binding.composeInput.text.delete(len - 1, len)
                        syncing = false
                    }
                    '\n', '\r' -> {
                        syncing = true
                        binding.composeInput.text.clear()
                        syncing = false
                    }
                    '\t' -> {
                        refreshComposeFromTerminal(delayMs = 250, promptLen = lastPromptLen)
                    }
                    else -> {
                        if (c >= ' ') {
                            syncing = true
                            binding.composeInput.text.append(c)
                            binding.composeInput.setSelection(binding.composeInput.text.length)
                            syncing = false
                        }
                    }
                }
            }
        }

        @JavascriptInterface
        fun resize(cols: Int, rows: Int) { viewModel.resize(cols, rows) }

        @JavascriptInterface
        fun onReady(cols: Int, rows: Int) { viewModel.setInitialSize(cols, rows) }

        @JavascriptInterface
        fun copyToClipboard(text: String) {
            runOnUiThread {
                val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("terminal", text))
                Toast.makeText(this@MainActivity, "Copied ${text.length} chars", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun showKeyboard() {
            runOnUiThread {
                binding.terminalWebView.requestFocus()
                val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(binding.terminalWebView, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }

        @JavascriptInterface
        fun onAltScreenChange(altScreen: Boolean) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                altScreenActive = altScreen
                // Clear compose box on transitions — full-screen apps don't
                // echo, so any text in the box is stale.
                syncing = true
                binding.composeInput.text.clear()
                syncing = false
            }
        }
    }

    /** True while a full-screen app (vim, htop, less, …) is using the
     *  alternate screen buffer. The compose box stops mirroring chars
     *  in this mode since they're consumed without echo. */
    @Volatile private var altScreenActive = false

    /** Sends one keystroke, applying the sticky Ctrl/Alt modifier if armed. */
    private fun sendKey(c: Char) {
        if ((ctrlActive || altActive) && c > ' ') {
            val wasCtrl = ctrlActive
            val wasAlt = altActive
            ctrlActive = false; altActive = false
            runOnUiThread { updateModifierButtons() }
            sendModifiedChar(c, wasCtrl, wasAlt)
        } else {
            viewModel.send(c.toString())
        }
    }

    private fun setupObservers() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.terminalContent.collect { content ->
                    val wasZero = lastContentLength == 0
                    if (content.length > lastContentLength) {
                        pushToTerminal(content.substring(lastContentLength))
                    } else if (content.length < lastContentLength) {
                        // The ViewModel trimmed the top of the rolling buffer
                        // (it exceeded MAX_TERMINAL_CHARS). The live xterm.js
                        // already has that text rendered in its own scrollback,
                        // so don't re-push anything — just re-baseline our
                        // delta cursor so the next append is detected.
                    }
                    lastContentLength = content.length
                    // After rotation (wasZero + non-empty), the full content
                    // was just re-pushed. Check alt-screen state since the
                    // JS side won't fire a transition for an already-alternate buffer.
                    if (wasZero && content.isNotEmpty()) {
                        binding.terminalWebView.postDelayed({
                            binding.terminalWebView.evaluateJavascript(
                                "try{window._checkAltScreen()}catch(e){}", null
                            )
                        }, 200)
                    }
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(viewModel.isConnected, viewModel.isConnecting, viewModel.canReconnect) { c, connecting, recon ->
                    Triple(c, connecting, recon)
                }.collect { (connected, connecting, canReconnect) ->
                    // Button is always enabled: becomes "Cancel" while connecting
                    // (calls disconnect() which interrupts the in-flight connect).
                    binding.connectButton.isEnabled = true
                    binding.connectButton.text = when {
                        connecting -> getString(R.string.cancel)
                        connected -> getString(R.string.disconnect)
                        else -> getString(R.string.connect)
                    }
                    // Show a spinner overlay while connecting.
                    binding.loading.visibility = if (connecting) View.VISIBLE else View.GONE
                    // Hide the connection form once connected so the terminal
                    // gets the whole screen (except the Disconnect button).
                    binding.formFields.visibility = if (connected) View.GONE else View.VISIBLE
                    binding.keyBar.visibility = if (connected) View.VISIBLE else View.GONE
                    // "Forwards" when connected (manages active tunnels);
                    // "Manage" when disconnected (host keys, settings).
                    binding.forwardButton.text = if (connected) "Forwards" else "Manage"
                    // One-tap reconnect only makes sense when disconnected and
                    // we remember a successful prior connect.
                    binding.reconnectButton.visibility =
                        if (!connected && !connecting && canReconnect) View.VISIBLE else View.GONE
                    if (connected) binding.terminalWebView.requestFocus()
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.errorEvents.collect { msg ->
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.keyPrompt.collect { req ->
                    keyDialog?.dismiss()
                    keyDialog = null
                    if (req != null) {
                        keyDialog = AlertDialog.Builder(this@MainActivity)
                            .setTitle("Verify Host Key")
                            .setMessage(req.message)
                            .setPositiveButton("Accept") { _, _ ->
                                viewModel.answerKeyPrompt(true)
                            }
                            .setNegativeButton("Reject") { _, _ ->
                                viewModel.answerKeyPrompt(false)
                            }
                            .setOnCancelListener {
                                viewModel.answerKeyPrompt(false)
                            }
                            .setCancelable(true)
                            .show()
                    }
                }
            }
        }
    }

    private fun restoreSelectedKey() {
        val saved = File(filesDir, "id_picked")
        if (saved.exists()) {
            keyPath = saved.absolutePath
            // Restore the display name from prefs (persisted at pick time).
            val name = prefs.getString("key_name", null)
            binding.keyFileButton.text = if (name != null) "Key: $name" else "Key: selected"
        }
    }

    private fun restoreSessionFields() {
        binding.hostInput.setText(prefs.getString("host", "192.168.1.10"))
        binding.portInput.setText(prefs.getInt("port", 22).toString())
        binding.userInput.setText(prefs.getString("user", ""))
    }

    // ---------------------------------------------------------------- Key file picker

    private val pickKey = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            val dest = File(filesDir, "id_picked")
            contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { out -> input.copyTo(out) }
            } ?: run {
                if (!isFinishing && !isDestroyed) Toast.makeText(applicationContext, "Could not read key file", Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            keyPath = dest.absolutePath
            val rawName = uri.lastPathSegment ?: "key"
            // Truncate long SAF paths (e.g. "primary:Documents/long_key_name.pem")
            // so the button doesn't squeeze the "Key pass" field off-screen.
            val shortName = if (rawName.length > 20) rawName.take(18) + "…" else rawName
            binding.keyFileButton.text = "Key: $shortName"
        } catch (e: Exception) {
            if (!isFinishing && !isDestroyed) Toast.makeText(applicationContext, "Key load failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun pickKeyFile() {
        pickKey.launch(arrayOf("*/*"))
    }

    // ---------------------------------------------------------------- Connect

    private fun connect() {
        val host = binding.hostInput.text.toString().trim()
        val portText = binding.portInput.text.toString().trim()
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 }
        if (port == null && portText.isNotEmpty()) {
            if (!isFinishing && !isDestroyed) Toast.makeText(applicationContext, "Invalid port, using 22", Toast.LENGTH_SHORT).show()
        }
        val usePort = port ?: 22
        val user = binding.userInput.text.toString().trim()
        val password = binding.passInput.text.toString().takeIf { it.isNotEmpty() }
        val keyPass = binding.keyPassInput.text.toString().takeIf { it.isNotEmpty() }
        val agentFwd = binding.agentForwarding.isChecked

        if (host.isEmpty() || user.isEmpty()) {
            if (!isFinishing && !isDestroyed) Toast.makeText(applicationContext, "Host and username required", Toast.LENGTH_SHORT).show()
            return
        }
        if (password == null && keyPath == null) {
            if (!isFinishing && !isDestroyed) Toast.makeText(applicationContext, "Provide a password or a private key", Toast.LENGTH_SHORT).show()
            return
        }

        val auth = AuthConfig(
            user = user,
            password = password,
            keyPath = keyPath,
            keyPassphrase = keyPass
        )
        prefs.edit()
            .putString("host", host)
            .putInt("port", usePort)
            .putString("user", user)
            .apply()
        viewModel.connect(auth, host, usePort, agentForwarding = agentFwd)
    }

    private fun disconnect() {
        viewModel.disconnect()
    }

    // ---------------------------------------------------------------- Port forwarding

    @SuppressLint("InflateParams")
    private fun showForwardDialog() {
        val connected = viewModel.isConnected.value
        val forwards = if (connected) viewModel.forwards.value else emptyList()
        val labels = forwards.map { it.label() }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(if (connected) "Port forwards" else "Connection settings")
            .setItems(labels.takeIf { it.isNotEmpty() } ?: arrayOf(if (connected) "(none)" else "Not connected")) { _, which ->
                if (!connected || which < 0 || which >= forwards.size) return@setItems
                val pf = forwards[which]
                AlertDialog.Builder(this)
                    .setTitle("Remove forward?")
                    .setMessage("Remove ${pf.label()}?")
                    .setPositiveButton("Remove") { _, _ -> viewModel.removeForward(pf) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setPositiveButton("Add") { _, _ ->
                if (connected) showAddForwardDialog()
                else if (!isFinishing && !isDestroyed) Toast.makeText(applicationContext, "Connect first to add forwards", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Host Keys") { _, _ ->
                if (connected) {
                    if (!isFinishing && !isDestroyed) Toast.makeText(applicationContext, "Disconnect first to clear host keys", Toast.LENGTH_SHORT).show()
                    return@setNeutralButton
                }
                AlertDialog.Builder(this)
                    .setTitle("Clear saved host keys?")
                    .setMessage("This forgets all trusted host keys so the next connection re-prompts for verification.")
                    .setPositiveButton("Clear") { _, _ ->
                        viewModel.clearKnownHosts()
                        if (!isFinishing && !isDestroyed) Toast.makeText(applicationContext, "Host keys cleared", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showAddForwardDialog() {
        val dirSpinner = Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Local (L)", "Remote (R)")
            )
        }
        // Direction-neutral labels: "Listen port" is where the forward listens
        // (client-side for L, server-side for R); "Target port" is where it
        // connects to. No label swapping needed regardless of direction.
        val listenEt = box(getString(R.string.hint_listen_port), "8080", numeric = true)
        val hostEt = box(getString(R.string.hint_target_host), "127.0.0.1")
        val targetEt = box(getString(R.string.hint_target_port), "80", numeric = true)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
            addView(dirSpinner)
            addView(listenEt)
            addView(hostEt)
            addView(targetEt)
        }

        AlertDialog.Builder(this)
            .setTitle("Add port forward")
            .setView(container)
            .setPositiveButton("Add") { _, _ ->
                val host = hostEt.text.toString().trim().ifEmpty { "127.0.0.1" }
                val listen = listenEt.text.toString().trim().toIntOrNull() ?: run {
                    if (!isFinishing && !isDestroyed) Toast.makeText(applicationContext, "Bad listen port", Toast.LENGTH_SHORT).show(); return@setPositiveButton
                }
                val target = targetEt.text.toString().trim().toIntOrNull() ?: run {
                    if (!isFinishing && !isDestroyed) Toast.makeText(applicationContext, "Bad target port", Toast.LENGTH_SHORT).show(); return@setPositiveButton
                }
                val isLocal = dirSpinner.selectedItemPosition == 0
                val pf = PortForward(
                    direction = if (isLocal) PortForward.Direction.LOCAL else PortForward.Direction.REMOTE,
                    listenPort = listen,
                    targetHost = host,
                    targetPort = target
                )
                viewModel.addForward(pf)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun box(hint: String, default: String, numeric: Boolean = false): android.widget.EditText =
        android.widget.EditText(this).apply {
            this.hint = hint
            inputType = if (numeric) android.text.InputType.TYPE_CLASS_NUMBER
                else android.text.InputType.TYPE_CLASS_TEXT
            setText(default)
        }

    // ---------------------------------------------------------------- Terminal output

    private fun pushToTerminal(text: String) {
        val escaped = escapeForJs(text)
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            binding.terminalWebView.evaluateJavascript(
                "window._receiveTerminalData($escaped);", null
            )
        }
    }

    private fun escapeForJs(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                in '\u0000'..'\u001F' -> sb.append("\\u%04X".format(c.code))
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun setupKeyBar() {
        binding.keyEsc.setOnClickListener   { viewModel.send("\u001B") }
        binding.keyTab.setOnClickListener   { tabComplete() }
        binding.keyCtrlC.setOnClickListener {
            viewModel.send("\u0003")
            syncing = true; binding.composeInput.text.clear(); syncing = false
        }
        binding.keyPgUp.setOnClickListener  { viewModel.send("\u001B[5~") }
        binding.keyPgDn.setOnClickListener  { viewModel.send("\u001B[6~") }
        binding.keyHome.setOnClickListener  { viewModel.send("\u001B[H") }
        binding.keyEnd.setOnClickListener   { viewModel.send("\u001B[F") }
        binding.keyCtrl.setOnClickListener  { toggleCtrl() }
        binding.keyAlt.setOnClickListener   { toggleAlt() }
        binding.keySel.setOnClickListener  { toggleSelect() }
        setupRepeatKeyWithSync(binding.keyUp, "\u001B[A")
        setupRepeatKeyWithSync(binding.keyDn, "\u001B[B")
        setupRepeatKey(binding.keyRt, "\u001B[C")
        setupRepeatKey(binding.keyLf, "\u001B[D")
        setupComposeBox()
    }

    /** CTRL / ALT are sticky one-shot modifiers: toggling highlights the button
     *  and the next character typed in the compose box (or a one-char Send) is
     *  emitted as Ctrl+char / Alt+char, then the modifier auto-clears. */
    @Volatile private var ctrlActive = false
    @Volatile private var altActive = false

    private fun toggleCtrl() {
        ctrlActive = !ctrlActive
        if (ctrlActive) altActive = false
        updateModifierButtons()
    }

    private fun toggleAlt() {
        altActive = !altActive
        if (altActive) ctrlActive = false
        updateModifierButtons()
    }

    /** Toggle text-selection mode: when ON, dragging on the terminal selects
     *  text and releasing copies it to the clipboard; when OFF, dragging scrolls. */
    private var selectMode = false

    private fun toggleSelect() {
        selectMode = !selectMode
        binding.keySel.isActivated = selectMode
        binding.keySel.setBackgroundColor(if (selectMode) 0xFF4CAF50.toInt() else 0)
        binding.keySel.setTextColor(if (selectMode) 0xFF000000.toInt() else resources.getColor(R.color.terminal_fg, null))
        binding.terminalWebView.evaluateJavascript(
            "try{window._setSelectMode(${if (selectMode) "true" else "false"})}catch(e){}", null
        )
    }

    private fun updateModifierButtons() {
        binding.keyCtrl.isActivated = ctrlActive
        binding.keyAlt.isActivated = altActive
        val activeBg = 0xFF4CAF50.toInt()    // solid green (accent) — hard to miss
        val inactiveBg = 0
        val activeText = 0xFF000000.toInt()  // black text on green
        val inactiveText = resources.getColor(R.color.terminal_fg, null)
        binding.keyCtrl.setBackgroundColor(if (ctrlActive) activeBg else inactiveBg)
        binding.keyAlt.setBackgroundColor(if (altActive) activeBg else inactiveBg)
        binding.keyCtrl.setTextColor(if (ctrlActive) activeText else inactiveText)
        binding.keyAlt.setTextColor(if (altActive) activeText else inactiveText)
    }

    private fun setupComposeBox() {
        binding.keySend.setOnClickListener { sendCompose() }
        binding.composeInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                sendCompose(); true
            } else false
        }
        // Hardware-keyboard Tab in the compose box → treat like the TAB button.
        binding.composeInput.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_TAB &&
                event.action == android.view.KeyEvent.ACTION_UP) {
                tabComplete(); true
            } else false
        }
        binding.composeInput.addTextChangedListener(composeWatcher)
    }

    /** When true, programmatic edits to the compose box (refresh-from-terminal,
     *  clear-on-Send) are NOT forwarded back to the shell — they're already
     *  reflected on the xterm side. Without this guard the watcher would
     *  double-send every char and re-backspace on every clear. */
    private var syncing = false

    private val composeWatcher = object : android.text.TextWatcher {
        private var needResync = false

        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
            if (syncing) return
            val wasLen = s?.length ?: 0
            when {
                // Pure deletion at end → forward backspaces directly.
                count > 0 && after == 0 && start + count == wasLen ->
                    viewModel.send("\b".repeat(count))
                // Replace (select+type) or mid-line deletion → full resync.
                count > 0 && (after > 0 || start + count != wasLen) ->
                    needResync = true
                // else: pure insertion (count==0), handled in onTextChanged.
            }
        }

        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            if (syncing || count == 0) return
            if (start + count == s?.length && !needResync) {
                // Insertion at end → forward to shell.
                val inserted = s.subSequence(start, start + count).toString()
                if (count == 1) {
                    // Single char: go through sendKey for Ctrl/Alt modifier support.
                    sendKey(inserted[0])
                } else {
                    // Multi-char (paste): send as a single write+flush so the
                    // shell receives the whole string atomically (no interleave
                    // of individual char echoes that garbles the terminal).
                    viewModel.send(inserted)
                }
            } else {
                // Mid-line insertion → full resync.
                needResync = true
            }
        }

        override fun afterTextChanged(s: android.text.Editable?) {
            if (syncing) return
            // In alt-screen mode (vim, htop, less…), the app consumes chars
            // without echoing — clear the box so it doesn't show stale text.
            if (altScreenActive) {
                syncing = true
                s?.clear()
                syncing = false
                needResync = false
                return
            }
            if (!needResync) return
            needResync = false
            val text = s?.toString().orEmpty()
            // Clear the shell's line (Ctrl-U) and retype it from scratch so
            // the shell's cursor and content match the compose box exactly.
            // Send the whole text in one call so it arrives atomically.
            viewModel.send("\u0015" + text) // Ctrl-U + retype
        }
    }

    /** Read the terminal's cursor X position, then call [block] with it (on the
     *  main thread). Used to compute promptLen = cursorX − composeLen BEFORE
     *  sending a key, so the subsequent refresh can strip exactly the prompt. */
    private fun withCursorX(block: (Int) -> Unit) {
        binding.terminalWebView.evaluateJavascript(
            "(function(){try{return term.buffer.active.cursorX}catch(e){return 0}})()"
        ) { result -> runOnUiThread { block(result?.toIntOrNull() ?: 0) } }
    }

    /** Send Tab to the shell for autocomplete, then refresh the compose box
     *  from the xterm line so the completion shows up here too. */
    private fun tabComplete() {
        val composeLen = binding.composeInput.text.toString().length
        withCursorX { cxBefore ->
            val promptLen = (cxBefore - composeLen).coerceAtLeast(0)
            viewModel.send("\t")
            refreshComposeFromTerminal(delayMs = 250, promptLen = promptLen)
        }
    }

    /** Pull the current cursor line out of xterm.js, strip [promptLen] chars
     *  of shell prompt, and put just the command text in the compose box.
     *  [delayMs] lets the shell process the key and echo the result before we
     *  read — without it we'd read the pre-key text.
     *  When [promptLen] is 0 we fall back to a heuristic strip. */
    private fun refreshComposeFromTerminal(delayMs: Long = 0, promptLen: Int = 0) {
        repeatHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val js = "(function(){try{return window._getCurrentLine($promptLen)}catch(e){return ''}})()"
            binding.terminalWebView.evaluateJavascript(js) { result ->
                val line = if (result == null || result == "null" || result.length < 2) ""
                           else decodeJsString(result)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    syncing = true
                    binding.composeInput.setText(line)
                    binding.composeInput.setSelection(line.length)
                    syncing = false
                }
            }
        }, delayMs)
    }

    /** Decode a JSON-quoted string returned by evaluateJavascript. */
    private fun decodeJsString(s: String): String {
        if (s.length < 2 || s.first() != '"') return s
        val body = s.substring(1, s.length - 1)
        val sb = StringBuilder(body.length)
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c == '\\' && i + 1 < body.length) {
                when (body[i + 1]) {
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'u' -> {
                        if (i + 5 < body.length) {
                            val hex = body.substring(i + 2, i + 6)
                            sb.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                            i += 4
                        }
                    }
                    else -> sb.append(body[i + 1])
                }
                i += 2
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }

    private fun sendCompose() {
        // With live-forward, every char in the box is already in the shell, so
        // Send just emits Enter to execute the line. Clearing the box here is
        // guarded by `syncing` so the watcher doesn't send backspaces for it.
        syncing = true
        binding.composeInput.text.clear()
        syncing = false
        viewModel.send("\n")
    }

    private fun sendModifiedChar(c: Char, ctrl: Boolean, alt: Boolean) {
        // Ctrl+letter => control char 0x01..0x1A; a few punctuation chars map
        // to the rest of the C0 range (@=NUL, [=ESC, \=FS, ]=GS, ^=RS, _=US,
        // space=NUL, ?=DEL). Uppercase letters map the same as lowercase.
        val ctrlCode: Int? = when (c) {
            in 'a'..'z', in 'A'..'Z' -> c.uppercaseChar().code - 'A'.code + 1
            '[' -> 0x1B; '\\' -> 0x1C; ']' -> 0x1D; '^' -> 0x1E; '_' -> 0x1F
            ' ' -> 0x00; '?' -> 0x7F
            else -> null
        }
        val seq = when {
            ctrl && ctrlCode != null -> String(charArrayOf(ctrlCode.toChar()))
            alt -> "\u001B$c"
            else -> c.toString()
        }
        viewModel.send(seq)
    }

    /** Repeats [seq] while the button is held; fires once immediately, then
     *  every [REPEAT_INTERVAL_MS] until release/cancel. Runs on the UI thread
     *  but the actual send is dispatched off the UI thread by the ViewModel.
     *  [after] (if given) is invoked once on release — used to refresh the
     *  compose box after arrows navigate shell history. */
    private fun setupRepeatKey(button: View, seq: String, after: (() -> Unit)? = null) {
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    viewModel.send(seq)
                    repeatToken++
                    val myToken = repeatToken
                    val r = object : Runnable {
                        override fun run() {
                            if (myToken != repeatToken) return
                            viewModel.send(seq)
                            repeatHandler.postDelayed(this, REPEAT_INTERVAL_MS)
                        }
                    }
                    v.tag = r
                    repeatHandler.postDelayed(r, REPEAT_INITIAL_DELAY_MS)
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    repeatToken++
                    (v.tag as? Runnable)?.let { repeatHandler.removeCallbacks(it) }
                    after?.invoke()
                    false
                }
                else -> false
            }
        }
    }

    /** Like [setupRepeatKey] but captures the terminal's cursorX on press so
     *  the compose box can be refreshed with an exact prompt-length strip
     *  (no regex guessing) after shell history navigation (Up/Down arrows). */
    @Volatile private var lastPromptLen = 0

    private fun setupRepeatKeyWithSync(button: View, seq: String) {
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    val composeLen = binding.composeInput.text.toString().length
                    withCursorX { cxBefore ->
                        lastPromptLen = (cxBefore - composeLen).coerceAtLeast(0)
                    }
                    viewModel.send(seq)
                    repeatToken++
                    val myToken = repeatToken
                    val r = object : Runnable {
                        override fun run() {
                            if (myToken != repeatToken) return
                            viewModel.send(seq)
                            repeatHandler.postDelayed(this, REPEAT_INTERVAL_MS)
                        }
                    }
                    v.tag = r
                    repeatHandler.postDelayed(r, REPEAT_INITIAL_DELAY_MS)
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    repeatToken++
                    (v.tag as? Runnable)?.let { repeatHandler.removeCallbacks(it) }
                    refreshComposeFromTerminal(delayMs = 250, promptLen = lastPromptLen)
                    false
                }
                else -> false
            }
        }
    }

    override fun onPause() {
        super.onPause()
        binding.terminalWebView.onPause()
    }

    override fun onResume() {
        super.onResume()
        binding.terminalWebView.onResume()
    }

    override fun onDestroy() {
        super.onDestroy()
        repeatToken++
        repeatHandler.removeCallbacksAndMessages(null)
        keyDialog?.dismiss()
        keyDialog = null
        // Do NOT disconnect here — the ViewModel survives config changes.
        // Just tear down the WebView to avoid leaking the Activity.
        binding.terminalWebView.apply {
            stopLoading()
            removeJavascriptInterface("SshBridge")
            (parent as? android.view.ViewGroup)?.removeView(this)
            destroy()
        }
    }
}